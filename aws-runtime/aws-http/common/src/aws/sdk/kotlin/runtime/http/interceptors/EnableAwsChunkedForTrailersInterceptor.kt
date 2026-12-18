/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.runtime.http.interceptors

import aws.sdk.kotlin.runtime.InternalSdkApi
import aws.smithy.kotlin.runtime.auth.awssigning.AwsSigningAttributes
import aws.smithy.kotlin.runtime.client.ProtocolRequestInterceptorContext
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.request.HttpRequest

/**
 * Turns on `aws-chunked` content encoding for a request which carries trailing checksums (an `x-amz-trailer`
 * header), so that SigV4 signing sends the trailers. Requests without trailers keep their usual encoding.
 *
 * This must run after the interceptor which sets up the trailers.
 */
@InternalSdkApi
public object EnableAwsChunkedForTrailersInterceptor : HttpInterceptor {
    override suspend fun modifyBeforeSigning(context: ProtocolRequestInterceptorContext<Any, HttpRequest>): HttpRequest {
        if (context.protocolRequest.headers.contains("x-amz-trailer")) {
            context.executionContext[AwsSigningAttributes.EnableAwsChunked] = true
        }
        return context.protocolRequest
    }
}
