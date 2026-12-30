/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.runtime.http.interceptors

import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningAttributes
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.http.SdkHttpClient
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.operation.HttpDeserializer
import aws.smithy.kotlin.runtime.http.operation.HttpSerializer
import aws.smithy.kotlin.runtime.http.operation.SdkHttpOperation
import aws.smithy.kotlin.runtime.http.operation.roundTrip
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.request.toBuilder
import aws.smithy.kotlin.runtime.httptest.TestEngine
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EnableAwsChunkedForTrailersInterceptorTest {
    private suspend fun enableAwsChunked(withTrailer: Boolean): Boolean? {
        val op = SdkHttpOperation.build<Unit, Unit> {
            serializeWith = HttpSerializer.Unit
            deserializeWith = HttpDeserializer.Unit
            operationName = "TestOperation"
            serviceName = "TestService"
        }
        op.interceptors.add(
            object : HttpInterceptor {
                override suspend fun modifyBeforeSigning(context: ProtocolRequestInterceptorContext<Any, HttpRequest>): HttpRequest = if (withTrailer) {
                    context.protocolRequest.toBuilder().apply { headers.append("x-amz-trailer", "x-amz-checksum-crc32") }.build()
                } else {
                    context.protocolRequest
                }
            },
        )
        op.interceptors.add(EnableAwsChunkedForTrailersInterceptor)
        op.roundTrip(SdkHttpClient(TestEngine()), Unit)
        return op.context.getOrNull(AwsSigningAttributes.EnableAwsChunked)
    }

    @Test
    fun itEnablesAwsChunkedForRequestsWithTrailers() = runTest {
        assertEquals(true, enableAwsChunked(withTrailer = true))
    }

    @Test
    fun itLeavesRequestsWithoutTrailersAlone() = runTest {
        assertNull(enableAwsChunked(withTrailer = false))
    }
}
