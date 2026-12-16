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

import android.content.Context
import androidx.annotation.Keep
import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.auth.AppAttestationClient.Companion.supportsTokenServer
import com.salesforce.androidsdk.auth.AppAttestationOperations.isCurrent
import com.salesforce.androidsdk.auth.AppAttestationOperations.observing
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol.HTTP_1_1
import okhttp3.Request
import okhttp3.Response
import okhttp3.Response.Builder
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONObject.NULL
import java.net.URI

/**
 * Captures App Attestation decisions for OAuth token operations and exposes
 * retained reflection methods for App Attestation test controls.
 *
 * Reflection-bridge installation requires the AuthFlowTester application
 * context.
 */
@Keep
internal object AppAttestationOperations {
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
     * Unconsumed App Attestation test faults matched by OAuth grant phase and
     * credentials identifier or legacy account identity.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val armed = mutableMapOf<Selection, String>()
    /**
     * Thread-local browser OAuth authorization snapshot containing the captured
     * appAttestationEnabled value and reserved App Attestation test fault.
     */
    private val loginContext = ThreadLocal<AppAttestationLogin?>()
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
    private var lastBrowserReservation: AppAttestationLogin? = null
    /**
     * Maps OAuth credential identities to anonymous aliases until App
     * Attestation controls are reset.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val owners = mutableMapOf<String, String>()
    /**
     * Bounded history of OAuth token operations observed by App Attestation
     * test controls.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val reports = ArrayDeque<AppAttestationOperation>()
    /**
     * Whether the AuthFlowTester application installed the internal bridge.
     *
     * This is for test purposes only and not intended for production use.
     */
    private var installed = false
    /**
     * Enables App Attestation and OAuth token operation observation without
     * requiring reflection-bridge installation.
     *
     * This is for test purposes only and not intended for production use.
     */
    internal var testAccess = false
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
     * The current thread's App Attestation observation context for an OAuth
     * token operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val current = ThreadLocal<AppAttestationOperation?>()
    /**
     * Supported App Attestation test-fault selector values.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val choices = setOf(
        "normal", "omit_parameter", "skip_challenge_acquisition",
        "different_challenge_hash", "local_provider_failure",
        "app_attest_failed", "app_attest_failed_retry",
    )

    /**
     * Installs the bridge only for the AuthFlowTester application context.
     *
     * This is for test purposes only and not intended for production use.
     */
    @JvmStatic @Synchronized
    fun install(context: Context) {
        require(context.applicationContext.packageName == "com.salesforce.samples.authflowtester")
        installed = true
    }

    /**
     * Reserves an App Attestation test fault for the matching OAuth grant phase
     * and account; selecting normal removes that reservation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @JvmStatic @Synchronized
    fun arm(phase: String, owner: String, choice: String) {
        check(installed || testAccess)
        require(phase in setOf("code_exchange", "refresh", "native_login"))
        require(owner.isNotBlank() && choice in choices)
        val selection = Selection(phase, owner)
        if (choice == "normal") armed.remove(selection) else armed[selection] = choice
    }

    /**
     * Captures [SalesforceSDKManager.appAttestationEnabled] and reserves the
     * next-login App Attestation test fault for one browser OAuth authorization
     * attempt.
     */
    @Synchronized
    fun reserveLogin(manager: SalesforceSDKManager): AppAttestationLogin {
        val observed = installed || testAccess
        if (observed) loginReservations++
        return AppAttestationLogin(
            manager.appAttestationEnabled, generation,
            armed.remove(Selection("code_exchange", "next_login")) ?: "normal", loginReservations,
        ).also { if (observed) lastBrowserReservation = it }
    }

    /**
     * Runs [block] with [login] as the current thread's browser App Attestation
     * snapshot. Restores the previous snapshot when [block] returns or throws.
     */
    fun <T> withLogin(login: AppAttestationLogin?, block: () -> T): T {
        val previous = loginContext.get()
        loginContext.set(login)
        return try { block() } finally { loginContext.set(previous) }
    }

