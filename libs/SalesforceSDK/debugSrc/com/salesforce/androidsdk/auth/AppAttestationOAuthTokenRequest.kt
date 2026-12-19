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
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.ATTESTATION_CREATED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.ATTESTATION_UNAVAILABLE
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.CHALLENGE_UNAVAILABLE
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.CLIENT_UNAVAILABLE
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.DISABLED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.GENERATION_STARTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.UNSUPPORTED_SERVER
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Operation
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestBeginOperation
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestBindOperation
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestReserveLogin
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestRestoreOperation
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
        val enabled = manager.appAttestationEnabled
        val transaction = AppAttestationTransaction(enabled)
        val reservation = appAttestationTestReserveLogin(enabled)
        AppAttestationDebugState.reserve(transaction, reservation)
        return transaction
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
        val reservation = transaction?.let { AppAttestationDebugState.reservation(it, consume = true) }
        val operation = appAttestationTestBeginOperation(
            grant, credentialsIdentifier, account, enabled, reservation,
        )
        try {
            val attestation = generate(manager, enabled, server, clientId, operation, grant)
            val response = sendTokenEndpointRequest(http, server, body, manager,
                credentialsIdentifier, tokenType, account, isRefreshRequest, attestation)
            if (response.isSuccessful) {
                val token = TokenEndpointResponse(response)
                token.credentialsIdentifier = credentialsIdentifier
                operation?.onTokenResult("success")
                return token
            }
            val error = TokenErrorResponse(response)
            operation?.onTokenResult(error.errorCode.name)
            throw OAuthFailedException(error, response.code)
        } finally {
            operation?.onFinished()
        }
    }

    /**
     * Generates App Attestation with debug-only stage controls and
     * observations.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun generate(
        manager: SalesforceSDKManager,
        enabled: Boolean,
        server: URI,
        clientId: String?,
        testOperation: Operation?,
        grant: String?,
    ): String? {
        if (!enabled) {
            testOperation?.onEvent(DISABLED)
            return null
        }
        if (!isOAuthTokenServerEligibleForAppAttestation(server)) {
            testOperation?.onEvent(UNSUPPORTED_SERVER)
            return null
        }

        /*
         * Test support: bind Salesforce App Attestation ECA Plug-In challenge
         * and Google Play Integrity Token observations.
         */
        val previousTestOperation = appAttestationTestBindOperation(testOperation)
        try {
            val client = manager.appAttestationClient ?: run {
                testOperation?.onEvent(CLIENT_UNAVAILABLE)
                return null
            }

            /*
             * Test support: optionally skip Salesforce App Attestation ECA
             * Plug-In challenge acquisition.
             */
            if (testOperation?.beforeChallenge() == false) return null
            testOperation?.onEvent(GENERATION_STARTED)
            val challenge = if (clientId == null && grant == "urn:ietf:params:oauth:grant-type:jwt-bearer") {
                client.fetchChallengeForJwtBearerBlocking(server)
            } else client.fetchChallengeForTokenBlocking(server, clientId)
            if (challenge == null) {
                testOperation?.onEvent(CHALLENGE_UNAVAILABLE)
                return null
            }

            /*
             * Test support: optionally replace the Salesforce App Attestation
             * ECA Plug-In challenge input.
             */
            val input = if (testOperation == null) challenge
            else testOperation.challengeInput(challenge) ?: return null
            val attestation = client.createAppAttestationBlocking(input)
            testOperation?.onEvent(if (attestation == null) ATTESTATION_UNAVAILABLE else ATTESTATION_CREATED)
            // Test support: optionally omit the App Attestation parameter.
            return if (testOperation == null) attestation else testOperation.attestationParameter(attestation)
        } finally {
            appAttestationTestRestoreOperation(testOperation, previousTestOperation)
        }
    }
}
