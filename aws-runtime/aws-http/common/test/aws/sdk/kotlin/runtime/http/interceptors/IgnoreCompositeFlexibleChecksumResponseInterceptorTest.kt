/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.runtime.http.interceptors

import aws.smithy.kotlin.runtime.client.config.ResponseHttpChecksumConfig
import aws.smithy.kotlin.runtime.http.*
import aws.smithy.kotlin.runtime.http.interceptors.FlexibleChecksumsResponseInterceptor
import aws.smithy.kotlin.runtime.http.operation.HttpDeserializer
import aws.smithy.kotlin.runtime.http.operation.HttpSerializer
import aws.smithy.kotlin.runtime.http.operation.SdkHttpOperation
import aws.smithy.kotlin.runtime.http.operation.roundTrip
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.time.Instant
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IgnoreCompositeFlexibleChecksumResponseInterceptorTest {
    private suspend fun validatedHeader(headers: Headers): String? {
        val client = SdkHttpClient(
            TestEngine { _, request ->
                val response = HttpResponse(HttpStatusCode.OK, headers, HttpBody.fromBytes("Hello world".encodeToByteArray()))
                HttpCall(request, response, Instant.now(), Instant.now())
            },
        )
        val op = SdkHttpOperation.build<Unit, HttpResponse> {
            serializeWith = HttpSerializer.Unit
            deserializeWith = HttpDeserializer.Identity
            operationName = "TestOperation"
            serviceName = "TestService"
        }
        op.interceptors.add(IgnoreCompositeFlexibleChecksumResponseInterceptor(false, ResponseHttpChecksumConfig.WHEN_SUPPORTED, null))
        op.roundTrip(client, Unit)
        return op.context.getOrNull(FlexibleChecksumsResponseInterceptor.ChecksumHeaderValidated)
    }

    // Cases from the flexible checksums SEP's S3 customization tests
    @Test
    fun itSkipsCompositeChecksums() = runTest {
        listOf(
            "x-amz-checksum-crc32" to "rand-5",
            "x-amz-checksum-crc32c" to "rand-6",
            "x-amz-checksum-crc64nvme" to "rand-8",
            "x-amz-checksum-sha1" to "rand-9",
            "x-amz-checksum-sha256" to "rand-10",
        ).forEach { (name, value) ->
            assertNull(validatedHeader(Headers { append(name, value) }), name)
        }
    }

    @Test
    fun itValidatesAnotherChecksumWhenTheFirstIsComposite() = runTest {
        val headers = Headers {
            append("x-amz-checksum-crc32c", "rand-6")
            append("x-amz-checksum-crc32", "i9aeUg==")
        }
        assertEquals("x-amz-checksum-crc32", validatedHeader(headers))
    }

    @Test
    fun itValidatesFullObjectChecksums() = runTest {
        assertEquals("x-amz-checksum-crc32", validatedHeader(Headers { append("x-amz-checksum-crc32", "i9aeUg==") }))
    }
}
