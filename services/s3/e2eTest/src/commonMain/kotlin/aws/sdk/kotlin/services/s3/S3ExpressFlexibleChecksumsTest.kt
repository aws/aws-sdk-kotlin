/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.e2etest

import aws.sdk.kotlin.services.s3.*
import aws.sdk.kotlin.services.s3.model.*
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.toByteArray
import aws.smithy.kotlin.runtime.hashing.Crc32
import aws.smithy.kotlin.runtime.hashing.Crc64Nvme
import aws.smithy.kotlin.runtime.hashing.hash
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.interceptors.ResponseChecksumAttributes
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.io.use
import aws.smithy.kotlin.runtime.text.encoding.encodeBase64String
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.*

/**
 * End-to-end tests of flexible checksum behavior against S3 Express One Zone directory buckets
 */
class S3ExpressFlexibleChecksumsTest {
    companion object {
        private const val AVAILABILITY_ZONE = "usw2-az1" // us-west-2 availability zone 1
    }

    private val client = S3TestUtils.createClient()
    private lateinit var testBucket: String

    @BeforeTest
    fun setUp(): Unit = runBlocking {
        testBucket = S3TestUtils.createTestDirectoryBucket(client, AVAILABILITY_ZONE, "fc")
    }

    @AfterTest
    fun cleanUp(): Unit = runBlocking {
        try {
            if (::testBucket.isInitialized) {
                S3TestUtils.deleteBucket(client, testBucket)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun testDefaultAlgorithm(): Unit = runBlocking {
        val payload = Random.nextBytes(1024)
        val recorder = ExpressChecksumRecorder()
        client.withConfig { interceptors += recorder }.use {
            it.putObject {
                bucket = testBucket
                key = "default"
                body = ByteStream.fromBytes(payload)
            }
            it.getObject(
                GetObjectRequest {
                    bucket = testBucket
                    key = "default"
                },
            ) { resp ->
                assertContentEquals(payload, resp.body!!.toByteArray())
            }
        }

        val put = recorder.requests.first { it.method.name == "PUT" }
        assertEquals("CRC32", put.headers["x-amz-sdk-checksum-algorithm"])
        assertEquals(payload.hash(Crc32()).encodeBase64String(), put.headers["x-amz-checksum-crc32"])
        assertEquals("x-amz-checksum-crc32", recorder.validatedChecksumHeader)
    }

    @Test
    fun testCrc64Nvme(): Unit = runBlocking {
        val payload = Random.nextBytes(1024)
        val expected = payload.hash(Crc64Nvme()).encodeBase64String()
        val recorder = ExpressChecksumRecorder()
        client.withConfig { interceptors += recorder }.use {
            val putResp = it.putObject {
                bucket = testBucket
                key = "crc64nvme"
                body = ByteStream.fromBytes(payload)
                checksumAlgorithm = ChecksumAlgorithm.Crc64Nvme
            }
            assertEquals(expected, putResp.checksumCrc64Nvme)

            it.getObject(
                GetObjectRequest {
                    bucket = testBucket
                    key = "crc64nvme"
                },
            ) { resp ->
                assertContentEquals(payload, resp.body!!.toByteArray())
                assertEquals(expected, resp.checksumCrc64Nvme)
            }
        }
        assertEquals("x-amz-checksum-crc64nvme", recorder.validatedChecksumHeader)
    }
}

private class ExpressChecksumRecorder : HttpInterceptor {
    val requests = mutableListOf<HttpRequest>()

    var validatedChecksumHeader: String? = null
        private set

    override fun readBeforeTransmit(context: ProtocolRequestInterceptorContext<Any, HttpRequest>) {
        requests += context.protocolRequest
    }

    override fun readAfterExecution(context: ResponseInterceptorContext<Any, Any, HttpRequest?, HttpResponse?>) {
        validatedChecksumHeader = context.executionContext.getOrNull(ResponseChecksumAttributes.ValidatedChecksumHeader)
    }
}
