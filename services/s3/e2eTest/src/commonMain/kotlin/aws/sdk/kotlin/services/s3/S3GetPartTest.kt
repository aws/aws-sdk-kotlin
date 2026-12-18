/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.e2etest

import aws.sdk.kotlin.services.s3.*
import aws.sdk.kotlin.services.s3.model.*
import aws.sdk.kotlin.services.s3.presigners.presignGetPart
import aws.sdk.kotlin.testing.withAllEngines
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.toByteArray
import aws.smithy.kotlin.runtime.http.SdkHttpClient
import aws.smithy.kotlin.runtime.http.complete
import aws.smithy.kotlin.runtime.http.toByteStream
import aws.smithy.kotlin.runtime.io.use
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class S3GetPartTest {
    private val client = S3TestUtils.createClient()
    private lateinit var testBucket: String

    @BeforeTest
    fun createResources(): Unit = runBlocking {
        testBucket = S3TestUtils.createTestBucket(client, "get-part")
    }

    @AfterTest
    fun cleanup(): Unit = runBlocking {
        try {
            if (::testBucket.isInitialized) {
                S3TestUtils.deleteBucket(client, testBucket)
            }
        } finally {
            client.close()
        }
    }

    private class UploadedPart(val partNumber: Int, val bytes: ByteArray, val eTag: String?, val checksumCrc32: String?)

    private suspend fun S3Client.startUpload(objKey: String, partContents: List<ByteArray>): Pair<String, List<UploadedPart>> {
        val uploadId = createMultipartUpload {
            bucket = testBucket
            key = objKey
            checksumAlgorithm = ChecksumAlgorithm.Crc32
        }.uploadId!!

        val parts = partContents.mapIndexed { idx, bytes ->
            val resp = uploadPart {
                bucket = testBucket
                key = objKey
                this.uploadId = uploadId
                partNumber = idx + 1
                checksumAlgorithm = ChecksumAlgorithm.Crc32
                body = ByteStream.fromBytes(bytes)
            }
            UploadedPart(idx + 1, bytes, resp.eTag, resp.checksumCrc32)
        }

        return uploadId to parts
    }

    private suspend fun S3Client.completeUpload(objKey: String, uploadId: String, parts: List<UploadedPart>) {
        completeMultipartUpload {
            bucket = testBucket
            key = objKey
            this.uploadId = uploadId
            multipartUpload {
                this.parts = parts.map {
                    CompletedPart {
                        partNumber = it.partNumber
                        eTag = it.eTag
                        checksumCrc32 = it.checksumCrc32
                    }
                }
            }
        }
    }

    private suspend fun S3Client.assertGetPart(
        objKey: String,
        uploadId: String,
        part: UploadedPart,
        expectedStatus: MultipartUploadStatus,
    ) {
        // The checksum mode is left unset to check that the SDK enables it by default
        val recorder = ChecksumModeRecorder()
        withConfig { interceptors += recorder }.use { s3 ->
            s3.getPart(
                GetPartRequest {
                    bucket = testBucket
                    key = objKey
                    this.uploadId = uploadId
                    partNumber = part.partNumber
                },
            ) { resp ->
                assertContentEquals(part.bytes, resp.body!!.toByteArray(), "part ${part.partNumber} body")
                assertEquals(part.bytes.size.toLong(), resp.contentLength)
                assertEquals(assertNotNull(part.eTag), resp.eTag)
                assertEquals(assertNotNull(part.checksumCrc32), resp.checksumCrc32)
                assertEquals(expectedStatus, resp.multipartUploadStatus)
            }
        }
        assertEquals("ENABLED", recorder.checksumModeSent, "part ${part.partNumber} checksum mode")
        assertEquals("x-amz-checksum-crc32", recorder.validatedChecksumHeader, "part ${part.partNumber} validated checksum")
    }

    @Test
    fun testGetPart(): Unit = runBlocking {
        s3WithAllEngines { engineName, s3 ->
            val objKey = "get-part-$engineName"
            // Parts other than the last must be at least 5 MiB
            val partContents = listOf(Random.nextBytes(5 * 1024 * 1024), Random.nextBytes(3 * 1024 * 1024))
            val (uploadId, parts) = s3.startUpload(objKey, partContents)

            parts.forEach { s3.assertGetPart(objKey, uploadId, it, MultipartUploadStatus.InProgress) }

            s3.completeUpload(objKey, uploadId, parts)

            parts.forEach { s3.assertGetPart(objKey, uploadId, it, MultipartUploadStatus.Completed) }
        }
    }

    @Test
    fun testGetPartWithRange(): Unit = runBlocking {
        s3WithAllEngines { engineName, s3 ->
            val objKey = "get-part-range-$engineName"
            val (uploadId, parts) = s3.startUpload(objKey, listOf(Random.nextBytes(1024)))
            val part = parts.single()

            s3.getPart(
                GetPartRequest {
                    bucket = testBucket
                    key = objKey
                    this.uploadId = uploadId
                    partNumber = part.partNumber
                    range = "bytes=10-19"
                },
            ) { resp ->
                assertContentEquals(part.bytes.copyOfRange(10, 20), resp.body!!.toByteArray())
                assertEquals(10L, resp.contentLength)
                assertEquals("bytes 10-19/1024", resp.contentRange)
            }
        }
    }

    @Test
    fun testGetPartNoSuchPart(): Unit = runBlocking {
        s3WithAllEngines { engineName, s3 ->
            val objKey = "get-part-missing-$engineName"
            val (uploadId, _) = s3.startUpload(objKey, listOf(Random.nextBytes(1024)))

            assertFailsWith<NoSuchPart> {
                s3.getPart(
                    GetPartRequest {
                        bucket = testBucket
                        key = objKey
                        this.uploadId = uploadId
                        partNumber = 2
                    },
                ) { }
            }
        }
    }

    @Test
    fun testPresignGetPart(): Unit = runBlocking {
        val objKey = "get-part-presigned"
        val (uploadId, parts) = client.startUpload(objKey, listOf(Random.nextBytes(1024)))
        val part = parts.single()

        val presignedRequest = client.presignGetPart(
            GetPartRequest {
                bucket = testBucket
                key = objKey
                this.uploadId = uploadId
                partNumber = part.partNumber
            },
            60.seconds,
        )

        withAllEngines { context ->
            val call = SdkHttpClient(context.engine).call(presignedRequest)
            try {
                assertEquals(200, call.response.status.value, "${context.name} status")
                assertContentEquals(part.bytes, call.response.body.toByteStream()?.toByteArray(), "${context.name} body")
            } finally {
                call.complete()
            }
        }
    }
}
