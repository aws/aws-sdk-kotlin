/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.tests.codegen.clockskew

import aws.sdk.kotlin.runtime.config.AwsSdkSetting
import aws.sdk.kotlin.test.clockskew.ClockSkewTestClient
import aws.sdk.kotlin.test.clockskew.withConfig
import aws.smithy.kotlin.runtime.awsprotocol.ClockSkewInterceptor
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.httptest.TestEngine
import aws.smithy.kotlin.runtime.testing.withEnvVars
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ClockSkewConfigTest {
    @Test
    fun generatedConfigDefaultsAndCopiesValue() {
        val defaultConfig = ClockSkewTestClient.Config {}
        assertFalse(defaultConfig.disableClockSkewCorrection)

        val disabledConfig = ClockSkewTestClient.Config {
            disableClockSkewCorrection = true
        }
        assertTrue(disabledConfig.disableClockSkewCorrection)
        assertTrue(disabledConfig.toBuilder().build().disableClockSkewCorrection)
    }

    @Test
    fun correctionEnabledByDefaultAddsInterceptor() {
        ClockSkewTestClient {
            httpClient = TestEngine()
        }.use { client ->
            assertFalse(client.config.disableClockSkewCorrection)
            assertTrue(client.config.interceptors.any { it is ClockSkewInterceptor })
        }
    }

    @Test
    fun explicitFalseAddsInterceptor() {
        ClockSkewTestClient {
            httpClient = TestEngine()
            disableClockSkewCorrection = false
        }.use { client ->
            assertFalse(client.config.disableClockSkewCorrection)
            assertTrue(client.config.interceptors.any { it is ClockSkewInterceptor })
        }
    }

    @Test
    fun explicitTrueOmitsSdkInterceptorWithoutRemovingCustomInterceptors() {
        val customInterceptor = object : HttpInterceptor {}

        ClockSkewTestClient {
            httpClient = TestEngine()
            disableClockSkewCorrection = true
            interceptors.add(customInterceptor)
        }.use { client ->
            assertTrue(client.config.disableClockSkewCorrection)
            assertFalse(client.config.interceptors.any { it is ClockSkewInterceptor })
            assertSame(customInterceptor, client.config.interceptors.single())
        }
    }

    @Test
    fun fromEnvironmentConfiguresClockSkewCorrection() = runTest {
        withEnvVars(mapOf(AwsSdkSetting.AwsDisableClockSkewCorrection.envVar to "true")) {
            ClockSkewTestClient.fromEnvironment {
                httpClient = TestEngine()
                region = "us-east-1"
            }.use { client ->
                assertTrue(client.config.disableClockSkewCorrection)
                assertFalse(client.config.interceptors.any { it is ClockSkewInterceptor })
            }

            ClockSkewTestClient.fromEnvironment {
                httpClient = TestEngine()
                region = "us-east-1"
                disableClockSkewCorrection = false
            }.use { client ->
                assertFalse(client.config.disableClockSkewCorrection)
                assertEquals(1, client.config.interceptors.filterIsInstance<ClockSkewInterceptor>().size)
            }
        }
    }

    @Test
    fun applicationClockSkewInterceptorPreventsSdkInterceptor() {
        val applicationInterceptor = ClockSkewInterceptor()

        ClockSkewTestClient {
            httpClient = TestEngine()
            interceptors.add(applicationInterceptor)
        }.use { client ->
            val clockSkewInterceptors = client.config.interceptors.filterIsInstance<ClockSkewInterceptor>()

            assertEquals(1, clockSkewInterceptors.size)
            assertSame(applicationInterceptor, clockSkewInterceptors.single())
        }
    }

    @Test
    fun withConfigUsesANewSdkInterceptorAndPreservesCustomInterceptors() {
        val customInterceptor = object : HttpInterceptor {}

        ClockSkewTestClient {
            httpClient = TestEngine()
            interceptors.add(customInterceptor)
        }.use { source ->
            source.withConfig {}.use { derived ->
                val sourceInterceptor = source.config.interceptors.filterIsInstance<ClockSkewInterceptor>().single()
                val derivedInterceptor = derived.config.interceptors.filterIsInstance<ClockSkewInterceptor>().single()

                assertNotSame(sourceInterceptor, derivedInterceptor)
                assertTrue(derived.config.interceptors.any { it === customInterceptor })
            }
        }
    }

    @Test
    fun withConfigCanDisableCorrectionWithoutRemovingCustomInterceptors() {
        val customInterceptor = object : HttpInterceptor {}

        ClockSkewTestClient {
            httpClient = TestEngine()
            interceptors.add(customInterceptor)
        }.use { source ->
            source.withConfig { disableClockSkewCorrection = true }.use { derived ->
                assertTrue(derived.config.disableClockSkewCorrection)
                assertFalse(derived.config.interceptors.any { it is ClockSkewInterceptor })
                assertTrue(derived.config.interceptors.any { it === customInterceptor })
            }
        }
    }

    @Test
    fun withConfigCanEnableCorrectionOnADisabledClient() {
        val customInterceptor = object : HttpInterceptor {}

        ClockSkewTestClient {
            httpClient = TestEngine()
            disableClockSkewCorrection = true
            interceptors.add(customInterceptor)
        }.use { source ->
            source.withConfig { disableClockSkewCorrection = false }.use { derived ->
                assertFalse(derived.config.disableClockSkewCorrection)
                assertTrue(derived.config.interceptors.any { it is ClockSkewInterceptor })
                assertTrue(derived.config.interceptors.any { it === customInterceptor })
            }
        }
    }

    @Test
    fun withConfigSupportsADirectlyBuiltClientWithoutInterceptors() {
        ClockSkewTestClient.builder().apply {
            config.httpClient = TestEngine()
        }.build().use { source ->
            assertTrue(source.config.interceptors.isEmpty())

            source.withConfig {}.use { derived ->
                assertEquals(1, derived.config.interceptors.filterIsInstance<ClockSkewInterceptor>().size)
            }
        }
    }

    @Test
    fun withConfigPreservesACustomInterceptorOnADirectlyBuiltClient() {
        val customInterceptor = object : HttpInterceptor {}

        ClockSkewTestClient.builder().apply {
            config.httpClient = TestEngine()
            config.interceptors.add(customInterceptor)
        }.build().use { source ->
            source.withConfig {}.use { derived ->
                assertTrue(derived.config.interceptors.any { it === customInterceptor })
                assertEquals(1, derived.config.interceptors.filterIsInstance<ClockSkewInterceptor>().size)
            }
        }
    }

    @Test
    fun withConfigPreservesAnApplicationClockSkewInterceptorWithoutAddingADuplicate() {
        val applicationInterceptor = ClockSkewInterceptor()

        ClockSkewTestClient.builder().apply {
            config.httpClient = TestEngine()
            config.interceptors.add(applicationInterceptor)
        }.build().use { source ->
            source.withConfig {}.use { derived ->
                val clockSkewInterceptors = derived.config.interceptors.filterIsInstance<ClockSkewInterceptor>()

                assertEquals(1, clockSkewInterceptors.size)
                assertSame(applicationInterceptor, clockSkewInterceptors.single())
            }
        }
    }
}
