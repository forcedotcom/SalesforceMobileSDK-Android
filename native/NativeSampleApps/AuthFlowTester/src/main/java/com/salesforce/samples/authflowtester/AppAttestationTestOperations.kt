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

import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.isCurrent
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol.HTTP_1_1
import okhttp3.Request
import okhttp3.Response
import okhttp3.Response.Builder
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONObject.NULL
import java.lang.System.identityHashCode
import java.lang.reflect.Proxy.newProxyInstance
import java.security.MessageDigest.getInstance
import java.util.Base64.getUrlEncoder
import java.util.UUID.randomUUID

/**
 * App-owned App Attestation fault reservations and redacted OAuth observations.
 *
 * This is for test purposes only and not intended for production use.
 */
internal object AppAttestationTestOperations {

    /**
     * Identifies which OAuth token operation may consume an App Attestation
     * test fault.
     *
     * This is for test purposes only and not intended for production use.
     */
    private data class Selection(

        /**
         * The OAuth grant phase matched to an App Attestation test fault.
         *
         * This is for test purposes only and not intended for production use.
         */
        val phase: String,

        /**
         * The credentials identifier, legacy account identity or next-login
         * selector matched to an App Attestation test fault.
         *
         * This is for test purposes only and not intended for production use.
         */
        val owner: String
    )

    /**
     * The current thread's app-owned OAuth token test operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val currentTokenOperation = ThreadLocal<AppAttestationTestOperation?>()

    /**
     * Returns the current token operation's synthetic response, or null for
     * ordinary OAuth transport.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun appAttestationTestTokenResponse(request: Request) = currentTokenOperation.get()?.tokenResponse(request)

    /**
     * Unconsumed App Attestation test faults matched by OAuth grant phase and
     * credentials identifier or legacy account identity.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val armed = mutableMapOf<Selection, String>()

    /**
     * Number of browser App Attestation fault reservations observed since the
     * latest AuthFlowTester controls reset.
     *
     * This is for test purposes only and not intended for production use.
     */
    private var loginReservations = 0L

    /**
     * The most recent browser App Attestation test-fault reservation.
     *
     * This is for test purposes only and not intended for production use.
     */
    private var lastBrowserReservation: AppAttestationTestLogin? = null

    /**
     * Random input for deriving anonymous account aliases within this process.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val ownerAliasSalt = randomUUID().toString()

    /**
     * Bounded history of OAuth token operations observed by App Attestation
     * test controls.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val reports = ArrayDeque<AppAttestationTestOperation>()

    /**
     * The current App Attestation controls reset generation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var generation = 0L

    /**
     * The most recently assigned OAuth token operation identifier since the
     * latest App Attestation controls reset.
     *
     * This is for test purposes only and not intended for production use.
     */
    private var sequence = 0L

    /**
     * Supported App Attestation test-fault selector values.
     *
     * This is for test purposes only and not intended for production use.
     */
    val choices = setOf(
        "normal", "omit_parameter", "skip_challenge_acquisition",
        "different_challenge_hash", "local_provider_failure",
        "app_attest_failed", "app_attest_failed_retry",
    )

