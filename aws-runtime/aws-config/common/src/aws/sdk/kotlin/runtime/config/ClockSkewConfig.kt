/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.runtime.config

/**
 * Client configuration for automatic clock skew correction.
 */
public interface ClockSkewConfig {
    /**
     * Whether automatic clock skew correction is disabled.
     *
     * Clock skew correction is enabled by default.
     */
    public val disableClockSkewCorrection: Boolean

    public interface Builder {
        /**
         * Whether automatic clock skew correction is disabled.
         *
         * When a client is created with `fromEnvironment()` and this property is not explicitly set, the value is
         * loaded from:
         *
         * - JVM system property: `aws.disableClockSkewCorrection`
         * - Environment variable: `AWS_DISABLE_CLOCK_SKEW_CORRECTION`
         * - Shared configuration profile attribute: `disable_clock_skew_correction`
         *
         * Direct client construction does not load these external settings. Clock skew correction is enabled by
         * default.
         */
        public var disableClockSkewCorrection: Boolean?
    }
}