    /**
     * Returns [credentialsIdentifier] when non-null, otherwise [account]'s
     * credentials identifier or legacy org/user identity. Returns null when
     * neither a credentials identifier nor an account is supplied.
     *
     * This is for test purposes only and not intended for production use.
     */
    @JvmStatic
    fun ownerForCredentials(credentialsIdentifier: String?, account: UserAccount?) =
        credentialsIdentifier ?: account?.credentialsIdentifier
        ?: account?.let { "account:${it.orgId}/${it.userId}" }

    /**
     * Captures appAttestationEnabled for one OAuth token operation and consumes
     * the matching App Attestation test fault.
     */
    @JvmStatic @Synchronized
    fun begin(
        manager: SalesforceSDKManager, grant: String?, owner: String?,
    ): AppAttestationOperation {
        val phase = when (grant) {
            "authorization_code", "hybrid_auth_code" -> "code_exchange"
            "refresh_token" -> "refresh"
            "password" -> "native_login"
            else -> "other"
        }
        val login = if (phase == "code_exchange") loginContext.get() else null
        if (login != null) loginContext.remove()
        val choice = login?.consumeChoice()
            ?: owner?.let { armed.remove(Selection(phase, it)) } ?: "normal"
        val operation = AppAttestationOperation(
            ++sequence, generation, phase, login?.enabled ?: manager.appAttestationEnabled,
            choice, installed || testAccess, ownerAlias(owner),
        )
        if (installed || testAccess) {
            reports.addLast(operation)
            while (reports.size > 50) reports.removeFirst()
        }
        return operation
    }

    /**
     * Disarms App Attestation test faults, invalidates outstanding fault
     * reservations and OAuth token operation reports, and clears AuthFlowTester
     * counters.
     *
     * Preserves captured [AppAttestationLogin.enabled] values, account
     * credentials and cryptographic keys.
     *
     * This is for test purposes only and not intended for production use.
     */
    @JvmStatic @Synchronized
    fun reset() {
        generation++
        armed.clear()
        reports.clear()
        owners.clear()
        sequence = 0
        loginReservations = 0
        lastBrowserReservation = null
    }

    /**
     * Returns [manager]'s recorded Google Play Integrity Token Provider
     * preparation-request flag. Does not establish successful App Attestation
     * client construction or Google Play Integrity Token Provider readiness.
     *
     * This is for test purposes only and not intended for production use.
     */
    @JvmStatic
    fun warmupRequested(manager: SalesforceSDKManager) = manager.isAppAttestationWarmupRequested

    /**
     * Serializes redacted AuthFlowTester fault selections and the bounded App
     * Attestation/OAuth token operation history.
     *
     * This is for test purposes only and not intended for production use.
     */
    @JvmStatic @Synchronized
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
     * Returns a stable anonymous alias for [owner] until App Attestation
     * controls are reset. Returns unobserved when observation is disabled, or
     * unattributed when [owner] is null or blank.
     *
     * This is for test purposes only and not intended for production use.
     */
    @JvmStatic @Synchronized
    fun ownerAlias(owner: String?) = if (!installed && !testAccess) "unobserved"
    else if (owner.isNullOrBlank()) "unattributed" else {
        owners.getOrPut(owner) { "account_${owners.size + 1}" }
    }

