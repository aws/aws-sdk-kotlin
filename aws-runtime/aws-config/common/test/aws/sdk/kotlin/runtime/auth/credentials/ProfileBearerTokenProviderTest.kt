/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.runtime.auth.credentials

import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.time.Instant
import aws.smithy.kotlin.runtime.time.ManualClock
import aws.smithy.kotlin.runtime.util.TestFile
import aws.smithy.kotlin.runtime.util.TestPlatformProvider
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes

class ProfileBearerTokenProviderTest {
    @Test
    fun testDefaultProfile() = runTest {
        val sessionName = "my-session"
        val key = getCacheFilename(sessionName)
        val cachePath = "/home/.aws/sso/cache/$key"
        val expiresAt = Instant.fromIso8601("2022-07-07T14:30:00Z")
        val clock = ManualClock(expiresAt - 15.minutes)

        val testProvider = TestPlatformProvider.of(
            env = mapOf(
                "HOME" to "/home",
                "AWS_CONFIG_FILE" to "config",
            ),
            fs = mapOf(
                "config" to TestFile(
                    """
                [default]
                sso_session = $sessionName

                [sso-session $sessionName]
                sso_start_url = https://test-url
                sso_region = us-west-2
                    """.trimIndent(),
                ),
                cachePath to TestFile(
                    """
                {
                    "accessToken": "cachedtoken",
                    "expiresAt": "2022-07-07T14:30:00Z"
                }
                    """.trimIndent(),
                ),
            ),
        )

        val provider = ProfileBearerTokenProvider(
            platformProvider = testProvider,
            httpClient = TestEngine(),
            clock = clock,
        )
        val actual = provider.resolve()
        val expected = SsoToken("cachedtoken", expiresAt)
        assertEquals(expected, actual)
    }

    @Test
    fun testSsoSessionMissingStartUrl() = runTest {
        val sessionName = "my-session"
        val expiresAt = Instant.fromIso8601("2022-07-07T14:30:00Z")
        val clock = ManualClock(expiresAt - 15.minutes)

        val testProvider = TestPlatformProvider.of(
            env = mapOf(
                "HOME" to "/home",
                "AWS_CONFIG_FILE" to "config",
            ),
            fs = mapOf(
                "config" to TestFile(
                    """
                [default]
                sso_session = $sessionName

                [sso-session $sessionName]
                sso_region = us-west-2
                    """.trimIndent(),
                ),
            ),
        )

        val provider = ProfileBearerTokenProvider(
            platformProvider = testProvider,
            httpClient = TestEngine(),
            clock = clock,
        )
        val ex = assertFailsWith<ProviderConfigurationException> { provider.resolve() }
        ex.message.shouldContain("sso-session (my-session) missing `sso_start_url`")
    }

    @Test
    fun testSsoSessionMissingSsoRegion() = runTest {
        val sessionName = "my-session"
        val expiresAt = Instant.fromIso8601("2022-07-07T14:30:00Z")
        val clock = ManualClock(expiresAt - 15.minutes)

        val testProvider = TestPlatformProvider.of(
            env = mapOf(
                "HOME" to "/home",
                "AWS_CONFIG_FILE" to "config",
            ),
            fs = mapOf(
                "config" to TestFile(
                    """
                [default]
                sso_session = $sessionName

                [sso-session $sessionName]
                sso_start_url = https://test-url
                    """.trimIndent(),
                ),
            ),
        )

        val provider = ProfileBearerTokenProvider(
            platformProvider = testProvider,
            httpClient = TestEngine(),
            clock = clock,
        )
        val ex = assertFailsWith<ProviderConfigurationException> { provider.resolve() }
        ex.message.shouldContain("sso-session (my-session) missing `sso_region`")
    }

    @Test
    fun testProfileReferencingMissingSsoSession() = runTest {
        val sessionName = "my-session"
        val expiresAt = Instant.fromIso8601("2022-07-07T14:30:00Z")
        val clock = ManualClock(expiresAt - 15.minutes)

        val testProvider = TestPlatformProvider.of(
            env = mapOf(
                "HOME" to "/home",
                "AWS_CONFIG_FILE" to "config",
            ),
            fs = mapOf(
                "config" to TestFile(
                    """
                [default]
                sso_session = $sessionName
                    """.trimIndent(),
                ),
            ),
        )

        val provider = ProfileBearerTokenProvider(
            platformProvider = testProvider,
            httpClient = TestEngine(),
            clock = clock,
        )
        val ex = assertFailsWith<ProviderConfigurationException> { provider.resolve() }
        ex.message.shouldContain("profile (default) references non-existing sso_session = `$sessionName`")
    }

    private fun daemonProfileProvider(daemonLine: String, credentials: String = ""): ProfileBearerTokenProvider {
        val sessionName = "my-session"
        val key = getCacheFilename(sessionName)
        val testProvider = TestPlatformProvider.of(
            env = mapOf(
                "HOME" to "/home",
                "AWS_CONFIG_FILE" to "config",
                "AWS_SHARED_CREDENTIALS_FILE" to "credentials",
            ),
            fs = mapOf(
                "credentials" to TestFile(credentials),
                "config" to TestFile(
                    """
                [default]
                $daemonLine
                sso_session = $sessionName
                sso_account_id = 123456789012
                sso_role_name = role

                [sso-session $sessionName]
                sso_start_url = https://test-url
                sso_region = us-west-2
                    """.trimIndent(),
                ),
                "/home/.aws/sso/cache/$key" to TestFile(
                    """
                {
                    "accessToken": "cachedtoken",
                    "expiresAt": "2022-07-07T14:30:00Z"
                }
                    """.trimIndent(),
                ),
            ),
        )
        return ProfileBearerTokenProvider(
            platformProvider = testProvider,
            httpClient = TestEngine(),
            clock = ManualClock(Instant.fromIso8601("2022-07-07T14:30:00Z") - 15.minutes),
        )
    }

    @Test
    fun testCredentialDaemonProfileHasNoSsoSession() = runTest {
        val provider = daemonProfileProvider("credential_daemon = dev")
        val ex = assertFailsWith<ProviderConfigurationException> { provider.resolve() }
        ex.message.shouldContain("no bearer token providers available for profile `default`")
        ex.message.shouldContain("credential daemon")
    }

    @Test
    fun testCredentialDaemonInCredentialsFileHasNoSsoSession() = runTest {
        val provider = daemonProfileProvider("", credentials = "[default]\ncredential_daemon = dev")
        val ex = assertFailsWith<ProviderConfigurationException> { provider.resolve() }
        ex.message.shouldContain("no bearer token providers available for profile `default`")
        ex.message.shouldContain("credential daemon")
    }

    @Test
    fun testSsoProfileWithoutCredentialDaemon() = runTest {
        val provider = daemonProfileProvider("")
        assertEquals(SsoToken("cachedtoken", Instant.fromIso8601("2022-07-07T14:30:00Z")), provider.resolve())
    }
}
