/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.runtime.config.clockskew

import aws.sdk.kotlin.runtime.config.AwsSdkSetting
import aws.sdk.kotlin.runtime.config.profile.AwsConfigurationSource
import aws.sdk.kotlin.runtime.config.profile.FileType
import aws.sdk.kotlin.runtime.config.profile.parse
import aws.sdk.kotlin.runtime.config.profile.toSharedConfig
import aws.smithy.kotlin.runtime.telemetry.logging.Logger
import aws.smithy.kotlin.runtime.util.TestPlatformProvider
import aws.smithy.kotlin.runtime.util.asyncLazy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClockSkewConfigResolverTest {
    @Test
    fun testDefaultsToEnabledCorrection() = runTest {
        assertFalse(resolve())
    }

    @Test
    fun testProfileValue() = runTest {
        assertTrue(
            resolve(
                profileContent = """
                    [default]
                    disable_clock_skew_correction = true
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun testEnvironmentOverridesProfile() = runTest {
        assertFalse(
            resolve(
                env = mapOf(AwsSdkSetting.AwsDisableClockSkewCorrection.envVar to "false"),
                profileContent = """
                    [default]
                    disable_clock_skew_correction = true
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun testSystemPropertyOverridesEnvironmentAndProfile() = runTest {
        assertTrue(
            resolve(
                env = mapOf(AwsSdkSetting.AwsDisableClockSkewCorrection.envVar to "false"),
                sysProps = mapOf(AwsSdkSetting.AwsDisableClockSkewCorrection.sysProp to "true"),
                profileContent = """
                    [default]
                    disable_clock_skew_correction = false
                """.trimIndent(),
            ),
        )
    }

    private suspend fun resolve(
        env: Map<String, String> = emptyMap(),
        sysProps: Map<String, String> = emptyMap(),
        profileContent: String = "",
    ): Boolean {
        val platform = TestPlatformProvider.of(env = env, props = sysProps)
        val source = AwsConfigurationSource("default", "", "")
        val profile = asyncLazy {
            parse(Logger.None, FileType.CONFIGURATION, profileContent).toSharedConfig(source).activeProfile
        }

        return resolveDisableClockSkewCorrection(platform, profile)
    }
}
