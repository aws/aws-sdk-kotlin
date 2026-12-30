/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.tests.codegen.checksums

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.runtime.http.interceptors.IgnoreCompositeFlexibleChecksumResponseInterceptor
import aws.sdk.kotlin.test.sep.TestClient
import aws.sdk.kotlin.test.sep.auth.TestAuthSchemeParameters
import aws.sdk.kotlin.test.sep.auth.TestAuthSchemeProvider
import aws.sdk.kotlin.test.sep.httpChecksumOperation
import aws.sdk.kotlin.test.sep.httpChecksumStreamingOperation
import aws.sdk.kotlin.test.sep.model.ChecksumAlgorithm
import aws.sdk.kotlin.test.sep.model.HttpChecksumOperationRequest
import aws.sdk.kotlin.test.sep.model.ValidationMode
import aws.sdk.kotlin.tests.codegen.checksums.utils.HeaderSetter
import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.auth.AuthOption
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningAttributes
import aws.smithy.kotlin.runtime.client.RequestInterceptorContext
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.client.config.ResponseHttpChecksumConfig
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.fromFile
import aws.smithy.kotlin.runtime.http.*
import aws.smithy.kotlin.runtime.http.auth.sigV4
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngine
import aws.smithy.kotlin.runtime.http.interceptors.ChecksumMismatchException
import aws.smithy.kotlin.runtime.http.interceptors.FlexibleChecksumsResponseInterceptor
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.operation.HttpDeserializer
import aws.smithy.kotlin.runtime.http.operation.HttpSerializer
import aws.smithy.kotlin.runtime.http.operation.SdkHttpOperation
import aws.smithy.kotlin.runtime.http.operation.roundTrip
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import aws.smithy.kotlin.runtime.time.Instant
import kotlinx.coroutines.runBlocking
import software.amazon.smithy.model.node.Node
import software.amazon.smithy.model.node.ObjectNode
import java.io.File
import kotlin.test.*

/**
 * Runs the test cases defined by the flexible checksums SEP against a client generated from the SEP's test model.
 */
class SepTestCasesTest {
    // The runtime doesn't support these algorithms yet, so their cases are skipped
    private val unsupportedAlgorithms = Regex("crc64nvme|sha512|xxhash", RegexOption.IGNORE_CASE)

    private fun cases(file: String): List<ObjectNode> {
        val text = checkNotNull(this::class.java.getResource("/sep/$file")) { "missing test case file $file" }.readText()
        return Node.parse(text).expectArrayNode().elements
            .map { it.expectObjectNode() }
            .filterNot { unsupportedAlgorithms.containsMatchIn(Node.printJson(it)) }
    }

    private fun ObjectNode.string(name: String): String? = getStringMember(name).map { it.value }.orElse(null)

    private fun ObjectNode.stringMap(name: String): Map<String, String> = getObjectMember(name)
        .map { obj -> obj.stringMap.mapValues { it.value.expectStringNode().value } }
        .orElse(emptyMap())

    private fun ObjectNode.stringList(name: String): List<String> = getArrayMember(name)
        .map { arr -> arr.elements.map { it.expectStringNode().value } }
        .orElse(emptyList())

    /** Converts a test case's algorithm name (e.g., `Crc64Nvme`) to the modeled enum value (e.g., `CRC64NVME`) */
    private fun algorithmOf(name: String): ChecksumAlgorithm = ChecksumAlgorithm.fromValue(name.uppercase())

    private class Captured {
        var request: HttpRequest? = null
        var body: String? = null
    }

    private fun engine(
        captured: Captured = Captured(),
        responseHeaders: Headers = Headers.Empty,
        responseBody: ByteArray = ByteArray(0),
        status: (attempt: Int) -> HttpStatusCode = { HttpStatusCode.OK },
        onAttempt: (attempt: Int) -> Unit = {},
    ) = TestEngine { _, request ->
        captured.request = request
        captured.body = request.body.readAll()?.decodeToString()
        val attempt = ++attempts
        onAttempt(attempt)
        val body = object : HttpBody.SourceContent() {
            override val contentLength: Long = responseBody.size.toLong()
            override val isOneShot: Boolean = false
            override fun readFrom(): SdkSource = responseBody.source()
        }
        HttpCall(request, HttpResponse(status(attempt), responseHeaders, body), Instant.now(), Instant.now())
    }

