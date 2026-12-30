/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.runtime.http.interceptors

import aws.sdk.kotlin.runtime.InternalSdkApi
import aws.smithy.kotlin.runtime.auth.awssigning.internal.setUnsignedAwsChunkedEncoding
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.toBuilder
import kotlin.coroutines.coroutineContext

/**
 * Sends the checksum trailers of a request which was not signed with SigV4 (e.g., because the operation uses
 * anonymous auth). Such a request gets `aws-chunked` content encoding with an unsigned trailer, as SigV4 signing would
 * have done with an unsigned payload.
 *
 * Requests without an `x-amz-trailer` header, requests already using `aws-chunked`, and requests signed with SigV4 are
 * left unchanged.
 */
@InternalSdkApi
public object UnsignedAwsChunkedInterceptor : HttpInterceptor {
    override suspend fun modifyBeforeTransmit(context: ProtocolRequestInterceptorContext<Any, HttpRequest>): HttpRequest {
        val request = context.protocolRequest
        if (!request.headers.contains("x-amz-trailer")) return request
        if (request.headers.getAll("Content-Encoding").orEmpty().any { it.contains("aws-chunked", ignoreCase = true) }) return request
        if (request.isSigV4Signed) return request

        return request.toBuilder().apply {
            setUnsignedAwsChunkedEncoding(trailingHeaders.build(), coroutineContext)
        }.build()
    }
}

private val HttpRequest.isSigV4Signed: Boolean
    get() = headers["Authorization"]?.startsWith("AWS4-") == true || url.parameters.decodedParameters.containsKey("X-Amz-Signature")
