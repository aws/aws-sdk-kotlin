/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.services.s3.internal

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.ChecksumMode
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.smithy.kotlin.runtime.client.config.ResponseHttpChecksumConfig
import aws.smithy.kotlin.runtime.content.toByteArray
import aws.smithy.kotlin.runtime.http.Headers
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.interceptors.ChecksumMismatchException
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestConnection
import aws.smithy.kotlin.runtime.httptest.buildTestConnection
import aws.smithy.kotlin.runtime.io.use
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ResponseChecksumModeTest {
    private fun connection(checksum: String) = buildTestConnection {
        expect(
            HttpResponse(
                HttpStatusCode.OK,
                Headers { append("x-amz-checksum-crc32", checksum) },
                HttpBody.fromBytes("Hello world".encodeToByteArray()),
            ),
        )
    }

    private fun client(connection: TestConnection, validation: ResponseHttpChecksumConfig? = null) = S3Client {
        region = "us-east-1"
        credentialsProvider = StaticCredentialsProvider {
            accessKeyId = "accessKeyId"
            secretAccessKey = "secretAccessKey"
        }
        httpClient = connection
        validation?.let { responseChecksumValidation = it }
    }

    private val request = GetObjectRequest {
        bucket = "test"
        key = "key"
    }

    @Test
    fun testChecksumModeIsEnabledByDefault() = runTest {
        val connection = connection("i9aeUg==")
        client(connection).use { s3 -> s3.getObject(request) { it.body?.toByteArray() } }
        assertEquals("ENABLED", connection.requests().single().actual.headers["x-amz-checksum-mode"])
    }

    @Test
    fun testMismatchIsDetectedByDefault() = runTest {
        client(connection("bm90LWEtY2hlY2tzdW0=")).use { s3 ->
            assertFailsWith<ChecksumMismatchException> { s3.getObject(request) { it.body?.toByteArray() } }
        }
    }

    @Test
    fun testChecksumModeIsNotSentWhenOnlyRequired() = runTest {
        val connection = connection("bm90LWEtY2hlY2tzdW0=")
        client(connection, ResponseHttpChecksumConfig.WHEN_REQUIRED).use { s3 -> s3.getObject(request) { it.body?.toByteArray() } }
        assertNull(connection.requests().single().actual.headers["x-amz-checksum-mode"])
    }

    @Test
    fun testUserChecksumModeIsSentWhenOnlyRequired() = runTest {
        val connection = connection("i9aeUg==")
        client(connection, ResponseHttpChecksumConfig.WHEN_REQUIRED).use { s3 ->
            s3.getObject(request.copy { checksumMode = ChecksumMode.Enabled }) { it.body?.toByteArray() }
        }
        assertEquals("ENABLED", connection.requests().single().actual.headers["x-amz-checksum-mode"])
    }
}
