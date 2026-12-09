/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.runtime.auth.credentials

import aws.sdk.kotlin.runtime.http.retries.CredentialsMarkedForRefresh
import aws.smithy.kotlin.runtime.ServiceErrorMetadata
import aws.smithy.kotlin.runtime.ServiceException
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProviderChain
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsRefreshBehavior
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsRefreshBehaviorKey
import aws.smithy.kotlin.runtime.auth.awscredentials.RefreshAwareCredentialsProvider
import aws.smithy.kotlin.runtime.auth.awscredentials.copy
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.collections.Attributes
import aws.smithy.kotlin.runtime.collections.attributesOf
import aws.smithy.kotlin.runtime.http.operation.HttpOperationContext
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.identity.Identity
import aws.smithy.kotlin.runtime.identity.IdentityProvider
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CredentialsInvalidationInterceptorTest {
    private val credentials = Credentials("AKID", "secret", "token")

    private class RecordingProvider(private val failOnInvalidate: Boolean = false) : IdentityProvider {
        var rejected: Identity? = null

        override suspend fun resolve(attributes: Attributes): Identity = error("not needed for test")

        override suspend fun invalidate(rejectedIdentity: Identity) {
            rejected = rejectedIdentity
            if (failOnInvalidate) throw IllegalStateException("invalidation blew up")
        }
    }

    /** A provider that caches, so invalidating it means the next resolution refreshes. */
    private class RecordingCachingProvider(private val failOnInvalidate: Boolean = false) : RefreshAwareCredentialsProvider {
        var rejected: Identity? = null

        override suspend fun resolve(attributes: Attributes): Credentials = error("not needed for test")

        override suspend fun invalidate(rejectedIdentity: Identity) {
            rejected = rejectedIdentity
            if (failOnInvalidate) throw IllegalStateException("invalidation blew up")
        }
    }

    @Test
    fun testMarksTheFailureForRetryWhenTheProviderCaches() = runTest {
        val ex = serviceException("ExpiredToken")

        CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context(Result.failure(ex), credentials, RecordingCachingProvider()))

        assertEquals(true, ex.sdkErrorMetadata.attributes.getOrNull(CredentialsMarkedForRefresh))
    }

    @Test
    fun testDoesNotMarkTheFailureWhenTheProviderDoesNotCache() = runTest {
        // Nothing would be refreshed, so a retry would be signed with the same rejected credentials.
        val ex = serviceException("ExpiredToken")

        CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context(Result.failure(ex), credentials, RecordingProvider()))

        assertNull(ex.sdkErrorMetadata.attributes.getOrNull(CredentialsMarkedForRefresh))
    }

    @Test
    fun testCancellationDuringInvalidationIsNotSwallowed() = runTest {
        val cancelled = object : RefreshAwareCredentialsProvider {
            override suspend fun resolve(attributes: Attributes): Credentials = error("not needed for test")
            override suspend fun invalidate(rejectedIdentity: Identity) = throw CancellationException("the caller was cancelled")
        }

        assertFailsWith<CancellationException> {
            CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context(Result.failure(serviceException("ExpiredToken")), credentials, cancelled))
        }
    }

    @Test
    fun testMarksTheFailureWhenAChainContainsAProviderThatCaches() = runTest {
        // A customer's chain of SDK providers: the chain forwards the invalidation to every member.
        val ex = serviceException("ExpiredToken")
        val caching = RecordingCachingProvider()
        val chain = CredentialsProviderChain(StaticCredentialsProvider(credentials), caching)

        CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context(Result.failure(ex), credentials, chain))

        assertEquals(credentials, caching.rejected)
        assertEquals(true, ex.sdkErrorMetadata.attributes.getOrNull(CredentialsMarkedForRefresh))
    }

    @Test
    fun testDoesNotMarkTheFailureForCredentialsThatCannotBeRefreshed() = runTest {
        // Static keys, for example from the environment through the default chain: a retry would re-sign the same key.
        val ex = serviceException("ExpiredToken")
        val static = credentials.copy(attributes = attributesOf { CredentialsRefreshBehaviorKey to CredentialsRefreshBehavior.NonRefreshable })
        val provider = RecordingCachingProvider()

        CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context(Result.failure(ex), static, provider))

        assertEquals(static, provider.rejected, "still invalidated")
        assertNull(ex.sdkErrorMetadata.attributes.getOrNull(CredentialsMarkedForRefresh), "but not retried")
    }

    @Test
    fun testDoesNotMarkTheFailureWhenInvalidationFails() = runTest {
        val ex = serviceException("ExpiredToken")
        val provider = RecordingCachingProvider(failOnInvalidate = true)

        CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context(Result.failure(ex), credentials, provider))

        assertNull(ex.sdkErrorMetadata.attributes.getOrNull(CredentialsMarkedForRefresh))
    }

    @Test
    fun testInvalidatesOnRejectedCredentials() = runTest {
        val provider = RecordingProvider()
        val ex = serviceException("ExpiredToken")
        val context = context(Result.failure(ex), credentials, provider)

        val result = CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context)

        assertEquals(credentials, provider.rejected)
        // the interceptor reports the invalidation, it does not change what the caller sees
        assertEquals(ex, result.exceptionOrNull())
    }

    @Test
    fun testInvalidatesOnEveryRejectionCode() = runTest {
        listOf("ExpiredToken", "ExpiredTokenException").forEach { code ->
            val provider = RecordingProvider()
            val context = context(Result.failure(serviceException(code)), credentials, provider)

            CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context)

            assertEquals(credentials, provider.rejected, "expected `$code` to invalidate")
        }
    }

    @Test
    fun testIgnoresAccessDenied() = runTest {
        val provider = RecordingProvider()
        val context = context(Result.failure(serviceException("AccessDenied")), credentials, provider)

        CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context)

        // AccessDenied usually means the credentials are fine and the principal lacks permission; refreshing them
        // would send the same request again with the same outcome.
        assertNull(provider.rejected)
    }

    @Test
    fun testIgnoresACodeTheOperationModels() = runTest {
        val interceptor = CredentialsInvalidationInterceptor(modeledErrorCodes = setOf("ExpiredTokenException"))

        val modeled = RecordingProvider()
        interceptor.modifyBeforeAttemptCompletion(context(Result.failure(serviceException("ExpiredTokenException")), credentials, modeled))
        // The operation models the error for something other than the signing credentials, such as an expired token in
        // its input, so refreshing the credentials cannot resolve it.
        assertNull(modeled.rejected)

        val unmodeled = RecordingProvider()
        interceptor.modifyBeforeAttemptCompletion(context(Result.failure(serviceException("ExpiredToken")), credentials, unmodeled))
        assertEquals(credentials, unmodeled.rejected, "a code the operation does not model still invalidates")
    }

    @Test
    fun testIgnoresInvalidToken() = runTest {
        val provider = RecordingProvider()
        val context = context(Result.failure(serviceException("InvalidToken")), credentials, provider)

        CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context)

        // Services return InvalidToken for other tokens, such as a pagination or task token, not for expired credentials.
        assertNull(provider.rejected)
    }

    @Test
    fun testIgnoresUnrelatedFailure() = runTest {
        val provider = RecordingProvider()
        val context = context(Result.failure(serviceException("ThrottlingException")), credentials, provider)

        CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context)

        assertNull(provider.rejected)
    }

    @Test
    fun testIgnoresSuccess() = runTest {
        val provider = RecordingProvider()
        val context = context(Result.success("payload"), credentials, provider)

        val result = CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context)

        assertNull(provider.rejected)
        assertEquals("payload", result.getOrNull())
    }

    @Test
    fun testIgnoresMissingResolvedIdentity() = runTest {
        // an operation that resolved no identity - an unsigned or anonymous one - has nothing to invalidate
        val ex = serviceException("ExpiredToken")
        val context = context(Result.failure(ex), identity = null, provider = null)

        val result = CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context)

        assertEquals(ex, result.exceptionOrNull())
    }

    @Test
    fun testFailedInvalidationDoesNotReplaceServiceError() = runTest {
        val provider = RecordingProvider(failOnInvalidate = true)
        val ex = serviceException("ExpiredToken")
        val context = context(Result.failure(ex), credentials, provider)

        val result = CredentialsInvalidationInterceptor().modifyBeforeAttemptCompletion(context)

        assertTrue(result.isFailure)
        assertEquals(ex, result.exceptionOrNull())
    }

    private fun serviceException(errorCode: String) = ServiceException().apply {
        sdkErrorMetadata.attributes[ServiceErrorMetadata.ErrorCode] = errorCode
    }

    private fun context(
        response: Result<Any>,
        identity: Identity?,
        provider: IdentityProvider?,
    ) = object : ResponseInterceptorContext<Any, Any, HttpRequest, HttpResponse?> {
        override val executionContext = ExecutionContext.build {
            identity?.let { attributes[HttpOperationContext.ResolvedIdentity] = it }
            provider?.let { attributes[HttpOperationContext.ResolvedIdentityProvider] = it }
        }
        override val request = Unit
        override val response = response
        override val protocolRequest = HttpRequest { }
        override val protocolResponse = null
    }
}