    /**
     * Whether [value] matches the current App Attestation controls reset
     * generation.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun isCurrent(value: Long) = generation == value
    /**
     * Returns the current thread's OAuth token operation observation context,
     * or null when no App Attestation observation context is bound.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun active() = current.get()
    /**
     * Runs [block] with [operation] as the current thread's App Attestation
     * observation context when [operation] is observed. Restores the previous
     * observation context when [block] returns or throws.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun <T> observing(operation: AppAttestationOperation, block: () -> T): T {
        if (!operation.observed) return block()
        val previous = current.get()
        current.set(operation)
        return try { block() } finally { current.set(previous) }
    }
}

/**
 * Immutable App Attestation settings reserved for one browser OAuth
 * authorization attempt.
 *
 * @property enabled The browser attempt's captured appAttestationEnabled value.
 */
internal class AppAttestationLogin(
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
 * App Attestation settings captured for one OAuth token operation.
 *
 * @property enabled The appAttestationEnabled value captured for this OAuth
 * token operation.
 */
internal class AppAttestationOperation(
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
     * OAuth grant phase: code exchange, refresh, password or other.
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
     * Whether App Attestation observation is enabled for this OAuth token
     * operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    val observed: Boolean,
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
     * Salesforce Challenge HTTP requests observed during this OAuth token
     * operation.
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
     * Completion marker for this OAuth token operation; zero before completion
     * and one afterward.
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
     * Generates optional App Attestation using the captured
     * appAttestationEnabled value, OAuth server hostname and reserved App
     * Attestation test fault.
     */
    fun collectAttestation(
        manager: SalesforceSDKManager, server: URI? = null, clientId: String? = null,
    ): String? {
        if (!enabled) {
            preparation = "off"
            return null
        }
        if (server != null && !supportsTokenServer(server)) {
            preparation = "unsupported"
            return null
        }
        return observing(this) {
            /*
             * Use the shared App Attestation client after checking the OAuth
             * token operation's captured appAttestationEnabled value. Later
             * changes to appAttestationEnabled apply to new OAuth token
             * operations.
             */
            val client = manager.appAttestationClient ?: run {
                preparation = "unconfigured"
                return@observing null
            }
            if (choice == "skip_challenge_acquisition") {
                injected = true
                preparation = "challenge_skipped_simulated"
                return@observing null
            }
            preparation = "preparing"
            val challenge = (if (server == null) {
                client.fetchMobileAppAttestationChallengeBlocking()
            } else client.fetchChallengeForTokenBlocking(server, clientId)) ?: run {
                preparation = "unavailable"
                return@observing null
            }
            if (choice == "local_provider_failure") {
                injected = true
                preparation = "provider_failure_simulated"
                return@observing null
            }
            val input = if (choice == "different_challenge_hash") {
                injected = true
                "$challenge:authflowtester-different-challenge"
            } else challenge
            val attestation = client.createAppAttestationBlocking(input)
            preparation = if (attestation == null) "preparation_failed" else "attestation_prepared"
            val attached = if (attestation != null && choice == "omit_parameter") {
                injected = true
                null
            } else attestation
            parameterPresent = attached != null
            attached
        }
    }

    /**
     * Sends the OAuth token HTTP request or returns the selected synthetic
     * OAuth App Attestation error response.
     */
    fun execute(httpAccess: HttpAccess, request: Request): Response {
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
        return httpAccess.okHttpClient.newCall(request).execute()
    }

    /**
     * Records [value] as this OAuth token operation's outcome.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun tokenResult(value: String) { result = value }
    /**
     * Marks this OAuth token operation complete once. Replaces a pending
     * outcome with failed_before_token_result and leaves an already recorded
     * outcome unchanged.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun finish() {
        if (completions == 0) {
            completions = 1
            if (result == "pending") result = "failed_before_token_result"
        }
    }
    /**
     * Increments the observed Salesforce Challenge HTTP request count.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun challengeRequested() { challengeRequests++ }
    /**
     * Increments the observed Google Play Integrity Token Provider preparation
     * count.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun providerPrepared() { providerPreparations++ }
    /**
     * Increments the observed Google Play Integrity Token request count.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun providerRequested() { providerRequests++ }
    /**
     * Increments the combined Google Play Integrity Token Provider preparation
     * and Integrity Token request callback count.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun providerCompleted() { providerCallbacks++ }

    /**
     * Serializes redacted App Attestation and OAuth token operation settings,
     * counters and outcomes as a JSON object.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized fun report(): JSONObject = JSONObject()
        .put("operation", id).put("phase", phase).put("owner", owner).put("enabled", enabled)
        .put("choice", choice).put("consumed", selectedChoice != "normal")
        .put("injected", injected)
        .put("preparation", preparation).put("parameterPresent", parameterPresent)
        .put("challengeRequests", challengeRequests)
        .put("providerPreparations", providerPreparations)
        .put("providerRequests", providerRequests).put("providerCallbacks", providerCallbacks)
        .put("physicalTokenRequests", physicalRequests)
        .put("simulatedResponses", simulatedResponses)
        .put("resultOrigin", if (simulatedResponses > 0) "injected_oauth_response" else "sdk_transport")
        .put("tokenBuilderCompletions", completions).put("tokenResult", result)
        .put("observed", observed)
}
