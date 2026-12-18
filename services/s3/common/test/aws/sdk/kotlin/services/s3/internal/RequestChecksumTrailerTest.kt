/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.services.s3.internal

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.PutObjectRequest
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.http.Headers
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.readAll
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestConnection
import aws.smithy.kotlin.runtime.httptest.buildTestConnection
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import aws.smithy.kotlin.runtime.io.use
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RequestChecksumTrailerTest {
    private fun connection() = buildTestConnection {
        expect(HttpResponse(HttpStatusCode.OK, Headers.Empty, HttpBody.Empty))
    }

    private fun client(connection: TestConnection, awsChunked: Boolean) = S3Client {
        region = "us-east-1"
        credentialsProvider = StaticCredentialsProvider {
            accessKeyId = "accessKeyId"
            secretAccessKey = "secretAccessKey"
        }
        httpClient = connection
        enableAwsChunked = awsChunked
    }

    private val request = PutObjectRequest {
        bucket = "test"
        key = "key"
        body = object : ByteStream.SourceStream() {
            private val bytes = "Hello world".encodeToByteArray()
            override val contentLength: Long = bytes.size.toLong()
            override val isOneShot: Boolean = true
            override fun readFrom(): SdkSource = bytes.source()
        }
    }

    @Test
    fun testChecksumIsSentInATrailerByDefault() = runTest {
        val connection = connection()
        client(connection, awsChunked = true).use { it.putObject(request) }
        val sent = connection.requests().single().actual
        assertEquals("x-amz-checksum-crc32", sent.headers["x-amz-trailer"])
        assertEquals("aws-chunked", sent.headers["Content-Encoding"])
        assertNull(sent.headers["x-amz-checksum-crc32"])
    }

    @Test
    fun testChecksumIsSentInAHeaderWhenAwsChunkedIsDisabled() = runTest {
        val connection = connection()
        client(connection, awsChunked = false).use { it.putObject(request) }
        val sent = connection.requests().single().actual
        assertNull(sent.headers["x-amz-trailer"])
        assertNull(sent.headers["Content-Encoding"])
        assertEquals("i9aeUg==", sent.headers["x-amz-checksum-crc32"])
        assertEquals("Hello world", sent.body.readAll()?.decodeToString())
    }
}
