/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.services.s3.presigners

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.ChecksumAlgorithm
import aws.sdk.kotlin.services.s3.model.GetPartRequest
import aws.sdk.kotlin.services.s3.model.ObjectCannedAcl
import aws.sdk.kotlin.services.s3.model.PutObjectRequest
import aws.sdk.kotlin.services.s3.model.UploadPartRequest
import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.http.HttpCall
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngineBase
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngineConfig
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.io.use
import aws.smithy.kotlin.runtime.operation.ExecutionContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

class PresignersTest {
    @OptIn(InternalApi::class)
    @Test
    fun testPresignHeaders() = runTest {
        val req = PutObjectRequest {
            bucket = "foo"
            key = "bar"
            acl = ObjectCannedAcl.BucketOwnerFullControl
        }

        val presigned = S3Client {
            region = "us-west-2"
            credentialsProvider = StaticCredentialsProvider {
                accessKeyId = "AKID"
                secretAccessKey = "secret"
            }
            httpClient = NoHttpEngine
        }.use { s3 ->
            s3.presignPutObject(req, 1.days)
        }

        val aclHeader = presigned.headers["x-amz-acl"]
        assertNotNull(aclHeader, "Expected x-amz-acl header to be included in presigned request")
        assertEquals("bucket-owner-full-control", aclHeader)

        val signedHeadersString = presigned.url.parameters.decodedParameters["X-Amz-SignedHeaders"]?.single()
        assertNotNull(signedHeadersString, "Expected X-Amz-SignedHeaders query parameter in URL")

        val signedHeaders = signedHeadersString.split(';')
        assertTrue(signedHeaders.contains("x-amz-acl"), "Expected x-amz-acl to be signed but only found $signedHeaders")
    }

    @Test
    fun testPresignGetPart() = runTest {
        val req = GetPartRequest {
            bucket = "foo"
            key = "bar"
            uploadId = "test-upload-id"
            partNumber = 1
        }

        val presigned = testClient().use { s3 -> s3.presignGetPart(req, 1.days) }
        val params = presigned.url.parameters.decodedParameters

        // S3 routes GetPart on a valueless `part` query marker. `part=true` is a different
        // resource, so the empty value is load-bearing. `part` is a prefix of `partNumber` but a
        // distinct parameter; both are asserted below so a collapse of one into the other shows up.
        assertEquals("", params["part"]?.single(), "Expected a valueless part marker in $params")
        assertEquals("test-upload-id", params["uploadId"]?.single())
        assertEquals("1", params["partNumber"]?.single())
        assertEquals(HttpMethod.GET, presigned.method)

        // The marker is only covered by the signature if it made it into the canonical query
        // string, so a signature plus the marker above is what makes the url usable.
        assertNotNull(params["X-Amz-Signature"]?.single(), "Expected X-Amz-Signature query parameter in URL")
    }

    @Test
    fun testPresignUploadPartOmitsPartMarker() = runTest {
        // UploadPart carries the same uploadId/partNumber pair as GetPart and must keep the url
        // it produced before GetPart was presignable. Its partNumber must not be mistaken for the
        // `part` marker, which is a prefix of it.
        val req = UploadPartRequest {
            bucket = "foo"
            key = "bar"
            uploadId = "test-upload-id"
            partNumber = 1
        }

        val presigned = testClient().use { s3 -> s3.presignUploadPart(req, 1.days) }
        val params = presigned.url.parameters.decodedParameters

        assertNull(params["part"], "Expected no part marker on an UploadPart url, found $params")
        assertEquals("test-upload-id", params["uploadId"]?.single())
        assertEquals("1", params["partNumber"]?.single())
        assertEquals(HttpMethod.PUT, presigned.method)
    }

    @Test
    fun testPresignPutObjectSignsChecksumHeaders() = runTest {
        val req = PutObjectRequest {
            bucket = "foo"
            key = "bar"
            checksumAlgorithm = ChecksumAlgorithm.Crc32
            checksumCrc32 = "dBBx+Q=="
        }

        val presigned = testClient().use { s3 -> s3.presignPutObject(req, 1.days) }
        val signedHeaders = presigned.url.parameters.decodedParameters["X-Amz-SignedHeaders"]!!.single().split(';')

        // S3 validates checksums sent as headers but ignores checksum query parameters
        assertEquals("CRC32", presigned.headers["x-amz-sdk-checksum-algorithm"])
        assertEquals("dBBx+Q==", presigned.headers["x-amz-checksum-crc32"])
        assertTrue(signedHeaders.containsAll(listOf("x-amz-checksum-crc32", "x-amz-sdk-checksum-algorithm")), "$signedHeaders")
    }

    @Test
    fun testPresignPutObjectHasNoDefaultChecksum() = runTest {
        val req = PutObjectRequest {
            bucket = "foo"
            key = "bar"
        }

        val presigned = testClient().use { s3 -> s3.presignPutObject(req, 1.days) }
        val params = presigned.url.parameters.decodedParameters

        assertTrue(params.keys.none { it.startsWith("x-amz-checksum-") || it == "x-amz-sdk-checksum-algorithm" }, "$params")
        assertTrue(presigned.headers.names().none { it.startsWith("x-amz-checksum-") }, "${presigned.headers}")
    }

    private fun testClient() = S3Client {
        region = "us-west-2"
        credentialsProvider = StaticCredentialsProvider {
            accessKeyId = "AKID"
            secretAccessKey = "secret"
        }
        httpClient = NoHttpEngine
    }
}

object NoHttpEngine : HttpClientEngineBase("no-http") {
    override val config: HttpClientEngineConfig = HttpClientEngineConfig.Default

    override suspend fun roundTrip(context: ExecutionContext, request: HttpRequest): HttpCall = error("Should not need HTTP round trip")
}