    private var attempts = 0

    private val signedAuth = object : TestAuthSchemeProvider {
        override suspend fun resolveAuthScheme(params: TestAuthSchemeParameters): List<AuthOption> = listOf(sigV4())
    }

    /**
     * Turns off payload signing, as the S3 client does for unsigned payloads over HTTPS
     */
    private val unsignedPayload = object : HttpInterceptor {
        override fun readBeforeExecution(context: RequestInterceptorContext<Any>) {
            context.executionContext[AwsSigningAttributes.PayloadSigningEnabled] = false
        }
    }

    /**
     * How a streaming request is signed. The test model's operations are `@optionalAuth`, so the generated client
     * uses anonymous auth unless a SigV4 auth scheme provider is configured.
     */
    private enum class Signing { SIGNED_PAYLOAD, UNSIGNED_PAYLOAD, ANONYMOUS }

    private fun client(
        engine: HttpClientEngine,
        signing: Signing = Signing.SIGNED_PAYLOAD,
        block: TestClient.Config.Builder.() -> Unit = {},
    ) = TestClient {
        region = "us-east-1"
        httpClient = engine
        credentialsProvider = StaticCredentialsProvider(Credentials("AKID", "SECRET"))
        if (signing != Signing.ANONYMOUS) authSchemeProvider = signedAuth
        if (signing == Signing.UNSIGNED_PAYLOAD) interceptors += unsignedPayload
        block()
    }

    private fun oneShotStream(payload: String) = object : ByteStream.SourceStream() {
        private val bytes = payload.encodeToByteArray()
        override val contentLength: Long = bytes.size.toLong()
        override val isOneShot: Boolean = true
        override fun readFrom(): SdkSource = bytes.source()
    }

    private fun assertHeaders(request: HttpRequest, expected: Map<String, String>, forbidden: List<String>, doc: String) {
        expected.forEach { (name, value) -> assertEquals(value, request.headers[name], "$doc: header $name") }
        forbidden.forEach { name -> assertNull(request.headers[name], "$doc: header $name should not be sent") }
    }

    @Test
    fun requestChecksumCalculation() = runBlocking {
        cases("test-request-checksum-calculation.json").forEach { case ->
            val doc = case.string("documentation")!!
            val captured = Captured()
            client(engine(captured)).use { client ->
                val call = suspend {
                    client.httpChecksumOperation {
                        body = case.string("requestPayload")!!.encodeToByteArray()
                        checksumAlgorithm = case.string("checksumAlgorithm")?.let(::algorithmOf)
                    }
                }
                if (case.string("expectError") != null) {
                    assertFailsWith<ClientException>(doc) { call() }
                } else {
                    call()
                    assertHeaders(captured.request!!, case.stringMap("expectHeaders"), emptyList(), doc)
                }
            }
        }
    }

