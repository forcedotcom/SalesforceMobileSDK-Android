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

import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Controller
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Operation
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Replaces the App Attestation test controller and returns its previous
 * value.
 *
 * This is for test purposes only and not intended for production use.
 */
internal fun replaceAppAttestationTestController(controller: Controller?): Controller? {
    val controllerField = AppAttestationTestHooks::class.java.getDeclaredField("installedController")
        .apply { isAccessible = true }
    return (controllerField.get(null) as Controller?).also { controllerField.set(null, controller) }
}

/**
 * Records SDK callback-contract invocations with configurable stage responses.
 *
 * This is for test purposes only and not intended for production use.
 */
internal class RecordingAppAttestationController : Controller {

    /**
     * Operation callbacks created by the SDK boundary.
     *
     * This is for test purposes only and not intended for production use.
     */
    val operations = CopyOnWriteArrayList<RecordingAppAttestationOperation>()

    /**
     * Distinct opaque reservations returned in browser capture order.
     *
     * This is for test purposes only and not intended for production use.
     */
    val reservations = CopyOnWriteArrayList<Any>()

    /**
     * Configures each new callback instance before SDK generation begins.
     *
     * This is for test purposes only and not intended for production use.
     */
    var configure: (RecordingAppAttestationOperation) -> Unit = {}

    /**
     * Creates and records a distinct browser reservation.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun reserveLogin(enabled: Boolean): Any = Any().also { reservations.add(it) }

    /**
     * Records the SDK-provided grant, account context and captured flag.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun beginOperation(
        grant: String?, credentialsIdentifier: String?, account: UserAccount?,
        enabled: Boolean, reservation: Any?,
    ): Operation = RecordingAppAttestationOperation(
        grant, credentialsIdentifier, account, enabled, reservation,
    ).also { configure(it); operations.add(it) }
}

/**
 * Configurable App Attestation callbacks with actual invocation observations.
 *
 * @property grant The grant supplied by the SDK.
 * @property credentialsIdentifier The credential identity supplied by the SDK.
 * @property account The request account supplied by the SDK.
 * @property enabled The captured appAttestationEnabled value.
 * @property reservation The SDK-forwarded opaque browser reservation.
 *
 * This is for test purposes only and not intended for production use.
 */
internal class RecordingAppAttestationOperation(
    val grant: String?, val credentialsIdentifier: String?, val account: UserAccount?,
    val enabled: Boolean, val reservation: Any?,
) : Operation {

    /**
     * SDK generation and provider event observations.
     *
     * This is for test purposes only and not intended for production use.
     */
    val events = CopyOnWriteArrayList<Event>()

    /**
     * Observer notified after each SDK App Attestation event is recorded.
     *
     * This is for test purposes only and not intended for production use.
     */
    var eventReceived: (Event) -> Unit = {}

    /**
     * OAuth requests presented to the optional synthetic-response callback.
     *
     * This is for test purposes only and not intended for production use.
     */
    val requests = CopyOnWriteArrayList<Request>()

    /**
     * Controls whether Salesforce App Attestation ECA Plug-In challenge
     * acquisition proceeds.
     *
     * This is for test purposes only and not intended for production use.
     */
    var allowChallenge = true

    /**
     * Controlled Salesforce App Attestation ECA Plug-In challenge input
     * transformation.
     *
     * This is for test purposes only and not intended for production use.
     */
    var transformChallenge: (String) -> String? = { it }

    /**
     * Controlled Attestation parameter transformation.
     *
     * This is for test purposes only and not intended for production use.
     */
    var transformAttestation: (String?) -> String? = { it }

    /**
     * Controlled response factory; null delegates to real SDK transport.
     *
     * This is for test purposes only and not intended for production use.
     */
    var response: (Request) -> Response? = { null }

    /**
     * Parsed token outcome supplied to the callback.
     *
     * This is for test purposes only and not intended for production use.
     */
    var result: String? = null
        private set

    /**
     * Number of actual finalization callback invocations.
     *
     * This is for test purposes only and not intended for production use.
     */
    var finishes = 0
        private set

    /**
     * Supplies the configured Salesforce App Attestation ECA Plug-In challenge
     * acquisition decision.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun beforeChallenge(): Boolean = allowChallenge

    /**
     * Applies the controlled Salesforce App Attestation ECA Plug-In challenge
     * transformation.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun challengeInput(challenge: String): String? = transformChallenge(challenge)

    /**
     * Applies the controlled Attestation transformation.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun attestationParameter(attestation: String?): String? = transformAttestation(attestation)

    /**
     * Records the OAuth request and supplies the configured response.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun tokenResponse(request: Request): Response? {
        requests.add(request)
        return response(request)
    }

    /**
     * Records an SDK App Attestation event.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun onEvent(event: Event) {
        events.add(event)
        eventReceived(event)
    }

    /**
     * Records the parsed SDK token result.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun onTokenResult(result: String) { this.result = result }

    /**
     * Counts one actual SDK finalization callback invocation.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun onFinished() { finishes++ }
}
