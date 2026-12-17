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

import androidx.annotation.Keep
import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.app.SalesforceSDKManager
import okhttp3.Request
import okhttp3.Response

/**
 * Optional App Attestation stage callbacks and their installation boundary.
 *
 * This is for test purposes only and not intended for production use.
 */
@Keep
internal object AppAttestationTestHooks {

    /**
     * Installed App Attestation test controller, or null.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var installedController: Controller? = null

    /**
     * The current thread's App Attestation test operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val currentOperation = ThreadLocal<Operation?>()

    /**
     * Installs [controller] for App Attestation test operations.
     *
     * This is for test purposes only and not intended for production use.
     */
    @JvmStatic
    fun appAttestationTestInstall(controller: Controller) {
        installedController = controller
    }

    /**
     * Reserves app-owned browser test state for [enabled], or returns null
     * when no App Attestation test controller is installed.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun appAttestationTestReserveLogin(enabled: Boolean) = installedController?.reserveLogin(enabled)

    /**
     * Returns an app-owned App Attestation test operation, or null when no
     * App Attestation test controller is installed. Passes account context
     * without retaining it.
     *
     * This is for test purposes only and not intended for production use.
     */
    @JvmStatic
    fun appAttestationTestBeginOperation(
        grant: String?,
        credentialsIdentifier: String?,
        account: UserAccount?,
        enabled: Boolean,
        reservation: Any?,
    ) = installedController?.beginOperation(grant, credentialsIdentifier, account, enabled, reservation)

    /**
     * Binds the App Attestation test [operation] to the current thread and
     * returns the previously bound operation. Does nothing and returns null
     * when [operation] is null.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun appAttestationTestBindOperation(operation: Operation?): Operation? {
        if (operation == null) return null
        return currentOperation.get().also { currentOperation.set(operation) }
    }

    /**
     * Restores [previousOperation] after a non-null App Attestation test
     * [operation] binding. Removes the thread-local entry when no previous
     * operation existed.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun appAttestationTestRestoreOperation(operation: Operation?, previousOperation: Operation?) {
        if (operation == null) return
        if (previousOperation == null) currentOperation.remove() else currentOperation.set(previousOperation)
    }

    /**
     * Returns the current thread's App Attestation test operation, or null
     * when unbound.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun appAttestationTestCurrentOperation() = currentOperation.get()

    /**
     * Returns the recorded Google Play Integrity Token Provider preparation-
     * request flag. Does not establish App Attestation client construction or
     * Google Play Integrity Token Provider readiness.
     *
     * This is for test purposes only and not intended for production use.
     */
    @JvmStatic
    @Suppress("unused") // Invoked by the App Attestation reflection adapter.
    fun appAttestationTestWarmupRequested(manager: SalesforceSDKManager) = manager.isAppAttestationWarmupRequested

    /**
     * App Attestation generation and Google Play Integrity request stages.
     * Request events indicate attempts; callback events do not imply success.
     * Retained event names form the reflection callback contract.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Keep
    enum class Event {

        /**
         * App Attestation generation is disabled for the OAuth operation.
         *
         * This is for test purposes only and not intended for production use.
         */
        DISABLED,

        /**
         * The OAuth token server does not support App Attestation.
         *
         * This is for test purposes only and not intended for production use.
         */
        UNSUPPORTED_SERVER,

        /**
         * The App Attestation client is unavailable.
         *
         * This is for test purposes only and not intended for production use.
         */
        CLIENT_UNAVAILABLE,

        /**
         * App Attestation generation is starting.
         *
         * This is for test purposes only and not intended for production use.
         */
        GENERATION_STARTED,

        /**
         * Salesforce App Attestation ECA Plug-In challenge acquisition returned
         * no value.
         *
         * This is for test purposes only and not intended for production use.
         */
        CHALLENGE_UNAVAILABLE,

        /**
         * App Attestation generation returned no Attestation.
         *
         * This is for test purposes only and not intended for production use.
         */
        ATTESTATION_UNAVAILABLE,

        /**
         * App Attestation generation returned an Attestation.
         *
         * This is for test purposes only and not intended for production use.
         */
        ATTESTATION_CREATED,

        /**
         * A Salesforce App Attestation ECA Plug-In challenge HTTP request is
         * starting.
         *
         * This is for test purposes only and not intended for production use.
         */
        CHALLENGE_REQUESTED,

        /**
         * Google Play Integrity Token Provider preparation is starting.
         *
         * This is for test purposes only and not intended for production use.
         */
        PROVIDER_PREPARATION_REQUESTED,

        /**
         * A Google Play Integrity Token request is starting.
         *
         * This is for test purposes only and not intended for production use.
         */
        INTEGRITY_TOKEN_REQUESTED,

        /**
         * An Integrity Token Provider preparation or Token callback arrived.
         *
         * This is for test purposes only and not intended for production use.
         */
        INTEGRITY_TASK_CALLBACK_RECEIVED,
    }

    /**
     * Supplies app-owned browser reservations and OAuth operation callbacks.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Keep
    interface Controller {

        /**
         * Reserves browser test state for [enabled], or returns null.
         *
         * This is for test purposes only and not intended for production use.
         */
        fun reserveLogin(enabled: Boolean): Any?

        /**
         * Supplies callbacks for the grant, account and captured
         * appAttestationEnabled value. [reservation] is the app-owned browser
         * App Attestation test reservation, if any.
         *
         * This is for test purposes only and not intended for production use.
         */
        fun beginOperation(
            grant: String?, credentialsIdentifier: String?, account: UserAccount?,
            enabled: Boolean, reservation: Any?,
        ): Operation
    }

    /**
     * Observes or modifies App Attestation stages within one OAuth operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Keep
    interface Operation {

        /**
         * Returns whether Salesforce App Attestation ECA Plug-In challenge
         * acquisition should proceed.
         *
         * This is for test purposes only and not intended for production use.
         */
        fun beforeChallenge(): Boolean

        /**
         * Returns the Salesforce App Attestation ECA Plug-In challenge input
         * for Google Play Integrity Token generation, or null to simulate
         * unavailable local App Attestation generation.
         *
         * This is for test purposes only and not intended for production use.
         */
        fun challengeInput(challenge: String): String?

        /**
         * Returns the generated parameter, or null to omit App Attestation.
         *
         * This is for test purposes only and not intended for production use.
         */
        fun attestationParameter(attestation: String?): String?

        /**
         * Returns a synthetic response, or null to send the real OAuth request.
         *
         * This is for test purposes only and not intended for production use.
         */
        fun tokenResponse(request: Request): Response?

        /**
         * Receives a retained App Attestation stage from [Event].
         *
         * This is for test purposes only and not intended for production use.
         */
        fun onEvent(event: Event)

        /**
         * Receives the parsed OAuth success or error-code outcome.
         *
         * This is for test purposes only and not intended for production use.
         */
        fun onTokenResult(result: String)

        /**
         * Marks the end of OAuth token request handling.
         *
         * This is for test purposes only and not intended for production use.
         */
        fun onFinished()
    }
}