    /**
     * Reserves an App Attestation test fault for the matching OAuth grant phase
     * and account; selecting normal removes that reservation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized
    fun arm(phase: String, owner: String, choice: String) {
        require(phase in setOf("code_exchange", "refresh", "native_login"))
        require(owner.isNotBlank() && choice in choices)
        val selection = Selection(phase, owner)
        if (choice == "normal") armed.remove(selection) else armed[selection] = choice
    }

    /**
     * Reserves the next browser App Attestation test fault and records the
     * captured [enabled] setting.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized
    fun reserveLogin(enabled: Boolean): AppAttestationTestLogin {
        loginReservations++
        return AppAttestationTestLogin(
            enabled, generation,
            armed.remove(Selection("code_exchange", "next_login")) ?: "normal", loginReservations,
        ).also { lastBrowserReservation = it }
    }

    /**
     * Returns [credentialsIdentifier] when non-null, otherwise [account]'s
     * credentials identifier or legacy org/user identity. Returns null when
     * neither a credentials identifier nor an account is supplied.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun ownerForCredentials(credentialsIdentifier: String?, account: UserAccount?) =
        credentialsIdentifier ?: account?.credentialsIdentifier
        ?: account?.let { "account:${it.orgId}/${it.userId}" }

    /**
     * Consumes the matching App Attestation test fault and records an OAuth
     * operation with its captured [enabled] setting and browser [reservation].
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized
    fun beginOperation(
        grant: String?, credentialsIdentifier: String?, account: UserAccount?,
        enabled: Boolean, reservation: Any?,
    ): AppAttestationTestOperation {
        val phase = when (grant) {
            "authorization_code", "hybrid_auth_code" -> "code_exchange"
            "refresh_token", "hybrid_refresh" -> "refresh"
            "password" -> "native_login"
            else -> "other"
        }
        val owner = ownerForCredentials(credentialsIdentifier, account)
        val login = if (phase == "code_exchange") reservation as AppAttestationTestLogin? else null
        val choice = login?.consumeChoice()
            ?: owner?.let { armed.remove(Selection(phase, it)) } ?: "normal"
        return AppAttestationTestOperation(
            ++sequence, generation, phase, enabled, choice, ownerAlias(owner),
        ).also {
            reports.addLast(it)
            while (reports.size > 50) reports.removeFirst()
        }
    }

    /**
     * Disarms App Attestation test faults, invalidates outstanding fault
     * reservations and OAuth token operation reports, and clears AuthFlowTester
     * counters.
     *
     * Preserves captured [AppAttestationTestLogin.enabled] values, account
     * credentials and cryptographic keys.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized
    fun reset() {
        currentTokenOperation.remove()
        generation++
        armed.clear()
        reports.clear()
        sequence = 0
        loginReservations = 0
        lastBrowserReservation = null
    }

    /**
     * Serializes redacted AuthFlowTester fault selections and the bounded App
     * Attestation/OAuth token operation history.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized
    fun snapshot(): String = JSONObject()
        .put("variant", "internal_authflowtester_controls")
        .put("armed", JSONArray(armed.map { (selection, choice) ->
            JSONObject().put("phase", selection.phase).put("choice", choice)
                .put("owner", if (selection.owner == "next_login") "next_login" else ownerAlias(selection.owner))
        }))
        .put("loginReservations", loginReservations)
        .put("lastBrowserReservation", lastBrowserReservation?.report() ?: NULL)
        .put("generation", generation)
        .put("operations", JSONArray(reports.map { it.report() }))
        .toString(2)

    /**
     * Derives an anonymous alias from [owner], the process salt and the current
     * App Attestation controls reset generation without retaining [owner].
     * Aliases remain stable until reset. Returns unattributed for null or blank
     * account identities.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized
    fun ownerAlias(owner: String?) = if (owner.isNullOrBlank()) "unattributed" else {
        val input = "$ownerAliasSalt:$generation:$owner".toByteArray()
        val digest = getInstance("SHA-256").digest(input)
        "account_${getUrlEncoder().withoutPadding().encodeToString(digest)}"
    }

    /**
     * Whether [value] matches the current App Attestation controls reset
     * generation.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun isCurrent(value: Long) = generation == value

    /**
     * Creates callbacks implementing the retained SDK [controllerType] and
     * [operationType] contracts through reflection proxies.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun controller(controllerType: Class<*>, operationType: Class<*>): Any =
        proxy(controllerType) { method, arguments ->
            when (method) {
                "reserveLogin" -> reserveLogin(arguments[0] as Boolean)
                "beginOperation" -> {
                    val operation = beginOperation(
                        arguments[0] as String?, arguments[1] as String?,
                        arguments[2] as UserAccount?, arguments[3] as Boolean, arguments[4],
                    )
                    val callbacks = operationProxy(operationType, operation, currentTokenOperation.get())
                    currentTokenOperation.set(operation)
                    callbacks
                }
                else -> error("Unknown App Attestation controller method: $method")
            }
        }

    /**
     * Creates SDK operation callbacks backed by [operation]'s app-owned state.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun operationProxy(
        type: Class<*>, operation: AppAttestationTestOperation,
        previousOperation: AppAttestationTestOperation?,
    ) =
        proxy(type) { method, arguments ->
            when (method) {
                "beforeChallenge" -> operation.beforeChallenge()
                "challengeInput" -> operation.challengeInput(arguments[0] as String)
                "attestationParameter" -> operation.attestationParameter(arguments[0] as String?)
                "onEvent" -> operation.onEvent((arguments[0] as Enum<*>).name)
                "onTokenResult" -> operation.tokenResult(arguments[0] as String)
                "onFinished" -> try {
                    operation.finish()
                } finally {
                    if (currentTokenOperation.get() === operation) {
                        if (previousOperation == null) currentTokenOperation.remove()
                        else currentTokenOperation.set(previousOperation)
                    }
                }
                else -> error("Unknown App Attestation operation method: $method")
            }
        }

    /**
     * Creates a [type] proxy with identity equality and delegates its retained
     * callback methods to [dispatch]. Unknown callback methods fail visibly.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun proxy(type: Class<*>, dispatch: (String, Array<out Any?>) -> Any?) =
        newProxyInstance(type.classLoader, arrayOf(type)) { instance, method, arguments ->
            when (method.name) {
                "equals" -> instance === arguments?.firstOrNull()
                "hashCode" -> identityHashCode(instance)
                "toString" -> "AuthFlowTester App Attestation ${type.simpleName}"
                else -> dispatch(method.name, arguments.orEmpty())
            }
        }
}

/**
 * App-owned App Attestation test settings reserved for one browser OAuth
 * authorization attempt.
 *
 * @property enabled The browser attempt's captured appAttestationEnabled value.
 *
 * This is for test purposes only and not intended for production use.
 */
internal class AppAttestationTestLogin(
    val enabled: Boolean,

    /**
     * App Attestation controls reset generation in which the browser App
     * Attestation test fault was reserved.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val generation: Long,

    /**
     * The App Attestation test fault reserved for this browser OAuth
     * authorization attempt.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val choice: String,

    /**
     * Anonymous browser reservation identifier.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val attempt: Long,
) {

    /**
     * Whether the reserved browser App Attestation test fault has already been
     * consumed.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var consumed = false

    /**
     * Returns the reserved browser App Attestation test fault once. Returns
     * normal if the App Attestation test fault was already consumed or its
     * reservation predates the latest controls reset.
     *
     * Preserves the captured [enabled] value.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun consumeChoice(): String {
        if (consumed) return "normal"
        consumed = true
        return if (isCurrent(generation)) choice else "normal"
    }

    /**
     * Serializes the browser App Attestation reservation identifier, captured
     * settings and consumption state as a JSON object.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun report(): JSONObject = JSONObject().put("attempt", attempt).put("phase", "code_exchange")
        .put("enabled", enabled).put("choice", choice)
        .put("state", if (consumed) "consumed" else "reserved")
}

/**
 * App-owned App Attestation test selection and observations for one OAuth
 * token operation.
 *
 * @property enabled The appAttestationEnabled value captured for this OAuth
 * token operation.
 *
 * This is for test purposes only and not intended for production use.
 */
internal class AppAttestationTestOperation(

    /**
     * Anonymous OAuth token operation identifier.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val id: Long,

    /**
     * App Attestation controls reset generation in which this OAuth token
     * operation began.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val generation: Long,

    /**
     * OAuth phase: code_exchange, refresh, native_login or other.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val phase: String,
    private val enabled: Boolean,

    /**
     * App Attestation test fault reserved for this OAuth token operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val selectedChoice: String,

    /**
     * Anonymous account alias for this OAuth token operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val owner: String,
) {

    /**
     * The reserved App Attestation test fault, or normal after a controls reset
     * invalidates this OAuth token operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    val choice
        get() = if (isCurrent(generation)) selectedChoice else "normal"

    /**
     * The App Attestation generation outcome for this OAuth token operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile var preparation = "not_attempted"
        private set

    /**
     * Whether the OAuth token request URL included the attestation parameter.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var parameterPresent = false

    /**
     * Whether an AuthFlowTester test fault changed App Attestation generation,
     * attestation parameter inclusion or the OAuth response.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var injected = false

    /**
     * Salesforce App Attestation ECA Plug-In challenge HTTP requests observed
     * during this OAuth token operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var challengeRequests = 0

    /**
     * Google Play Integrity Token Provider preparations observed within this
     * OAuth token operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var providerPreparations = 0

    /**
     * Google Play Integrity Token requests observed during this OAuth token
     * operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var providerRequests = 0

    /**
     * Google Play Integrity Token Provider preparation callbacks and Integrity
     * Token request callbacks observed for this OAuth token operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var providerCallbacks = 0

    /**
     * OAuth token HTTP request attempts, including DPoP nonce retries.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var physicalRequests = 0

    /**
     * Synthetic OAuth token responses returned without sending an OAuth token
     * HTTP request.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var simulatedResponses = 0

    /**
     * Number of [finish] calls for this OAuth token operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var completions = 0

    /**
     * Parsed OAuth token outcome, or a failure marker when OAuth token request
     * handling ends before an OAuth token response is parsed.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Volatile private var result = "pending"

    /**
     * Returns false and records simulated skipping of the Salesforce App
     * Attestation ECA Plug-In challenge for the selected skip fault. Otherwise,
     * returns true.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun beforeChallenge(): Boolean {
        if (choice != "skip_challenge_acquisition") return true
        injected = true
        preparation = "challenge_skipped_simulated"
        return false
    }

    /**
     * Applies the selected test fault to the Salesforce App Attestation ECA
     * Plug-In challenge [challenge]. Returns null for simulated local provider
     * unavailability, changes the input for a hash-mismatch fault, or returns
     * [challenge] unchanged for other selections.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun challengeInput(challenge: String): String? {
        if (choice == "local_provider_failure") {
            injected = true
            preparation = "provider_failure_simulated"
            return null
        }
        return if (choice == "different_challenge_hash") {
            injected = true
            "$challenge:authflowtester-different-challenge"
        } else challenge
    }

    /**
     * Applies whole-parameter omission to [attestation] and records inclusion.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun attestationParameter(attestation: String?): String? {
        val attached = if (attestation != null && choice == "omit_parameter") {
            injected = true
            null
        } else attestation
        parameterPresent = attached != null
        return attached
    }

    /**
     * Returns the selected synthetic OAuth error or null for real transport.
     * Records the corresponding synthetic response or physical request count.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun tokenResponse(request: Request): Response? {
        val fault = choice
        if (fault == "app_attest_failed" || fault == "app_attest_failed_retry") {
            injected = true
            simulatedResponses++
            return Builder().request(request).protocol(HTTP_1_1)
                .code(400).message("AuthFlowTester simulated OAuth response")
                .body("""{"error":"$fault","error_description":"AuthFlowTester simulated OAuth App Attestation error"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }
        physicalRequests++
        return null
    }

    /**
     * Records a retained SDK App Attestation Event name or its observed count.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun onEvent(event: String) {
        when (event) {
            "DISABLED" -> preparation = "off"
            "UNSUPPORTED_SERVER" -> preparation = "unsupported"
            "CLIENT_UNAVAILABLE" -> preparation = "unconfigured"
            "GENERATION_STARTED" -> preparation = "preparing"
            "CHALLENGE_UNAVAILABLE" -> preparation = "unavailable"
            "ATTESTATION_UNAVAILABLE" -> preparation = "preparation_failed"
            "ATTESTATION_CREATED" -> preparation = "attestation_prepared"
            "CHALLENGE_REQUESTED" -> challengeRequested()
            "PROVIDER_PREPARATION_REQUESTED" -> providerPreparationRequested()
            "INTEGRITY_TOKEN_REQUESTED" -> integrityTokenRequested()
            "INTEGRITY_TASK_CALLBACK_RECEIVED" -> integrityTaskCallbackReceived()
        }
    }

    /**
     * Records [value] as this OAuth token operation's outcome.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun tokenResult(value: String) { result = value }

    /**
     * Counts each call and finalizes this OAuth token operation's outcomes on
     * the first call. Changes an unfinished App Attestation generation outcome
     * from preparing to preparation_aborted.
     * Replaces a pending OAuth token outcome with failed_before_token_result.
     * Preserves recorded terminal App Attestation and OAuth token outcomes.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun finish() {
        completions++
        if (completions == 1) {
            if (preparation == "preparing") preparation = "preparation_aborted"
            if (result == "pending") result = "failed_before_token_result"
        }
    }

    /**
     * Increments the observed Salesforce App Attestation ECA Plug-In challenge
     * HTTP request count.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun challengeRequested() { challengeRequests++ }

    /**
     * Increments the observed Google Play Integrity Token Provider preparation
     * request count, without implying successful preparation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun providerPreparationRequested() { providerPreparations++ }

    /**
     * Increments the observed Google Play Integrity Token request count.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun integrityTokenRequested() { providerRequests++ }

    /**
     * Increments the combined Google Play Integrity Token Provider preparation
     * and Integrity Token request callback count.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun integrityTaskCallbackReceived() { providerCallbacks++ }

    /**
     * Serializes redacted App Attestation and OAuth token operation settings,
     * counters and outcomes as a JSON object.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun report(): JSONObject {
        val tokenOutcome = result
        return JSONObject()
            .put("operation", id).put("phase", phase).put("owner", owner).put("enabled", enabled)
            .put("choice", choice).put("consumed", selectedChoice != "normal")
            .put("injected", injected)
            .put("preparation", preparation).put("parameterPresent", parameterPresent)
            .put("challengeRequests", challengeRequests)
            .put("providerPreparations", providerPreparations)
            .put("providerRequests", providerRequests).put("providerCallbacks", providerCallbacks)
            .put("physicalTokenRequests", physicalRequests)
            .put("simulatedResponses", simulatedResponses)
            .put("resultOrigin", when {
                tokenOutcome == "pending" || tokenOutcome == "failed_before_token_result" -> "not_received"
                simulatedResponses > 0 -> "injected_oauth_response"
                else -> "sdk_transport"
            })
            .put("tokenBuilderCompletions", completions).put("tokenResult", tokenOutcome)
            .put("observed", true)
    }
}
