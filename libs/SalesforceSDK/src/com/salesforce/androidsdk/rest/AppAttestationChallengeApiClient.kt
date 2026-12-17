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
package com.salesforce.androidsdk.rest

import android.net.Uri
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.CHALLENGE_REQUESTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestCurrentOperation
import com.salesforce.androidsdk.rest.RestRequest.RestMethod.GET

/**
 * Provides REST client methods for the Salesforce App Attestation ECA Plug-In
 * challenge API endpoint.
 *
 * See https://docs.google.com/document/d/1MGw0-dO4Q-CJLNuqYBSYKAbEUy484lpLLX20ZIvwU6Y/edit?tab=t.0
 * TODO: Replace with final documentation when available. ECJ20260311
 *
 * @param apiHostName The Salesforce App Attestation ECA Plug-In challenge API
 * host
 * @param restClient The REST client to use
 */
@Suppress("unused")
internal class AppAttestationChallengeApiClient(
    private val apiHostName: String,
    private val restClient: RestClient
) {

    /**
     * Submit a request to the Salesforce App Attestation External Client App
     * (ECA) Plug-In challenge API `/mobile/attest/challenge` endpoint.
     * @param attestationId The request's attestation id, which is intended to
     * be the mobile device id
     * @param remoteConsumerKey The Salesforce Mobile ECA's Remote Consumer Key
     * @return The Salesforce App Attestation ECA Plug-In challenge to hash
     * for a Google Play Integrity Token request
     */
    @Suppress("unused")
    @Throws(AppAttestationChallengeApiException::class)
    fun fetchChallenge(
        attestationId: String,
        remoteConsumerKey: String
    ): String {

        // Submit the request.
        val restRequest = RestRequest(
            GET,
            "https://$apiHostName/mobile/attest/challenge?attestationId=${Uri.encode(attestationId)}&consumerKey=${Uri.encode(remoteConsumerKey)}"
        )

        /*
         * Test support: observe the Salesforce App Attestation ECA Plug-In
         * challenge HTTP request.
         */
        appAttestationTestCurrentOperation()?.onEvent(CHALLENGE_REQUESTED)
        val restResponse = restClient.sendSync(restRequest)
        val responseBodyString = restResponse.asString()
        return if (restResponse.isSuccess && responseBodyString != null) {
            responseBodyString
        } else {
            throw AppAttestationChallengeApiException(
                source = responseBodyString
            )
        }
    }
}
