/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.e2etest

import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.http.interceptors.FlexibleChecksumsResponseInterceptor
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse

/**
 * Records the `x-amz-checksum-mode` header of the last request sent and the response checksum header the SDK
 * validated, if any
 */
internal class ChecksumModeRecorder : HttpInterceptor {
    var checksumModeSent: String? = null
        private set

    var validatedChecksumHeader: String? = null
        private set

    override fun readBeforeTransmit(context: ProtocolRequestInterceptorContext<Any, HttpRequest>) {
        checksumModeSent = context.protocolRequest.headers["x-amz-checksum-mode"]
    }

    override fun readAfterExecution(context: ResponseInterceptorContext<Any, Any, HttpRequest?, HttpResponse?>) {
        validatedChecksumHeader = context.executionContext.getOrNull(FlexibleChecksumsResponseInterceptor.ChecksumHeaderValidated)
    }
}
