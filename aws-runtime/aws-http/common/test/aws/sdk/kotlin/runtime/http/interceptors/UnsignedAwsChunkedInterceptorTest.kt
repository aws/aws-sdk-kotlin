/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.runtime.http.interceptors

import aws.smithy.kotlin.runtime.collections.get
import aws.smithy.kotlin.runtime.http.*
import aws.smithy.kotlin.runtime.http.operation.HttpDeserializer
import aws.smithy.kotlin.runtime.http.operation.HttpOperationContext
import aws.smithy.kotlin.runtime.http.operation.HttpSerializer
import aws.smithy.kotlin.runtime.http.operation.SdkHttpOperation
import aws.smithy.kotlin.runtime.http.operation.roundTrip
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.HttpRequestBuilder
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UnsignedAwsChunkedInterceptorTest {
    private val payload = "Hello world".encodeToByteArray()

    private suspend fun send(configure: HttpRequestBuilder.() -> Unit): Pair<HttpRequest, String?> {
        val op = SdkHttpOperation.build<Unit, Unit> {
            serializeWith = object : HttpSerializer.NonStreaming<Unit> {
                override fun serialize(context: ExecutionContext, input: Unit): HttpRequestBuilder = HttpRequestBuilder().apply {
                    body = object : HttpBody.SourceContent() {
                        override val contentLength: Long = payload.size.toLong()
                        override val isOneShot: Boolean = true
                        override fun readFrom(): SdkSource = payload.source()
                    }
                    configure()
                }
            }
            deserializeWith = HttpDeserializer.Unit
            operationName = "TestOperation"
            serviceName = "TestService"
        }
        op.interceptors.add(UnsignedAwsChunkedInterceptor)

        var sentBody: String? = null
        val client = SdkHttpClient(
            TestEngine { _, request ->
                sentBody = request.body.readAll()?.decodeToString()
                HttpCall(request, aws.smithy.kotlin.runtime.http.response.HttpResponse(HttpStatusCode.OK, Headers.Empty, HttpBody.Empty))
            },
        )
        op.roundTrip(client, Unit)
        return op.context[HttpOperationContext.HttpCallList].single().request to sentBody
    }

    private fun HttpRequestBuilder.addTrailer() {
        headers.append("x-amz-trailer", "x-amz-checksum-crc32")
        trailingHeaders.append("x-amz-checksum-crc32", CompletableDeferred("i9aeUg=="))
    }

    @Test
    fun itEncodesUnsignedRequestsWithTrailers() = runTest {
        val (request, body) = send { addTrailer() }
        assertEquals("aws-chunked", request.headers["Content-Encoding"])
        assertEquals("STREAMING-UNSIGNED-PAYLOAD-TRAILER", request.headers["x-amz-content-sha256"])
        assertEquals("11", request.headers["X-Amz-Decoded-Content-Length"])
        assertEquals("b\r\nHello world\r\n0\r\nx-amz-checksum-crc32:i9aeUg==\r\n\r\n", body)
    }

    @Test
    fun itLeavesRequestsWithoutTrailersUnchanged() = runTest {
        val (request, body) = send { }
        assertNull(request.headers["Content-Encoding"])
        assertEquals("Hello world", body)
    }

    @Test
    fun itLeavesSigV4SignedRequestsUnchanged() = runTest {
        val (request, body) = send {
            addTrailer()
            headers["Authorization"] = "AWS4-HMAC-SHA256 Credential=AKID/20201016/us-east-1/demo/aws4_request"
        }
        assertNull(request.headers["Content-Encoding"])
        assertEquals("Hello world", body)
    }

    @Test
    fun itLeavesPresignedRequestsUnchanged() = runTest {
        val (request, body) = send {
            addTrailer()
            url.parameters.decodedParameters.add("X-Amz-Signature", "abc")
        }
        assertNull(request.headers["Content-Encoding"])
        assertEquals("Hello world", body)
    }
}
