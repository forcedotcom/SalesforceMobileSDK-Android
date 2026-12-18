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

import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.auth.AppAttestationClient.Companion.isOAuthTokenServerEligibleForAppAttestation
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.ATTESTATION_CREATED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.ATTESTATION_UNAVAILABLE
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.CHALLENGE_UNAVAILABLE
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.CLIENT_UNAVAILABLE
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.DISABLED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.GENERATION_STARTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.UNSUPPORTED_SERVER
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Operation
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestBindOperation
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestReserveLogin
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestRestoreOperation
import java.net.URI

/**
 * Captures App Attestation transactions and generates Attestation.
 *
 * This object is not intended for public use outside of Salesforce Mobile SDK.
 */
internal object AppAttestationContext {

    /** The current thread's App Attestation transaction. */
    private val currentTransaction = ThreadLocal<AppAttestationTransaction?>()

    /**
     * Captures appAttestationEnabled and an optional test reservation for one
     * authentication transaction.
     *
     * This method is not intended for public use outside of Salesforce Mobile
     * SDK.
     */
    fun captureAppAttestationTransaction(
        manager: SalesforceSDKManager,
    ): AppAttestationTransaction {
        val enabled = manager.appAttestationEnabled
        return AppAttestationTransaction(enabled, appAttestationTestReserveLogin(enabled))
    }

    /**
     * Runs [block] with [transaction] bound to the current thread. Restores the
     * previous App Attestation transaction on return or exception.
     *
     * This method is not intended for public use outside of Salesforce Mobile
     * SDK.
     */
    fun <T> withAppAttestationTransaction(
        transaction: AppAttestationTransaction?, block: () -> T,
    ): T {
        val previous = currentTransaction.get()
        currentTransaction.set(transaction)
        return try { block() } finally { currentTransaction.set(previous) }
    }

    /**
     * Returns and consumes this thread's App Attestation transaction for an
     * authorization-code grant. Returns null for other grants or when no
     * transaction is bound.
     *
     * This method is not intended for public use outside of Salesforce Mobile
     * SDK.
     */
    @JvmStatic
    fun takeAppAttestationTransactionForCodeExchange(
        grant: String?,
    ): AppAttestationTransaction? {
        if (grant != "authorization_code" && grant != "hybrid_auth_code") return null
        return currentTransaction.get().also { currentTransaction.remove() }
    }

    /**
     * Generates App Attestation using [enabled], [server] and [clientId]. A
     * JWT-bearer [grant] without a client ID uses [server]'s configured client.
     * Returns null when App Attestation is disabled, the server or client ID is
     * ineligible, or Salesforce App Attestation ECA Plug-In challenge
     * acquisition or App Attestation generation returns null. Propagates
     * generation exceptions and restores the previous observation context on
     * return or exception.
     *
     * [testOperation] supplies optional test callbacks for observing or
     * modifying App Attestation stages. Null uses ordinary App Attestation
     * behavior.
     *
     * This method is not intended for public use outside of Salesforce Mobile
     * SDK.
     */
    @JvmStatic
    fun collectAppAttestationForTokenRequest(
        manager: SalesforceSDKManager,
        enabled: Boolean,
        server: URI,
        clientId: String?,
        testOperation: Operation?,
        grant: String? = null,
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

/**
 * App Attestation enablement and optional test reservation captured for one
 * authentication transaction.
 *
 * This class is not intended for public use outside of Salesforce Mobile SDK.
 */
internal class AppAttestationTransaction(

    /**
     * The transaction's captured appAttestationEnabled value.
     *
     * This property is not intended for public use outside of Salesforce Mobile
     * SDK.
     */
    val enabled: Boolean,

    /**
     * An opaque app-owned App Attestation test reservation, or null without
     * installed controls.
     *
     * This is for test purposes only and not intended for production use.
     */
    val testReservation: Any?,
)
