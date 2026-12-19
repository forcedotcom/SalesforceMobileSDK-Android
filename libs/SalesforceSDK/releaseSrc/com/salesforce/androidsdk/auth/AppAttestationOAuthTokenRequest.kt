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
package com.salesforce.androidsdk.auth

import androidx.annotation.WorkerThread
import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.auth.AppAttestationClient.Companion.isOAuthTokenServerEligibleForAppAttestation
import com.salesforce.androidsdk.auth.AppAttestationContext.takeAppAttestationTransactionForCodeExchange
import com.salesforce.androidsdk.auth.OAuth2.OAuthFailedException
import com.salesforce.androidsdk.auth.OAuth2.TokenEndpointResponse
import com.salesforce.androidsdk.auth.OAuth2.TokenErrorResponse
import com.salesforce.androidsdk.auth.OAuth2.sendTokenEndpointRequest
import okhttp3.FormBody
import java.io.IOException
import java.net.URI

/** Coordinates captured App Attestation state and OAuth token execution. */
internal object AppAttestationOAuthTokenRequest {

    /** Captures appAttestationEnabled for one authentication transaction. */
    fun captureTransaction(manager: SalesforceSDKManager): AppAttestationTransaction {
        return AppAttestationTransaction(manager.appAttestationEnabled)
    }

    /**
     * Generates App Attestation with captured enablement and the token server's
     * OAuth client context, then executes the prepared OAuth token operation.
     * Propagates generation and transport failures.
     */
    @JvmStatic
    @WorkerThread
    @Throws(OAuthFailedException::class, IOException::class)
    fun execute(
        http: HttpAccess,
        server: URI,
        body: FormBody,
        manager: SalesforceSDKManager,
        credentialsIdentifier: String?,
        tokenType: String?,
        account: UserAccount?,
        isRefreshRequest: Boolean,
    ): TokenEndpointResponse {
        var grant: String? = null
        var clientId: String? = null
        for (index in 0 until body.size) {
            when (body.name(index)) {
                "grant_type" -> grant = body.value(index)
                "client_id" -> clientId = body.value(index)
            }
        }
        val transaction = takeAppAttestationTransactionForCodeExchange(grant)
        val enabled = transaction?.enabled ?: manager.appAttestationEnabled
        val attestation = generate(manager, enabled, server, clientId, grant)
        val response = sendTokenEndpointRequest(http, server, body, manager,
            credentialsIdentifier, tokenType, account, isRefreshRequest, attestation)
        if (response.isSuccessful) {
            return TokenEndpointResponse(response).also {
                it.credentialsIdentifier = credentialsIdentifier
            }
        }
        throw OAuthFailedException(TokenErrorResponse(response), response.code)
    }

    /**
     * Generates App Attestation for an eligible, enabled OAuth token request.
     */
    private fun generate(
        manager: SalesforceSDKManager,
        enabled: Boolean,
        server: URI,
        clientId: String?,
        grant: String?,
    ): String? {
        if (!enabled || !isOAuthTokenServerEligibleForAppAttestation(server)) return null
        val client = manager.appAttestationClient ?: return null
        val challenge = if (clientId == null && grant == "urn:ietf:params:oauth:grant-type:jwt-bearer") {
            client.fetchChallengeForJwtBearerBlocking(server)
        } else client.fetchChallengeForTokenBlocking(server, clientId)
        return challenge?.let(client::createAppAttestationBlocking)
    }
}
