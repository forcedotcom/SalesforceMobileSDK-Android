/*
 * Copyright (c) 2026-present, salesforce.com, inc.
 * All rights reserved.
 * Redistribution and use of this software in source and binary forms, with or
 * without modification, are permitted provided that the following conditions
 * are met:
 * - Redistributions of source code must retain the above copyright notice, this
 * list of conditions and the following disclaimer.
 * - Redistributions in binary form must reproduce the above copyright notice,
 * this list of conditions and the following disclaimer in the documentation
 * and/or other materials provided with the distribution.
 * - Neither the name of salesforce.com, inc. nor the names of its contributors
 * may be used to endorse or promote products derived from this software without
 * specific prior written permission of salesforce.com, inc.
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 */
package com.salesforce.samples.authflowtester

import com.salesforce.androidsdk.auth.HttpAccess
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.appAttestationTestTokenResponse
import okhttp3.Interceptor

/**
 * HTTP access with app-owned synthetic OAuth token responses and otherwise
 * unchanged HTTP-client configuration.
 *
 * @property delegate The SDK HTTP access supplying ordinary transport.
 *
 * This is for test purposes only and not intended for production use.
 */
internal class AppAttestationTestHttpAccess(private val delegate: HttpAccess) : HttpAccess(null, null) {

    /**
     * The ordinary HTTP client with an App Attestation response interceptor.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val client by lazy {
        delegate.okHttpClient.newBuilder().apply {
            interceptors().add(0, Interceptor { chain ->
                val request = chain.request()
                val response = if (request.url.encodedPath.endsWith("/services/oauth2/token")) {
                    appAttestationTestTokenResponse(request)
                } else null
                response ?: chain.proceed(request)
            })
        }.build()
    }

    /**
     * Returns the original HTTP accessor's network availability.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun hasNetwork() = delegate.hasNetwork()

    /**
     * Returns the original HTTP accessor's user-agent metadata.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun getUserAgent(): String? = delegate.userAgent

    /**
     * Returns a client builder supplied by the original HTTP accessor.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun createNewClientBuilder() = delegate.createNewClientBuilder()

    /**
     * Returns the HTTP client with app-owned OAuth token response substitution.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun getOkHttpClient() = client
}
