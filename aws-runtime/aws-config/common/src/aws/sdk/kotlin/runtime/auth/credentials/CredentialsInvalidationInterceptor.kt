/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.runtime.auth.credentials

import aws.sdk.kotlin.runtime.InternalSdkApi
import aws.sdk.kotlin.runtime.http.retries.CredentialsMarkedForRefresh
import aws.smithy.kotlin.runtime.SdkBaseException
import aws.smithy.kotlin.runtime.ServiceErrorMetadata
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsRefreshBehavior
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsRefreshBehaviorKey
import aws.smithy.kotlin.runtime.auth.awscredentials.RefreshAwareCredentialsProvider
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.operation.HttpOperationContext
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.identity.Identity
import aws.smithy.kotlin.runtime.identity.IdentityProvider
import aws.smithy.kotlin.runtime.identity.IdentityProviderChain
import aws.smithy.kotlin.runtime.telemetry.logging.debug
import aws.smithy.kotlin.runtime.telemetry.logging.warn
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext

/**
 * Target service error codes that indicate the credentials themselves were rejected, as opposed to the request
 * being unauthorized: `ExpiredToken`, and `ExpiredTokenException`, which JSON-protocol services such as DynamoDB return
 * for expired credentials. They are matched on the error code alone, whatever the HTTP status. `AccessDenied` is
 * deliberately absent: it usually means the credentials are valid but the principal lacks permission, and refreshing
 * them would not help. `InvalidToken` is absent too: services return it for other tokens, not for expired credentials.
 */
private val INVALIDATION_ERROR_CODES = setOf("ExpiredToken", "ExpiredTokenException")

/**
 * Signals credential invalidation back to the identity provider when a target service rejects the credentials that
 * signed the request.
 *
 * Registered on each operation by codegen. Does not change the response the caller sees. When the provider that resolved the credentials
 * caches them ([RefreshAwareCredentialsProvider]), the exception is marked with [CredentialsMarkedForRefresh] so the
 * retry policy retries the request, which then resolves refreshed credentials. A provider that does not cache cannot
 * refresh in response, so a retry would be signed with the same rejected credentials and is not attempted.
 *
 * @param modeledErrorCodes the rejection error codes that the operation models as its own errors. Such an error
 * describes the request, for example an expired token in its input, rather than the credentials that signed it, so
 * refreshing the credentials cannot resolve it and it is not treated as a rejection.
 */
@InternalSdkApi
public class CredentialsInvalidationInterceptor(
    private val modeledErrorCodes: Set<String> = emptySet(),
) : HttpInterceptor {

    override suspend fun modifyBeforeAttemptCompletion(
        context: ResponseInterceptorContext<Any, Any, HttpRequest, HttpResponse?>,
    ): Result<Any> {
        val ex = context.response.exceptionOrNull() as? SdkBaseException ?: return context.response

        // Read from the deserialized exception rather than a response header: `x-amzn-ErrorType` is not populated for
        // all protocols, and query and XML services carry the code in the body.
        val errorCode = ex.sdkErrorMetadata.attributes.getOrNull(ServiceErrorMetadata.ErrorCode)
        if (errorCode !in INVALIDATION_ERROR_CODES || errorCode in modeledErrorCodes) return context.response

        coroutineContext.debug<CredentialsInvalidationInterceptor> {
            "Credentials were rejected by the service with error code $errorCode"
        }

        val identity = context.executionContext.getOrNull(HttpOperationContext.ResolvedIdentity)
        val provider = context.executionContext.getOrNull(HttpOperationContext.ResolvedIdentityProvider)

        if (identity != null && provider != null) {
            try {
                provider.invalidate(identity)
                if (provider.canRefresh() && identity.isRefreshable()) {
                    ex.sdkErrorMetadata.attributes[CredentialsMarkedForRefresh] = true
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (invalidationFailure: Exception) {
                // an implementation is not expected to throw here, so log loudly enough that the bug gets reported —
                // but never let invalidation bookkeeping replace the service error the caller needs to see
                coroutineContext.warn<CredentialsInvalidationInterceptor>(invalidationFailure) {
                    "failed to invalidate rejected credentials"
                }
            }
        }

        return context.response
    }
}

/**
 * Whether invalidating this provider can lead to refreshed credentials: it caches and refreshes them itself, or it is a
 * chain with a member that does. A chain forwards the invalidation to every member.
 */
private fun IdentityProvider.canRefresh(): Boolean = when (this) {
    is RefreshAwareCredentialsProvider -> true
    is IdentityProviderChain<*, *> -> anyProvider { it is RefreshAwareCredentialsProvider }
    else -> false
}

/**
 * Whether the rejected credentials can be refreshed at all. Credentials their provider declares not refreshable, such as
 * static keys from the environment or a profile, would come back unchanged, so a retry would be signed with the same
 * rejected key and only spend retry quota.
 */
private fun Identity.isRefreshable(): Boolean = attributes.getOrNull(CredentialsRefreshBehaviorKey) != CredentialsRefreshBehavior.NonRefreshable
