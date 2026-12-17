/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.runtime.auth.credentials

import aws.smithy.kotlin.runtime.auth.awscredentials.CallerHasValidCachedCredentials
import aws.smithy.kotlin.runtime.auth.awscredentials.isNonRecoverableCredentialsError
import aws.smithy.kotlin.runtime.collections.attributesOf
import aws.smithy.kotlin.runtime.http.Headers
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngine
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.httptest.TestConnection
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.httptest.buildTestConnection
import aws.smithy.kotlin.runtime.time.Instant
import aws.smithy.kotlin.runtime.time.ManualClock
import aws.smithy.kotlin.runtime.time.TimestampFormat
import aws.smithy.kotlin.runtime.util.MapFilesystem
import aws.smithy.kotlin.runtime.util.PlatformProvider
import aws.smithy.kotlin.runtime.util.TestFile
import aws.smithy.kotlin.runtime.util.TestPlatformProvider
import aws.smithy.kotlin.runtime.util.WriteType
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SsoTokenProviderTest {
    @Test
    fun testCacheFilename() {
        assertEquals("d033e22ae348aeb5660fc2140aec35850c4da997.json", getCacheFilename("admin"))
        assertEquals("75e4d41276d8bd17f85986fc6cccef29fd725ce3.json", getCacheFilename("dev-scopes"))
    }

    private data class CacheBehaviorTestCase(
        val name: String,
        val currentTime: Instant,
        val cachedTokenContent: String,
        val expectedToken: SsoToken?,
        val refreshResponse: String?,
        val expectedTokenWritebackContent: String?,
        val expectedError: String?,
    ) {
        companion object {
            fun fromJson(json: JsonObject): CacheBehaviorTestCase {
                val name = (json["documentation"] as JsonPrimitive).content
                val currentTime = (json["currentTime"] as JsonPrimitive).content.let(Instant::fromIso8601)
                val cachedTokenJson = json["cachedToken"]!!.toString()
                val refreshResponse = json["refreshResponse"]?.toString()
                val expectedTokenWriteBack = json["expectedTokenWriteback"]?.toString()
                val expectedToken = json["expectedToken"]?.jsonObject?.let { tokenJson ->
                    val token = tokenJson["token"]!!.jsonPrimitive.content
                    val expiration = tokenJson["expiration"]!!.jsonPrimitive.content.let(Instant::fromIso8601)
                    SsoToken(token, expiration)
                }
                val expectedError = json["expectedException"]?.jsonPrimitive?.content

                return CacheBehaviorTestCase(name, currentTime, cachedTokenJson, expectedToken, refreshResponse, expectedTokenWriteBack, expectedError)
            }
        }
    }

    private fun expiredRefreshableToken(failure: HttpStatusCode): Pair<SsoTokenProvider, TestPlatformProvider> {
        val sessionName = "test-session"
        val cachePath = "/home/.aws/sso/cache/${getCacheFilename(sessionName)}"
        val contents = """
        {
            "startUrl": "https://d-123.awsapps.com/start",
            "region": "us-west-2",
            "accessToken": "cachedtoken",
            "expiresAt": "2021-12-25T13:00:00Z",
            "clientId": "clientid",
            "clientSecret": "YSBzZWNyZXQ=",
            "registrationExpiresAt": "2022-12-25T13:30:00Z",
            "refreshToken": "cachedrefreshtoken"
        }
        """
        val testPlatform = TestPlatformProvider.of(env = mapOf("HOME" to "/home"), fs = mapOf(cachePath to TestFile(contents)))
        val httpClient = buildTestConnection {
            // SSO OIDC is unavailable: the refresh fails transiently, and is retried by the client.
            repeat(3) { expect(HttpResponse(failure, Headers.Empty, HttpBody.Empty)) }
        }
        val provider = SsoTokenProvider(
            sessionName,
            "start-url",
            "sso-region",
            0.seconds,
            httpClient,
            testPlatform,
            ManualClock(Instant.fromIso8601("2021-12-25T13:30:00Z")),
        )
        return provider to testPlatform
    }

    @Test
    fun testAnExpiredTokenThatCannotBeRefreshedIsNonRecoverable() = runTest {
        val (provider, _) = expiredRefreshableToken(HttpStatusCode.ServiceUnavailable)

        val ex = assertFailsWith<InvalidSsoTokenException> { provider.resolve(attributesOf { CallerHasValidCachedCredentials to false }) }

        assertTrue(ex.isNonRecoverableCredentialsError(), "no valid cached credentials: the customer must sign in again")
    }

    @Test
    fun testAnExpiredTokenThatCannotBeRefreshedIsRecoverableWhileTheCachedCredentialsAreValid() = runTest {
        val (provider, _) = expiredRefreshableToken(HttpStatusCode.ServiceUnavailable)

        val ex = assertFails { provider.resolve(attributesOf { CallerHasValidCachedCredentials to true }) }

        assertFalse(ex.isNonRecoverableCredentialsError(), "the cached role credentials still authorize requests")
        ex.message.shouldContain("could not be refreshed")
        ex.message.shouldContain("aws sso login")
    }

    @Test
    fun testCacheLoadingAndRefreshTestSuite() = runTest {
        // these tests are from the SEP
        val testList = Json.parseToJsonElement(SSO_TOKEN_CACHE_BEHAVIOR_TEST_SUITE).jsonObject["cases"]!!.jsonArray

        testList.map { testCase ->
            runCatching {
                CacheBehaviorTestCase.fromJson(testCase.jsonObject)
            }.also {
                if (it.isFailure) {
                    fail("failed to parse test case: `$testCase`", it.exceptionOrNull())
                }
            }.getOrThrow()
        }
            .forEachIndexed { idx, testCase ->
                val sessionName = "test-session"
                val key = getCacheFilename(sessionName)
                val cachePath = "/home/.aws/sso/cache/$key"
                val testPlatform = TestPlatformProvider.of(
                    env = mapOf("HOME" to "/home"),
                    fs = mapOf(cachePath to TestFile(testCase.cachedTokenContent)),
                )

                val refreshBufferWindow = 0.seconds
                val testClock = ManualClock(testCase.currentTime)

                val httpClient = if (testCase.refreshResponse != null) {
                    buildTestConnection {
                        val body = testCase.refreshResponse.encodeToByteArray()
                        expect(HttpResponse(HttpStatusCode.OK, Headers.Empty, HttpBody.fromBytes(body)))
                    }
                } else {
                    TestConnection()
                }

                val tokenProvider = SsoTokenProvider(
                    sessionName,
                    // start url and region come from the profile not the cached token, values are irrelevant for the test
                    "start-url",
                    "sso-region",
                    refreshBufferWindow,
                    httpClient,
                    testPlatform,
                    testClock,
                )

                if (testCase.expectedError != null) {
                    val ex = assertFails {
                        tokenProvider.resolve()
                    }
                    ex.message.shouldContain(testCase.expectedError)
                } else {
                    val token = tokenProvider.resolve()
                    val actual = SsoToken(token.token, token.expiration!!)
                    assertEquals(testCase.expectedToken, actual, "[idx=$idx]: $testCase")

                    if (testCase.expectedTokenWritebackContent != null) {
                        val contents = assertNotNull(testPlatform.readFileOrNull(cachePath))
                        val written = deserializeSsoToken(contents)
                        val expected = deserializeSsoToken(testCase.expectedTokenWritebackContent.encodeToByteArray())
                        assertEquals(expected, written, "[idx=$idx]: $testCase")
                    }

                    if (testCase.refreshResponse != null) {
                        val fs = testPlatform.fs as MapFilesystem
                        val actualPermissions = fs.getFilePermissions(cachePath)
                        assertEquals(
                            "600",
                            actualPermissions,
                            """Expected `600` permissions on $cachePath for test "${testCase.name}"""",
                        )
                    }
                }
            }
    }

    private val now = Instant.fromIso8601("2026-11-09T12:00:00Z")

    /** A cached token with refresh metadata, expiring at [expiresAt]. */
    private fun refreshableToken(expiresAt: Instant) = """
        {
            "accessToken": "cachedtoken",
            "expiresAt": "${expiresAt.format(TimestampFormat.ISO_8601)}",
            "clientId": "clientid",
            "clientSecret": "YSBzZWNyZXQ=",
            "registrationExpiresAt": "2027-11-09T12:00:00Z",
            "refreshToken": "cachedrefreshtoken"
        }
    """.trimIndent()

    /** The SSO OIDC service rejecting the refresh token. */
    private fun invalidGrant() = HttpResponse(
        HttpStatusCode.BadRequest,
        Headers { append("X-Amzn-ErrorType", "InvalidGrantException") },
        HttpBody.fromBytes("""{"error":"invalid_grant"}""".encodeToByteArray()),
    )

    private fun provider(cachedToken: String, engine: HttpClientEngine, clock: ManualClock): SsoTokenProvider {
        val testPlatform = TestPlatformProvider.of(
            env = mapOf("HOME" to "/home"),
            fs = mapOf("/home/.aws/sso/cache/${getCacheFilename("test-session")}" to TestFile(cachedToken)),
        )
        return SsoTokenProvider("test-session", "start-url", "us-east-1", httpClient = engine, platformProvider = testPlatform, clock = clock)
    }

    @Test
    fun testExpiredTokenRefreshIsAttemptedAtMostOnceEvery30Seconds() = runTest {
        val clock = ManualClock(now)
        val engine = buildTestConnection {
            expect(invalidGrant())
            expect(invalidGrant())
        }
        val tokenProvider = provider(refreshableToken(expiresAt = now - 10.seconds), engine, clock)

        assertFailsWith<InvalidSsoTokenException> { tokenProvider.resolve() }
        assertEquals(1, engine.requests().size, "the first resolution attempts a refresh")

        clock.advance(5.seconds)
        val ex = assertFailsWith<InvalidSsoTokenException> { tokenProvider.resolve() }
        assertNotNull(ex.cause, "the error raised during the interval carries the last refresh failure")
        clock.advance(24.seconds)
        assertFailsWith<InvalidSsoTokenException> { tokenProvider.resolve() }
        assertEquals(1, engine.requests().size, "no refresh within 30 seconds of the last attempt")

        clock.advance(2.seconds)
        assertFailsWith<InvalidSsoTokenException> { tokenProvider.resolve() }
        assertEquals(2, engine.requests().size, "a refresh is attempted again once 30 seconds have passed")
    }

    @Test
    fun testACancelledRefreshPropagatesAndDoesNotStartTheInterval() = runTest {
        val clock = ManualClock(now)
        val responses = buildTestConnection { expect(invalidGrant()) }
        var calls = 0
        val engine = TestEngine { context, request ->
            calls++
            if (calls == 1) throw CancellationException("the caller was cancelled")
            responses.roundTrip(context, request)
        }
        val tokenProvider = provider(refreshableToken(expiresAt = now - 10.seconds), engine, clock)

        assertFailsWith<CancellationException> { tokenProvider.resolve() }
        assertFailsWith<InvalidSsoTokenException> { tokenProvider.resolve() }
        assertEquals(2, calls, "a cancelled refresh is not a failed attempt, so the next resolution refreshes")
    }

    @Test
    fun testAnExpiredTokenBetweenRefreshAttemptsIsRecoverableWhileTheCachedCredentialsAreValid() = runTest {
        val clock = ManualClock(now)
        val engine = buildTestConnection { expect(invalidGrant()) }
        val tokenProvider = provider(refreshableToken(expiresAt = now - 10.seconds), engine, clock)
        val validCached = attributesOf { CallerHasValidCachedCredentials to true }

        assertFails { tokenProvider.resolve(validCached) }
        clock.advance(5.seconds)
        val ex = assertFails { tokenProvider.resolve(validCached) }
        assertEquals(1, engine.requests().size, "no refresh within 30 seconds of the last attempt")
        assertFalse(ex.isNonRecoverableCredentialsError(), "the cached role credentials still authorize requests")

        val withoutCached = assertFailsWith<InvalidSsoTokenException> { tokenProvider.resolve() }
        assertTrue(withoutCached.isNonRecoverableCredentialsError())
    }

    @Test
    fun testValidTokenIsUsedBetweenRefreshAttempts() = runTest {
        val clock = ManualClock(now)
        val engine = buildTestConnection {
            expect(invalidGrant())
            expect(invalidGrant())
        }
        // Inside the 5-minute refresh window, but still valid.
        val tokenProvider = provider(refreshableToken(expiresAt = now + 2.minutes), engine, clock)

        assertEquals("cachedtoken", tokenProvider.resolve().token, "a failed refresh keeps the valid token")
        assertEquals(1, engine.requests().size)

        clock.advance(10.seconds)
        assertEquals("cachedtoken", tokenProvider.resolve().token)
        assertEquals(1, engine.requests().size, "no refresh within 30 seconds of the last attempt")

        clock.advance(21.seconds)
        assertEquals("cachedtoken", tokenProvider.resolve().token)
        assertEquals(2, engine.requests().size, "refresh attempts continue while the token is in the refresh window")
    }

    @Test
    fun testRefreshedTokenIsUsedWhenWritingItBackFails() = runTest {
        val clock = ManualClock(now)
        val engine = buildTestConnection {
            val body = """{"tokenType":"Bearer","accessToken":"newtoken","expiresIn":28800,"refreshToken":"newrefreshtoken"}"""
            expect(HttpResponse(HttpStatusCode.OK, Headers.Empty, HttpBody.fromBytes(body.encodeToByteArray())))
        }
        val testPlatform = TestPlatformProvider.of(
            env = mapOf("HOME" to "/home"),
            fs = mapOf("/home/.aws/sso/cache/${getCacheFilename("test-session")}" to TestFile(refreshableToken(expiresAt = now - 10.seconds))),
        )
        val readOnlyPlatform = object : PlatformProvider by testPlatform {
            override suspend fun writeFile(path: String, data: ByteArray, writeType: WriteType, mustExist: Boolean, permissions: String?) {
                error("read-only file system")
            }
        }
        val tokenProvider = SsoTokenProvider("test-session", "start-url", "us-east-1", httpClient = engine, platformProvider = readOnlyPlatform, clock = clock)

        assertEquals("newtoken", tokenProvider.resolve().token)
        assertEquals(1, engine.requests().size)

        clock.advance(5.seconds)
        assertEquals("newtoken", tokenProvider.resolve().token, "the refreshed token is used although the cache still holds the expired one")
        assertEquals(1, engine.requests().size, "a valid refreshed token is not refreshed again")
    }
}