    @Test
    fun streamingRequestChecksumCalculation() = runBlocking {
        for (signing in Signing.entries) {
            cases("test-streaming-request-checksum-calculation.json").forEach { case ->
                val doc = "${case.string("documentation")} ($signing)"
                val signed = signing == Signing.SIGNED_PAYLOAD
                val captured = Captured()
                client(engine(captured), signing).use { client ->
                    val call = suspend {
                        client.httpChecksumStreamingOperation {
                            body = oneShotStream(case.string("requestPayload")!!)
                            checksumAlgorithm = case.string("checksumAlgorithm")?.let(::algorithmOf)
                        }
                    }
                    if (case.string("expectError") != null) {
                        assertFailsWith<ClientException>(doc) { call() }
                    } else {
                        call()
                        val request = captured.request!!
                        assertHeaders(request, case.stringMap("expectHeaders"), emptyList(), doc)
                        val expectedSha256 = if (signed) {
                            "STREAMING-AWS4-HMAC-SHA256-PAYLOAD-TRAILER"
                        } else {
                            "STREAMING-UNSIGNED-PAYLOAD-TRAILER"
                        }
                        assertEquals(expectedSha256, request.headers["x-amz-content-sha256"], doc)
                        assertEquals("aws-chunked", request.headers["Content-Encoding"], doc)
                        assertEquals(
                            case.string("requestPayload")!!.length.toString(),
                            request.headers["X-Amz-Decoded-Content-Length"],
                            doc,
                        )
                        if (signing == Signing.ANONYMOUS) assertNull(request.headers["Authorization"], doc)
                        assertTrue(
                            request.headers["Content-Length"] != null || request.headers["Transfer-Encoding"] == "chunked",
                            doc,
                        )
                        if (signed) {
                            assertContains(captured.body!!, "x-amz-trailer-signature:", message = doc)
                        } else {
                            assertFalse(captured.body!!.contains("signature"), doc)
                        }
                        case.stringMap("expectTrailers").forEach { (name, value) ->
                            assertContains(captured.body!!, "$name:$value", message = doc)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun userProvidedChecksum() = runBlocking {
        cases("test-user-provided-checksum.json").forEach { case ->
            val doc = case.string("documentation")!!
            val value = case.string("checksumValue")!!
            val captured = Captured()
            client(engine(captured)).use { client ->
                client.httpChecksumOperation {
                    body = case.string("requestPayload")!!.encodeToByteArray()
                    when (case.string("checksumAlgorithm")!!) {
                        "Crc32" -> checksumCrc32 = value
                        "Crc32C" -> checksumCrc32C = value
                        "Crc64Nvme" -> checksumCrc64Nvme = value
                        "Sha1" -> checksumSha1 = value
                        "Sha256" -> checksumSha256 = value
                        "Sha512" -> checksumSha512 = value
                        "Md5" -> checksumMd5 = value
                        "XxHash64" -> checksumXxhash64 = value
                        "XxHash3" -> checksumXxhash3 = value
                        "XxHash128" -> checksumXxhash128 = value
                        "Foo" -> checksumFoo = value
                        else -> fail("$doc: unknown checksum member")
                    }
                }
                val request = captured.request!!
                assertHeaders(request, case.stringMap("expectHeaders"), case.stringList("forbidHeaders"), doc)
                val checksumHeaders = request.headers.names().filter {
                    it.startsWith("x-amz-checksum-", ignoreCase = true)
                }
                assertEquals(case.stringMap("expectHeaders").keys, checksumHeaders.map { it.lowercase() }.toSet(), doc)
            }
        }
    }

    @Test
    fun s3CustomizationResponseChecksumValidation() = runBlocking {
        cases("test-s3-customization-response-checksum-validation.json").forEach { case ->
            val doc = case.string("documentation")!!
            val responseHeaders = Headers { case.stringMap("responseHeaders").forEach { (k, v) -> append(k, v) } }
            val payload = case.string("responsePayload")!!.encodeToByteArray()
            val client = SdkHttpClient(
                TestEngine { _, request ->
                    HttpCall(request, HttpResponse(HttpStatusCode.OK, responseHeaders, HttpBody.fromBytes(payload)), Instant.now(), Instant.now())
                },
            )
            val op = SdkHttpOperation.build<Unit, HttpResponse> {
                serializeWith = HttpSerializer.Unit
                deserializeWith = HttpDeserializer.Identity
                operationName = "GetObject"
                serviceName = "S3"
            }
            op.interceptors.add(
                IgnoreCompositeFlexibleChecksumResponseInterceptor(false, ResponseHttpChecksumConfig.WHEN_SUPPORTED, null),
            )

            assertEquals("success", case.getObjectMember("expect").get().string("kind"), doc)
            op.roundTrip(client, Unit)
            // Composite checksums are not validated
            assertNull(op.context.getOrNull(FlexibleChecksumsResponseInterceptor.ChecksumHeaderValidated), doc)
        }
    }

    @Test
    fun responseChecksumValidation() = runBlocking {
        cases("test-response-checksum-validation.json").forEach { case ->
            val doc = case.string("documentation")!!
            val responseHeaders = Headers { case.stringMap("responseHeaders").forEach { (k, v) -> append(k, v) } }
            val captured = Captured()
            var validatedHeader: String? = null
            val reader = object : HttpInterceptor {
                override fun readAfterExecution(context: ResponseInterceptorContext<Any, Any, HttpRequest?, HttpResponse?>) {
                    validatedHeader = context.executionContext.getOrNull(FlexibleChecksumsResponseInterceptor.ChecksumHeaderValidated)
                }
            }
            val engine = engine(captured, responseHeaders, case.string("responsePayload")!!.encodeToByteArray())
            client(engine) { interceptors += reader }.use { client ->
                val call = suspend {
                    client.httpChecksumOperation { body = "Hello world".encodeToByteArray() }
                }
                val expect = case.getObjectMember("expect").get()
                when (expect.string("kind")) {
                    "success" -> {
                        call()
                        assertEquals(responseHeaders.names().single(), validatedHeader, doc)
                    }

                    "skipped" -> {
                        call()
                        assertNull(validatedHeader, doc)
                    }

                    "failure" -> {
                        val ex = assertFailsWith<ChecksumMismatchException>(doc) { call() }
                        assertContains(ex.message!!, expect.string("calculatedChecksum")!!, message = doc)
                        assertContains(ex.message!!, responseHeaders[responseHeaders.names().single()]!!, message = doc)
                    }

                    else -> fail("$doc: unknown expectation")
                }

                // The SDK asks the service for response checksums by default
                assertEquals("ENABLED", captured.request!!.headers["x-amz-response-validation-mode"], doc)
            }
        }
    }

    @Test
    fun responseValidationIsNotRequestedWhenOnlyRequired() = runBlocking {
        val responseHeaders = Headers { append("x-amz-checksum-crc32", "bm90LWEtY2hlY2tzdW0=") }
        val captured = Captured()
        val engine = engine(captured, responseHeaders, "Hello world".encodeToByteArray())
        client(engine) { responseChecksumValidation = ResponseHttpChecksumConfig.WHEN_REQUIRED }.use { client ->
            client.httpChecksumOperation { body = "Hello world".encodeToByteArray() }
            assertNull(captured.request!!.headers["x-amz-response-validation-mode"])

            assertFailsWith<ChecksumMismatchException> {
                client.httpChecksumOperation {
                    body = "Hello world".encodeToByteArray()
                    validationMode = ValidationMode.Enabled
                }
            }
            assertEquals("ENABLED", captured.request!!.headers["x-amz-response-validation-mode"])
        }
    }

    @Test
    fun streamingRequestWithUserChecksumIsNotAwsChunked() = runBlocking {
        // Large enough to be eligible for aws-chunked, and replayable so that SigV4 can hash it
        val payload = ByteArray(2 * 1024 * 1024) { 'a'.code.toByte() }
        val body = object : ByteStream.SourceStream() {
            override val contentLength: Long = payload.size.toLong()
            override val isOneShot: Boolean = false
            override fun readFrom(): SdkSource = payload.source()
        }

        val captured = Captured()
        client(engine(captured)) { interceptors += HeaderSetter(mapOf("x-amz-checksum-crc32" to "user-value")) }.use { client ->
            client.httpChecksumStreamingOperation { this.body = body }
        }

        val request = captured.request!!
        assertEquals("user-value", request.headers["x-amz-checksum-crc32"])
        assertNull(request.headers["x-amz-trailer"])
        assertNull(request.headers["Content-Encoding"])
        assertFalse(request.headers["x-amz-content-sha256"].orEmpty().startsWith("STREAMING-"))
    }

    @Test
    fun checksumIsReusedOnRetry() = runBlocking {
        val file = File.createTempFile("flexible-checksums", ".bin").apply { deleteOnExit() }
        val size = 2 * 1024 * 1024
        file.writeBytes(ByteArray(size) { 'a'.code.toByte() })

        val trailers = mutableListOf<String>()
        val captured = Captured()
        val engine = engine(
            captured,
            status = { attempt -> if (attempt == 1) HttpStatusCode.InternalServerError else HttpStatusCode.OK },
            onAttempt = { attempt ->
                trailers += Regex("x-amz-checksum-crc32:([^\\r\\n]+)").find(captured.body!!)!!.groupValues[1]
                if (attempt == 1) {
                    file.writeBytes(ByteArray(size) { 'b'.code.toByte() })
                }
            },
        )

        client(engine).use { client ->
            client.httpChecksumStreamingOperation { body = ByteStream.fromFile(file) }
        }

        assertEquals(2, trailers.size)
        assertEquals(trailers[0], trailers[1])
    }

    @Test
    fun md5IsRejectedWhenSelected() = runBlocking {
        client(engine()).use { client ->
            assertFailsWith<ClientException> {
                client.httpChecksumOperation(
                    HttpChecksumOperationRequest {
                        body = "Hello world".encodeToByteArray()
                        checksumAlgorithm = ChecksumAlgorithm.Md5
                    },
                )
            }
        }
        Unit
    }
}
