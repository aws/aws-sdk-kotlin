/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.e2etest

import aws.sdk.kotlin.e2etest.S3TestUtils.responseCodeFromPut
import aws.sdk.kotlin.services.s3.*
import aws.sdk.kotlin.services.s3.model.*
import aws.sdk.kotlin.services.s3.presigners.presignPutObject
import aws.smithy.kotlin.runtime.ErrorMetadata
import aws.smithy.kotlin.runtime.ServiceErrorMetadata
import aws.smithy.kotlin.runtime.ServiceException
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.client.config.ResponseHttpChecksumConfig
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.toByteArray
import aws.smithy.kotlin.runtime.hashing.*
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.interceptors.ResponseChecksumAttributes
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import aws.smithy.kotlin.runtime.io.use
import aws.smithy.kotlin.runtime.text.encoding.encodeBase64String
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/**
 * End-to-end tests of flexible checksum behavior against S3
 */
class S3FlexibleChecksumsTest {
    private val client = S3TestUtils.createClient()
    private lateinit var testBucket: String

    @BeforeTest
    fun setUp(): Unit = runBlocking {
        testBucket = S3TestUtils.createTestBucket(client, "flexchex")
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
    fun testUploadWithEachNewAlgorithm(): Unit = runBlocking {
        s3WithAllEngines { engineName, s3 ->
            NEW_ALGORITHMS.forEach { algorithm ->
                for (streaming in listOf(false, true)) {
                    val payload = Random.nextBytes(1024)
                    val expected = payload.hash(algorithm.hashFunction()).encodeBase64String()
                    val recorder = ChecksumRecorder()
                    val response = s3.withConfig { interceptors += recorder }.use {
                        it.putObject {
                            bucket = testBucket
                            key = "upload-$engineName-${algorithm.header}-$streaming"
                            body = if (streaming) oneShotStream(payload) else ByteStream.fromBytes(payload)
                            checksumAlgorithm = algorithm.algorithm
                        }
                    }

                    val doc = "$engineName ${algorithm.header} streaming=$streaming"
                    val request = recorder.requests.single()
                    if (streaming) {
                        assertEquals(algorithm.header, request.headers["x-amz-trailer"], doc)
                        assertEquals(expected, request.trailingHeaders[algorithm.header]?.await(), doc)
                    } else {
                        assertEquals(expected, request.headers[algorithm.header], doc)
                    }
                    assertEquals(expected, algorithm.fromPut(response), doc)
                }
            }
        }
    }

    @Test
    fun testDownloadWithEachNewAlgorithm(): Unit = runBlocking {
        s3WithAllEngines { engineName, s3 ->
            NEW_ALGORITHMS.forEach { algorithm ->
                val payload = Random.nextBytes(1024)
                val expected = payload.hash(algorithm.hashFunction()).encodeBase64String()
                val objKey = "download-$engineName-${algorithm.header}"
                s3.putObject {
                    bucket = testBucket
                    key = objKey
                    body = ByteStream.fromBytes(payload)
                    checksumAlgorithm = algorithm.algorithm
                }

                val recorder = ChecksumRecorder()
                s3.withConfig { interceptors += recorder }.use {
                    it.getObject(
                        GetObjectRequest {
                            bucket = testBucket
                            key = objKey
                        },
                    ) { resp ->
                        assertContentEquals(payload, resp.body!!.toByteArray())
                        assertEquals(expected, algorithm.fromGet(resp), algorithm.header)
                    }
                }
                assertEquals("ENABLED", recorder.requests.single().headers["x-amz-checksum-mode"], algorithm.header)
                assertEquals(algorithm.header, recorder.validatedChecksumHeader, "$engineName ${algorithm.header}")
            }
        }
    }

    @Test
    fun testDefaultAlgorithmHeader(): Unit = runBlocking {
        val payload = "Hello world".encodeToByteArray()
        val recorder = ChecksumRecorder()
        client.withConfig { interceptors += recorder }.use {
            it.putObject {
                bucket = testBucket
                key = "default-algorithm"
                body = ByteStream.fromBytes(payload)
            }
        }

        val request = recorder.requests.single()
        assertEquals("CRC32", request.headers["x-amz-sdk-checksum-algorithm"])
        assertEquals("i9aeUg==", request.headers["x-amz-checksum-crc32"])

        val stored = client.headObject {
            bucket = testBucket
            key = "default-algorithm"
            checksumMode = ChecksumMode.Enabled
        }
        assertEquals("i9aeUg==", stored.checksumCrc32)
    }

    @Test
    fun testUserMd5ChecksumIsPassedThrough(): Unit = runBlocking {
        val payload = "Hello world".encodeToByteArray()
        val md5 = payload.md5().encodeBase64String()
        val recorder = ChecksumRecorder()
        client.withConfig { interceptors += recorder }.use {
            it.putObject {
                bucket = testBucket
                key = "user-md5"
                body = ByteStream.fromBytes(payload)
                checksumMd5 = md5
            }
        }

        val request = recorder.requests.single()
        assertEquals(md5, request.headers["x-amz-checksum-md5"])
        assertNull(request.headers["x-amz-checksum-crc32"])
        assertNull(request.headers["x-amz-sdk-checksum-algorithm"])
    }

    @Test
    fun testChecksumIsReusedOnRetry(): Unit = runBlocking {
        s3WithAllEngines { engineName, s3 ->
            val original = Random.nextBytes(2 * 1024 * 1024)
            var current = original
            val body = object : ByteStream.SourceStream() {
                override val contentLength: Long = original.size.toLong()
                override val isOneShot: Boolean = false
                override fun readFrom(): SdkSource = current.source()
            }

            // Fail the first attempt after it was sent, then change the body before the retry
            val trailers = mutableListOf<String?>()
            val failFirstAttempt = object : HttpInterceptor {
                override suspend fun modifyBeforeAttemptCompletion(
                    context: ResponseInterceptorContext<Any, Any, HttpRequest, HttpResponse?>,
                ): Result<Any> {
                    trailers += context.protocolRequest.trailingHeaders["x-amz-checksum-crc32"]?.await()
                    if (trailers.size > 1) return context.response
                    current = Random.nextBytes(original.size)
                    return Result.failure(retryableException())
                }
            }

            val objKey = "retry-$engineName"
            assertFailsWith<S3Exception>(engineName) {
                s3.withConfig { interceptors += failFirstAttempt }.use {
                    it.putObject {
                        bucket = testBucket
                        key = objKey
                        this.body = body
                    }
                }
            }

            assertEquals(2, trailers.size, engineName)
            assertEquals(original.hash(Crc32()).encodeBase64String(), trailers[0], engineName)
            assertEquals(trailers[0], trailers[1], engineName)

            // S3 rejected the changed body because the retry sent the first attempt's checksum
            s3.getObject(
                GetObjectRequest {
                    bucket = testBucket
                    key = objKey
                },
            ) { resp ->
                assertContentEquals(original, resp.body!!.toByteArray(), engineName)
            }
        }
    }

    @Test
    fun testHeaderChecksumWhenAwsChunkedIsDisabled(): Unit = runBlocking {
        val payload = Random.nextBytes(1024)
        val recorder = ChecksumRecorder()
        client.withConfig {
            enableAwsChunked = false
            interceptors += recorder
        }.use {
            it.putObject {
                bucket = testBucket
                key = "aws-chunked-disabled"
                body = oneShotStream(payload)
            }
        }

        val request = recorder.requests.single()
        assertNull(request.headers["x-amz-trailer"])
        assertNull(request.headers["Content-Encoding"])
        assertEquals(payload.hash(Crc32()).encodeBase64String(), request.headers["x-amz-checksum-crc32"])

        client.getObject(
            GetObjectRequest {
                bucket = testBucket
                key = "aws-chunked-disabled"
            },
        ) { resp ->
            assertContentEquals(payload, resp.body!!.toByteArray())
        }
    }

    @Test
    fun testTrailerSigningModes(): Unit = runBlocking {
        mapOf(
            false to "STREAMING-UNSIGNED-PAYLOAD-TRAILER",
            true to "STREAMING-AWS4-HMAC-SHA256-PAYLOAD-TRAILER",
        ).forEach { (signedPayload, expectedSha256) ->
            val payload = Random.nextBytes(1024)
            val recorder = ChecksumRecorder()
            client.withConfig {
                payloadSigningEnabled = signedPayload
                interceptors += recorder
            }.use {
                it.putObject {
                    bucket = testBucket
                    key = "trailer-signed-$signedPayload"
                    body = oneShotStream(payload)
                }
            }

            val request = recorder.requests.single()
            assertEquals(expectedSha256, request.headers["x-amz-content-sha256"], "signedPayload=$signedPayload")
            assertEquals("x-amz-checksum-crc32", request.headers["x-amz-trailer"], "signedPayload=$signedPayload")

            client.getObject(
                GetObjectRequest {
                    bucket = testBucket
                    key = "trailer-signed-$signedPayload"
                },
            ) { resp ->
                assertContentEquals(payload, resp.body!!.toByteArray(), "signedPayload=$signedPayload")
            }
        }
    }

    @Test
    fun testPresignedPutWithChosenAlgorithm(): Unit = runBlocking {
        val contents = "presign-test"
        val sha256 = contents.encodeToByteArray().sha256().encodeBase64String()
        val wrongSha256 = "wrong".encodeToByteArray().sha256().encodeBase64String()

        suspend fun presignedPut(checksum: String): Int {
            val presigned = client.presignPutObject(
                PutObjectRequest {
                    bucket = testBucket
                    key = "presigned-sha256"
                    checksumAlgorithm = ChecksumAlgorithm.Sha256
                    checksumSha256 = checksum
                },
                60.seconds,
            )
            assertEquals("SHA256", presigned.headers["x-amz-sdk-checksum-algorithm"])
            assertEquals(checksum, presigned.headers["x-amz-checksum-sha256"])
            return responseCodeFromPut(client.config.httpClient, presigned, contents)
        }

        assertTrue(presignedPut(sha256) in 200..299)
        assertTrue(presignedPut(wrongSha256) in 400..499)
    }

    @Test
    fun testCompositeMultipartChecksumIsNotValidated(): Unit = runBlocking {
        val objKey = "multipart-composite"
        val parts = listOf(Random.nextBytes(5 * 1024 * 1024), Random.nextBytes(3 * 1024 * 1024))
        uploadMultipart(objKey, parts, ChecksumAlgorithm.Crc32, ChecksumType.Composite)

        val recorder = ChecksumRecorder()
        client.withConfig { interceptors += recorder }.use {
            it.getObject(
                GetObjectRequest {
                    bucket = testBucket
                    key = objKey
                },
            ) { resp ->
                assertContentEquals(parts.reduce { a, b -> a + b }, resp.body!!.toByteArray())
                assertTrue(resp.checksumCrc32!!.endsWith("-2"), "Expected a composite checksum: ${resp.checksumCrc32}")
            }
        }
        assertNull(recorder.validatedChecksumHeader)
    }

    @Test
    fun testFullObjectMultipartChecksumIsValidated(): Unit = runBlocking {
        val objKey = "multipart-full-object"
        val parts = listOf(Random.nextBytes(5 * 1024 * 1024), Random.nextBytes(3 * 1024 * 1024))
        val whole = parts.reduce { a, b -> a + b }
        uploadMultipart(objKey, parts, ChecksumAlgorithm.Crc64Nvme, ChecksumType.FullObject)

        val recorder = ChecksumRecorder()
        client.withConfig { interceptors += recorder }.use {
            it.getObject(
                GetObjectRequest {
                    bucket = testBucket
                    key = objKey
                },
            ) { resp ->
                assertContentEquals(whole, resp.body!!.toByteArray())
                assertEquals(whole.hash(Crc64Nvme()).encodeBase64String(), resp.checksumCrc64Nvme)
            }
        }
        assertEquals("x-amz-checksum-crc64nvme", recorder.validatedChecksumHeader)
    }

    @Test
    fun testRangedGetIsNotValidated(): Unit = runBlocking {
        val payload = Random.nextBytes(1024)
        client.putObject {
            bucket = testBucket
            key = "ranged"
            body = ByteStream.fromBytes(payload)
        }

        val recorder = ChecksumRecorder()
        client.withConfig { interceptors += recorder }.use {
            it.getObject(
                GetObjectRequest {
                    bucket = testBucket
                    key = "ranged"
                    range = "bytes=0-99"
                },
            ) { resp ->
                assertContentEquals(payload.copyOfRange(0, 100), resp.body!!.toByteArray())
                assertNull(resp.checksumCrc32)
            }
        }
        assertEquals("ENABLED", recorder.requests.single().headers["x-amz-checksum-mode"])
        assertNull(recorder.validatedChecksumHeader)
    }

    @Test
    fun testWhenRequiredValidation(): Unit = runBlocking {
        val payload = Random.nextBytes(1024)
        client.putObject {
            bucket = testBucket
            key = "when-required"
            body = ByteStream.fromBytes(payload)
        }

        for (enabled in listOf(false, true)) {
            val recorder = ChecksumRecorder()
            client.withConfig {
                responseChecksumValidation = ResponseHttpChecksumConfig.WHEN_REQUIRED
                interceptors += recorder
            }.use {
                it.getObject(
                    GetObjectRequest {
                        bucket = testBucket
                        key = "when-required"
                        if (enabled) checksumMode = ChecksumMode.Enabled
                    },
                ) { resp -> assertContentEquals(payload, resp.body!!.toByteArray()) }
            }

            val request = recorder.requests.single()
            if (enabled) {
                assertEquals("ENABLED", request.headers["x-amz-checksum-mode"])
                assertEquals("x-amz-checksum-crc32", recorder.validatedChecksumHeader)
            } else {
                assertNull(request.headers["x-amz-checksum-mode"])
                assertNull(recorder.validatedChecksumHeader)
            }
        }
    }

    @Test
    fun testHeadObjectDoesNotRequestChecksums(): Unit = runBlocking {
        client.putObject {
            bucket = testBucket
            key = "head"
            body = ByteStream.fromString("Hello world")
        }

        val recorder = ChecksumRecorder()
        val resp = client.withConfig { interceptors += recorder }.use {
            it.headObject {
                bucket = testBucket
                key = "head"
            }
        }
        assertNull(recorder.requests.single().headers["x-amz-checksum-mode"])
        assertNull(resp.checksumCrc32)
    }

    @Test
    fun testFeatureIds(): Unit = runBlocking {
        NEW_ALGORITHMS.forEach { algorithm ->
            val recorder = ChecksumRecorder()
            client.withConfig { interceptors += recorder }.use {
                it.putObject {
                    bucket = testBucket
                    key = "feature-ids"
                    body = ByteStream.fromString("Hello world")
                    checksumAlgorithm = algorithm.algorithm
                }
                it.getObject(
                    GetObjectRequest {
                        bucket = testBucket
                        key = "feature-ids"
                    },
                ) { }
            }

            val (put, get) = recorder.requests.map { it.featureIds() }
            assertTrue(put.containsAll(listOf("Z", algorithm.featureId)), "PutObject ${algorithm.header}: $put")
            assertTrue("b" in get, "GetObject: $get")
        }
    }

    private suspend fun uploadMultipart(
        objKey: String,
        parts: List<ByteArray>,
        algorithm: ChecksumAlgorithm,
        type: ChecksumType,
    ) {
        val uploadId = client.createMultipartUpload {
            bucket = testBucket
            key = objKey
            checksumAlgorithm = algorithm
            checksumType = type
        }.uploadId

        val completed = parts.mapIndexed { index, part ->
            val resp = client.uploadPart {
                bucket = testBucket
                key = objKey
                this.uploadId = uploadId
                partNumber = index + 1
                body = ByteStream.fromBytes(part)
                checksumAlgorithm = algorithm
            }
            CompletedPart {
                partNumber = index + 1
                eTag = resp.eTag
                checksumCrc32 = resp.checksumCrc32
                checksumCrc64Nvme = resp.checksumCrc64Nvme
            }
        }

        client.completeMultipartUpload {
            bucket = testBucket
            key = objKey
            this.uploadId = uploadId
            checksumType = type
            multipartUpload { this.parts = completed }
        }
    }
}

/**
 * The checksum algorithms added by the current flexible checksums specification
 */
private class NewAlgorithm(
    val algorithm: ChecksumAlgorithm,
    val header: String,
    val featureId: String,
    val hashFunction: () -> HashFunction,
    val fromPut: (PutObjectResponse) -> String?,
    val fromGet: (GetObjectResponse) -> String?,
)

private val NEW_ALGORITHMS = listOf(
    NewAlgorithm(ChecksumAlgorithm.Crc64Nvme, "x-amz-checksum-crc64nvme", "W", ::Crc64Nvme, { it.checksumCrc64Nvme }, { it.checksumCrc64Nvme }),
    NewAlgorithm(ChecksumAlgorithm.Sha512, "x-amz-checksum-sha512", "AF", ::Sha512, { it.checksumSha512 }, { it.checksumSha512 }),
    NewAlgorithm(ChecksumAlgorithm.Xxhash3, "x-amz-checksum-xxhash3", "AG", ::XxHash3, { it.checksumXxhash3 }, { it.checksumXxhash3 }),
    NewAlgorithm(ChecksumAlgorithm.Xxhash64, "x-amz-checksum-xxhash64", "AH", ::XxHash64, { it.checksumXxhash64 }, { it.checksumXxhash64 }),
    NewAlgorithm(ChecksumAlgorithm.Xxhash128, "x-amz-checksum-xxhash128", "AI", ::XxHash128, { it.checksumXxhash128 }, { it.checksumXxhash128 }),
)

/**
 * Records every request as sent and the response checksum header the SDK validated, if any
 */
private class ChecksumRecorder : HttpInterceptor {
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

/**
 * The business metric feature IDs in the request's user agent
 */
private fun HttpRequest.featureIds(): List<String> = headers["User-Agent"].orEmpty()
    .split(' ')
    .firstOrNull { it.startsWith("m/") }
    ?.removePrefix("m/")
    ?.split(',')
    .orEmpty()

private fun oneShotStream(payload: ByteArray) = object : ByteStream.SourceStream() {
    override val contentLength: Long = payload.size.toLong()
    override val isOneShot: Boolean = true
    override fun readFrom(): SdkSource = payload.source()
}

private fun retryableException() = ServiceException("Injected failure to force a retry").apply {
    sdkErrorMetadata.attributes[ErrorMetadata.Retryable] = true
    sdkErrorMetadata.attributes[ServiceErrorMetadata.ErrorType] = ServiceException.ErrorType.Server
}