// language=JSON
private const val SSO_TOKEN_CACHE_BEHAVIOR_TEST_SUITE = """
{
    "cases": [
        {
            "documentation": "Valid token with all fields",
            "currentTime": "2021-12-25T13:30:00Z",
            "cachedToken": {
                "startUrl": "https://d-123.awsapps.com/start",
                "region": "us-west-2",
                "accessToken": "cachedtoken",
                "expiresAt": "2021-12-25T21:30:00Z",
                "clientId": "clientid",
                "clientSecret": "YSBzZWNyZXQ=",
                "registrationExpiresAt": "2022-12-25T13:30:00Z",
                "refreshToken": "cachedrefreshtoken"
            },
            "expectedToken": {
                "token": "cachedtoken",
                "expiration": "2021-12-25T21:30:00Z"
            }
        },
        {
            "documentation": "Minimal valid cached token",
            "currentTime": "2021-12-25T13:30:00Z",
            "cachedToken": {
                "accessToken": "cachedtoken",
                "expiresAt": "2021-12-25T21:30:00Z"
            },
            "expectedToken": {
                "token": "cachedtoken",
                "expiration": "2021-12-25T21:30:00Z"
            }
        },
        {
            "documentation": "Minimal expired cached token",
            "currentTime": "2021-12-25T13:30:00Z",
            "cachedToken": {
                "accessToken": "cachedtoken",
                "expiresAt": "2021-12-25T13:00:00Z"
            },
            "expectedException": "SSO token for sso-session: test-session is expired"
        },
        {
            "documentation": "Expired token refresh with refresh token",
            "currentTime": "2021-12-25T13:30:00Z",
            "cachedToken": {
                "startUrl": "https://d-123.awsapps.com/start",
                "region": "us-west-2",
                "accessToken": "cachedtoken",
                "expiresAt": "2021-12-25T13:00:00Z",
                "clientId": "clientid",
                "clientSecret": "YSBzZWNyZXQ=",
                "registrationExpiresAt": "2022-12-25T13:30:00Z",
                "refreshToken": "cachedrefreshtoken"
            },
            "refreshResponse": {
                "tokenType": "Bearer",
                "accessToken": "newtoken",
                "expiresIn": 28800,
                "refreshToken": "newrefreshtoken"
            },
            "expectedTokenWriteback": {
                "startUrl": "https://d-123.awsapps.com/start",
                "region": "us-west-2",
                "accessToken": "newtoken",
                "expiresAt": "2021-12-25T21:30:00Z",
                "clientId": "clientid",
                "clientSecret": "YSBzZWNyZXQ=",
                "registrationExpiresAt": "2022-12-25T13:30:00Z",
                "refreshToken": "newrefreshtoken"
            },
            "expectedToken": {
                "token": "newtoken",
                "expiration": "2021-12-25T21:30:00Z"
            }
        },
        {
            "documentation": "Expired token refresh without new refresh token",
            "currentTime": "2021-12-25T13:30:00Z",
            "cachedToken": {
                "startUrl": "https://d-123.awsapps.com/start",
                "region": "us-west-2",
                "accessToken": "cachedtoken",
                "expiresAt": "2021-12-25T13:00:00Z",
                "clientId": "clientid",
                "clientSecret": "YSBzZWNyZXQ=",
                "registrationExpiresAt": "2022-12-25T13:30:00Z",
                "refreshToken": "cachedrefreshtoken"
            },
            "refreshResponse": {
                "tokenType": "Bearer",
                "accessToken": "newtoken",
                "expiresIn": 28800
            },
            "expectedTokenWriteback": {
                "startUrl": "https://d-123.awsapps.com/start",
                "region": "us-west-2",
                "accessToken": "newtoken",
                "expiresAt": "2021-12-25T21:30:00Z",
                "clientId": "clientid",
                "clientSecret": "YSBzZWNyZXQ=",
                "registrationExpiresAt": "2022-12-25T13:30:00Z"
            },
            "expectedToken": {
                "token": "newtoken",
                "expiration": "2021-12-25T21:30:00Z"
            }
        },
        {
            "documentation": "Expired token and expired client registration",
            "currentTime": "2021-12-25T13:30:00Z",
            "cachedToken": {
                "startUrl": "https://d-123.awsapps.com/start",
                "region": "us-west-2",
                "accessToken": "cachedtoken",
                "expiresAt": "2021-10-25T13:00:00Z",
                "clientId": "clientid",
                "clientSecret": "YSBzZWNyZXQ=",
                "registrationExpiresAt": "2021-11-25T13:30:00Z",
                "refreshToken": "cachedrefreshtoken"
            },
            "expectedException": "SSO token for sso-session: test-session is expired"
        }
    ]
}
"""
