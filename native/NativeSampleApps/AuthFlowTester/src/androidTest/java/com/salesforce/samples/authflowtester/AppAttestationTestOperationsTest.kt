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

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.app.SalesforceSDKManager.Companion.getInstance
import com.salesforce.androidsdk.auth.HttpAccess
import com.salesforce.androidsdk.auth.OAuth2.OAuthFailedException
import com.salesforce.androidsdk.auth.OAuth2.makeTokenEndpointRequest
import com.salesforce.androidsdk.auth.OAuthErrorCode.APP_ATTESTATION_FAILED
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.arm
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.beginOperation
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.controller
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.ownerAlias
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.ownerForCredentials
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.reserveLogin
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.reset
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.snapshot
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol.HTTP_1_1
import okhttp3.Request
import okhttp3.Response
import okhttp3.Response.Builder
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.lang.Boolean.TYPE
import java.lang.Class.forName
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors.newFixedThreadPool
import java.util.concurrent.Executors.newSingleThreadExecutor
import java.util.concurrent.TimeUnit.SECONDS
import com.salesforce.androidsdk.accounts.UserAccountBuilder.Companion.getInstance as accountBuilder
import java.lang.Void.TYPE as VOID

/**
 * Exercises app-owned App Attestation policy, reset, redaction and the
 * installed SDK callback adapter.
 *
 * This is for test purposes only and not intended for production use.
 */
@RunWith(AndroidJUnit4::class)
class AppAttestationTestOperationsTest {

    /**
     * Clears app-owned fault reservations and observations before each case.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Before fun setUp() { reset() }

    /**
     * Clears app-owned fault reservations and observations after each case.
     *
     * This is for test purposes only and not intended for production use.
     */
    @After fun tearDown() { reset() }

    /**
     * Verifies phase/account isolation and one-time reservation consumption.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenIndependentOwnersAndPhases_whenBeginning_thenOnlyMatchingChoiceConsumed() {
        arm("refresh", "account-a", "omit_parameter")
        assertEquals("normal", begin("refresh", "account-b").choice)
        assertEquals("normal", begin("code_exchange", "account-a").choice)
        assertEquals("omit_parameter", begin("refresh", "account-a").choice)
        assertEquals("normal", begin("refresh", "account-a").choice)
    }

    /**
     * Verifies overlapping account operations consume only their account and
     * phase faults and retain separate reports through completion.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenParallelAccounts_whenBothPhasesRun_thenFaultsAndReportsRemainIsolated() {
        val choices = mapOf(
            "account-a" to listOf("omit_parameter", "skip_challenge_acquisition"),
            "account-b" to listOf("different_challenge_hash", "local_provider_failure"),
        )
        val phases = listOf("refresh", "code_exchange")
        choices.forEach { (owner, faults) ->
            phases.forEachIndexed { index, phase -> arm(phase, owner, faults[index]) }
        }
        val workers = newFixedThreadPool(2)
        val bound = CyclicBarrier(2)
        try {
            val results = choices.map { (owner, faults) ->
                workers.submit {
                    phases.forEachIndexed { index, phase ->
                        val operation = begin(phase, owner)
                        bound.await(5, SECONDS)
                        assertEquals(faults[index], operation.choice)
                        assertEquals(faults[index] != "skip_challenge_acquisition", operation.beforeChallenge())
                        val challenge = operation.challengeInput("synthetic-challenge")
                        when (faults[index]) {
                            "local_provider_failure" -> assertNull(challenge)
                            "different_challenge_hash" -> assertEquals(
                                "synthetic-challenge:authflowtester-different-challenge", challenge)
                            else -> assertEquals("synthetic-challenge", challenge)
                        }
                        assertEquals(if (faults[index] == "omit_parameter") null else "synthetic-attestation",
                            operation.attestationParameter("synthetic-attestation"))
                        operation.finish()
                        bound.await(5, SECONDS)
                    }
                }
            }
            results.forEach { it.get(10, SECONDS) }
            val reports = JSONObject(snapshot()).getJSONArray("operations")
            assertEquals(4, reports.length())
            choices.forEach { (owner, faults) ->
                phases.forEachIndexed { index, phase ->
                    val report = (0 until reports.length()).map { reports.getJSONObject(it) }
                        .single { it.getString("owner") == ownerAlias(owner) && it.getString("phase") == phase }
                    assertEquals(faults[index], report.getString("choice"))
                    assertEquals(1, report.getInt("tokenBuilderCompletions"))
                    assertEquals("normal", begin(phase, owner).choice)
                }
            }
        } finally {
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(5, SECONDS))
        }
    }

    /**
     * Verifies browser reservation isolation and one-time consumption without
     * SDK thread-local dependencies.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenBrowserReservation_whenAnotherAttemptRuns_thenFaultRemainsBound() {
        arm("code_exchange", "next_login", "different_challenge_hash")
        val login = reserveLogin(true)
        arm("code_exchange", "next_login", "omit_parameter")
        val laterLogin = reserveLogin(false)
        assertNotSame(login, laterLogin)
        assertEquals("normal", begin("code_exchange", "other").choice)
        val laterBound = beginOperation("authorization_code", "later-owner", null,
            laterLogin.enabled, laterLogin)
        assertEquals("omit_parameter", laterBound.choice)
        assertFalse(laterBound.report().getBoolean("enabled"))
        val bound = beginOperation("authorization_code", "owner", null, login.enabled, login)
        assertEquals("different_challenge_hash", bound.choice)
        assertTrue(bound.report().getBoolean("enabled"))
        assertEquals("normal", beginOperation("authorization_code", "owner", null, true, login).choice)
        assertEquals("normal", beginOperation("authorization_code", "later-owner", null, false, laterLogin).choice)
    }

    /**
     * Verifies a delayed callback through the retained SDK operation proxy
     * cannot restore reset reports or consume a newly armed fault.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenArmedAndInFlight_whenReset_thenNoFaultOrLateReportSurvives() {
        withInstalledAdapter {
            arm("refresh", "owner", "omit_parameter")
            val operation = sdkBegin("refresh_token", "owner", null, true, null)
            val ready = CountDownLatch(1)
            val deliver = CountDownLatch(1)
            val worker = newSingleThreadExecutor()
            try {
                val callbackResult = worker.submit {
                    ready.countDown()
                    assertTrue(deliver.await(5, SECONDS))
                    val event = requireNotNull(eventType.enumConstants)
                        .single { (it as Enum<*>).name == "INTEGRITY_TASK_CALLBACK_RECEIVED" }
                    callback(operation, "onEvent", event)
                    callback(operation, "onFinished")
                }
                assertTrue(ready.await(5, SECONDS))
                reset()
                arm("refresh", "owner", "skip_challenge_acquisition")
                deliver.countDown()
                callbackResult.get(10, SECONDS)
                assertEquals(0, JSONObject(snapshot()).getJSONArray("operations").length())
                assertEquals("synthetic-attestation",
                    callback(operation, "attestationParameter", "synthetic-attestation"))
                val next = sdkBegin("refresh_token", "owner", null, true, null)
                assertFalse(callback(next, "beforeChallenge") as Boolean)
                val report = latestReport()
                assertEquals("skip_challenge_acquisition", report.getString("choice"))
                assertEquals(0, report.getInt("providerCallbacks"))
                assertEquals(0, report.getInt("tokenBuilderCompletions"))
                assertEquals(1, JSONObject(snapshot()).getJSONArray("operations").length())
                sdkBegin("refresh_token", "owner", null, true, null)
                assertEquals("normal", latestReport().getString("choice"))
            } finally {
                deliver.countDown()
                worker.shutdownNow()
                assertTrue(worker.awaitTermination(5, SECONDS))
            }
        }
    }

    /**
     * Verifies reset disarms the browser test fault while retaining its
     * recorded setting.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenReservedLoginFault_whenReset_thenCapturedSettingIsPreserved() {
        arm("code_exchange", "next_login", "omit_parameter")
        val login = reserveLogin(true)
        reset()
        assertTrue(login.enabled)
        assertEquals("normal", beginOperation("authorization_code", "owner", null, true, login).choice)
    }

    /**
     * Verifies app-owned skip, Salesforce App Attestation ECA Plug-In challenge
     * input and parameter policies as policy transformations.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenNegativeChoices_whenStagesRun_thenDistinctPoliciesAreApplied() {
        arm("refresh", "owner", "skip_challenge_acquisition")
        assertFalse(begin("refresh", "owner").beforeChallenge())
        arm("refresh", "owner", "local_provider_failure")
        assertNull(begin("refresh", "owner").challengeInput("synthetic-challenge"))
        arm("refresh", "owner", "different_challenge_hash")
        assertEquals("synthetic-challenge:authflowtester-different-challenge",
            begin("refresh", "owner").challengeInput("synthetic-challenge"))
        arm("refresh", "owner", "omit_parameter")
        assertNull(begin("refresh", "owner").attestationParameter("synthetic-attestation"))
        assertEquals("synthetic-attestation", begin("refresh", "owner").attestationParameter("synthetic-attestation"))
    }

    /**
     * Verifies distinct synthetic response bodies without executing network
     * transport.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenSyntheticOAuthErrors_whenRequested_thenResponsesAreLabelledAndExact() {
        val request = Request.Builder().url("https://token.example/oauth/token").build()
        for (choice in listOf("app_attest_failed", "app_attest_failed_retry")) {
            arm("refresh", "owner", choice)
            val response = requireNotNull(begin("refresh", "owner").tokenResponse(request))
            response.use {
                assertEquals(400, it.code)
                assertTrue(it.message.contains("simulated"))
                assertEquals(choice, JSONObject(requireNotNull(it.body).string()).getString("error"))
            }
        }
        assertNull(begin("refresh", "owner").tokenResponse(request))
    }

    /**
     * Verifies report separation and exclusion of raw owner, Salesforce App
     * Attestation ECA Plug-In challenge and Attestation payloads.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenOperationPayloads_whenReporting_thenOnlyRedactedObservationsRemain() {
        val operation = beginOperation("refresh_token", "synthetic-raw-owner", null, true, null)
        operation.onEvent("GENERATION_STARTED")
        operation.onEvent("CHALLENGE_REQUESTED")
        operation.challengeInput("synthetic-raw-challenge")
        operation.onEvent("INTEGRITY_TOKEN_REQUESTED")
        operation.onEvent("ATTESTATION_CREATED")
        operation.attestationParameter("synthetic-raw-attestation")
        operation.tokenResponse(Request.Builder().url("https://token.example/oauth/token?attestation=synthetic-raw-attestation").build())
        operation.tokenResult("success")
        operation.finish()
        val text = snapshot()
        for (secret in listOf("synthetic-raw-owner", "synthetic-raw-challenge", "synthetic-raw-attestation")) {
            assertFalse(text.contains(secret))
        }
        val report = JSONObject(text).getJSONArray("operations").getJSONObject(0)
        assertTrue(report.getBoolean("parameterPresent"))
        assertEquals("attestation_prepared", report.getString("preparation"))
        assertEquals("success", report.getString("tokenResult"))
        assertEquals(1, report.getInt("physicalTokenRequests"))
        assertEquals(0, report.getInt("simulatedResponses"))
    }

    /**
     * Verifies SDK callback finalization records aborted App Attestation
     * generation and preserves that outcome through a later Google Play
     * Integrity Task callback.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenUnfinishedGeneration_whenFinalized_thenAdapterReportsAbortedGeneration() {
        val events = requireNotNull(eventType.enumConstants).associateBy { (it as Enum<*>).name }
        withInstalledAdapter {
            for (stage in listOf("CHALLENGE_REQUESTED", "PROVIDER_PREPARATION_REQUESTED")) {
                val operation = sdkBegin("refresh_token", "owner", null, true, null)
                callback(operation, "onEvent", events.getValue("GENERATION_STARTED"))
                callback(operation, "onEvent", events.getValue(stage))
                assertEquals("preparing", latestReport().getString("preparation"))
                callback(operation, "onFinished")
                val report = latestReport()
                assertEquals("preparation_aborted", report.getString("preparation"))
                assertEquals("failed_before_token_result", report.getString("tokenResult"))
                assertEquals("not_received", report.getString("resultOrigin"))
                assertEquals(0, report.getInt("physicalTokenRequests"))
                assertEquals(1, report.getInt("tokenBuilderCompletions"))
                callback(operation, "onEvent", events.getValue("INTEGRITY_TASK_CALLBACK_RECEIVED"))
                assertEquals("preparation_aborted", latestReport().getString("preparation"))
                assertEquals(1, latestReport().getInt("providerCallbacks"))
            }
        }
    }

    /**
     * Verifies finalization preserves existing App Attestation generation
     * outcomes and recorded OAuth token outcomes.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenRecordedGenerationOutcomes_whenFinalized_thenOutcomesArePreserved() {
        val outcomes = mapOf(
            null to "not_attempted",
            "DISABLED" to "off",
            "UNSUPPORTED_SERVER" to "unsupported",
            "CLIENT_UNAVAILABLE" to "unconfigured",
            "CHALLENGE_UNAVAILABLE" to "unavailable",
            "ATTESTATION_UNAVAILABLE" to "preparation_failed",
            "ATTESTATION_CREATED" to "attestation_prepared",
        )
        for ((event, outcome) in outcomes) {
            val operation = beginOperation("refresh_token", "owner", null, event != "DISABLED", null)
            event?.let(operation::onEvent)
            operation.tokenResult("synthetic-token-outcome")
            operation.finish()
            val report = operation.report()
            assertEquals(outcome, report.getString("preparation"))
            assertEquals("synthetic-token-outcome", report.getString("tokenResult"))
        }
        for ((fault, outcome) in mapOf(
            "skip_challenge_acquisition" to "challenge_skipped_simulated",
            "local_provider_failure" to "provider_failure_simulated",
        )) {
            arm("refresh", "owner", fault)
            val operation = begin("refresh", "owner")
            if (operation.beforeChallenge()) {
                operation.onEvent("GENERATION_STARTED")
                operation.challengeInput("synthetic-challenge")
            }
            operation.finish()
            assertEquals(outcome, operation.report().getString("preparation"))
        }
    }

    /**
     * Verifies repeated SDK finalization callbacks are counted while preserving
     * the first finalized App Attestation and OAuth token outcomes.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenRepeatedFinalization_whenCallbacksRepeat_thenEveryCallIsCounted() {
        val events = requireNotNull(eventType.enumConstants).associateBy { (it as Enum<*>).name }
        withInstalledAdapter {
            for (outcome in listOf(null, "success", APP_ATTESTATION_FAILED.name)) {
                val operation = sdkBegin("refresh_token", "owner", null, true, null)
                callback(operation, "onEvent", events.getValue("GENERATION_STARTED"))
                if (outcome != null) {
                    callback(operation, "onEvent", events.getValue("ATTESTATION_CREATED"))
                    callback(operation, "onTokenResult", outcome)
                }
                assertEquals(0, latestReport().getInt("tokenBuilderCompletions"))
                callback(operation, "onFinished")
                val first = latestReport()
                assertEquals(1, first.getInt("tokenBuilderCompletions"))
                assertEquals(outcome ?: "failed_before_token_result", first.getString("tokenResult"))
                assertEquals(if (outcome == null) "preparation_aborted" else "attestation_prepared",
                    first.getString("preparation"))
                callback(operation, "onEvent", events.getValue("INTEGRITY_TASK_CALLBACK_RECEIVED"))
                assertEquals(1, latestReport().getInt("tokenBuilderCompletions"))
                assertEquals(1, latestReport().getInt("providerCallbacks"))
                callback(operation, "onFinished")
                val repeated = latestReport()
                assertEquals(2, repeated.getInt("tokenBuilderCompletions"))
                assertEquals(first.getString("preparation"), repeated.getString("preparation"))
                assertEquals(first.getString("tokenResult"), repeated.getString("tokenResult"))
            }
        }
    }

    /**
     * Verifies account aliases remain stable after reports expire and match
     * aliases in armed faults and later OAuth token operations.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenManyAccountIdentities_whenReportsExpire_thenAliasesRemainStable() {
        val owner = "synthetic-original-owner"
        val alias = ownerAlias(owner)
        val original = begin("refresh", owner)
        assertEquals(alias, original.report().getString("owner"))
        repeat(75) { begin("refresh", "synthetic-other-owner-$it") }
        val reports = JSONObject(snapshot()).getJSONArray("operations")
        assertEquals(50, reports.length())
        assertFalse((0 until reports.length()).any { reports.getJSONObject(it).getString("owner") == alias })
        assertEquals(alias, ownerAlias(owner))
        arm("refresh", owner, "omit_parameter")
        val armed = JSONObject(snapshot()).getJSONArray("armed").getJSONObject(0)
        assertEquals(alias, armed.getString("owner"))
        val later = begin("refresh", owner)
        assertEquals("omit_parameter", later.choice)
        assertEquals(alias, later.report().getString("owner"))
        assertFalse(snapshot().contains(owner))
    }

    /**
     * Verifies distinct account aliases within a reset generation, fresh
     * aliases after reset, and unchanged unattributed account handling.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenAccountAliases_whenControlsReset_thenNewAliasesAreDerived() {
        for (owner in listOf(null, "", " ")) assertEquals("unattributed", ownerAlias(owner))
        val first = ownerAlias("synthetic-owner-a")
        assertNotEquals(first, ownerAlias("synthetic-owner-b"))
        assertEquals(first, ownerAlias("synthetic-owner-a"))
        reset()
        val afterReset = ownerAlias("synthetic-owner-a")
        assertNotEquals(first, afterReset)
        assertEquals(afterReset, ownerAlias("synthetic-owner-a"))
        assertTrue(afterReset.startsWith("account_"))
        assertFalse(afterReset.contains("synthetic-owner-a"))
    }

    /**
     * Verifies explicit, account and legacy ownership using a real account
     * fixture.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenAccountContext_whenResolvingOwner_thenExplicitAndLegacyIdentityAreSupported() {
        val account = accountBuilder().orgId("synthetic-org").userId("synthetic-user")
            .credentialsIdentifier("synthetic-account-credential").build()
        assertEquals("synthetic-explicit", ownerForCredentials("synthetic-explicit", account))
        assertEquals("synthetic-account-credential", ownerForCredentials(null, account))
        val legacy = accountBuilder().orgId("synthetic-org").userId("synthetic-user")
            .credentialsIdentifier(null).build()
        assertEquals("account:synthetic-org/synthetic-user", ownerForCredentials(null, legacy))
        assertNull(ownerForCredentials(null, null))
    }

    /**
     * Verifies HTTP wrapping preserves network state, user-agent metadata and
     * custom client builders from the original HTTP accessor.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenHttpWrapper_whenReadingAccessors_thenDelegateBehaviorIsPreserved() {
        var connected = false
        val builder = OkHttpClient.Builder().readTimeout(7, SECONDS)
        val delegate = object : HttpAccess(null, "synthetic-user-agent") {

            /**
             * Returns the controlled connectivity state.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun hasNetwork() = connected

            /**
             * Returns the custom HTTP-client builder.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun createNewClientBuilder() = builder
        }
        val wrapper = AppAttestationTestHttpAccess(delegate)
        assertFalse(wrapper.hasNetwork())
        connected = true
        assertTrue(wrapper.hasNetwork())
        assertEquals("synthetic-user-agent", wrapper.userAgent)
        assertSame(builder, wrapper.createNewClientBuilder())
    }

    /**
     * Verifies synthetic responses apply only to OAuth token requests, preserve
     * existing interceptors, and end with their SDK token operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenAppResponseInterceptor_whenOperationEnds_thenOrdinaryTransportIsRestored() {
        var ordinaryRequests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            ordinaryRequests++
            Builder().request(chain.request()).protocol(HTTP_1_1).code(200)
                .message("Synthetic ordinary transport").body("ordinary".toResponseBody()).build()
        }.build()
        val http = object : HttpAccess(null, null) {

            /**
             * Returns socket-free ordinary HTTP transport.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun getOkHttpClient() = client
        }
        val transport = AppAttestationTestHttpAccess(http).okHttpClient
        withInstalledAdapter {
            arm("refresh", "synthetic-owner", "app_attest_failed")
            val operation = sdkBegin("refresh_token", "synthetic-owner", null, false, null)
            val challenge = Request.Builder().url("https://token.example/mobile/attest/challenge").build()
            transport.newCall(challenge).execute().use { assertEquals("ordinary", it.body?.string()) }
            assertEquals(1, ordinaryRequests)
            val token = Request.Builder().url("https://token.example/services/oauth2/token").build()
            transport.newCall(token).execute().use {
                assertEquals("app_attest_failed", JSONObject(requireNotNull(it.body).string()).getString("error"))
            }
            assertEquals(1, ordinaryRequests)
            assertEquals(1, latestReport().getInt("simulatedResponses"))
            callback(operation, "onFinished")
            transport.newCall(token).execute().use { assertEquals("ordinary", it.body?.string()) }
            assertEquals(2, ordinaryRequests)
        }
    }

    /**
     * Verifies every retained callback's parameter order and JVM return type.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenRetainedInterfaces_whenInspecting_thenCallbackSignaturesMatchAdapter() {
        val contracts = mapOf(
            controllerType to listOf(
                Triple("reserveLogin", listOf(TYPE), Any::class.java),
                Triple("beginOperation", listOf(String::class.java, String::class.java,
                    UserAccount::class.java, TYPE, Any::class.java), operationType),
            ),
            operationType to listOf(
                Triple("beforeChallenge", emptyList(), TYPE),
                Triple("challengeInput", listOf(String::class.java), String::class.java),
                Triple("attestationParameter", listOf(String::class.java), String::class.java),
                Triple("onEvent", listOf(eventType), VOID),
                Triple("onTokenResult", listOf(String::class.java), VOID),
                Triple("onFinished", emptyList(), VOID),
            ),
        )
        for ((type, methods) in contracts) {
            assertEquals(methods.map { it.first }.toSet(), type.declaredMethods.map { it.name }.toSet())
            for ((name, parameters, result) in methods) {
                assertEquals(result, type.getMethod(name, *parameters.toTypedArray()).returnType)
            }
        }
    }

    /**
     * Verifies adapter policy callbacks, nullable values, account ownership
     * and browser reservations for code exchange and refresh.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenRealAdapter_whenDispatchingAllCallbacks_thenPoliciesAndContextSurvive() {
        withInstalledAdapter { adapter ->
            val request = Request.Builder().url("https://token.example/oauth/token").build()
            val account = accountBuilder().orgId("synthetic-org").userId("synthetic-user")
                .credentialsIdentifier("synthetic-account").build()
            val choices = listOf("normal", "skip_challenge_acquisition", "local_provider_failure",
                "different_challenge_hash", "omit_parameter", "app_attest_failed", "app_attest_failed_retry")
            for (grant in listOf("authorization_code", "refresh_token")) {
                val phase = if (grant == "refresh_token") "refresh" else "code_exchange"
                for (choice in choices) {
                    arm(phase, if (phase == "code_exchange") "next_login" else "synthetic-account", choice)
                    val reservation = controllerType.getMethod("reserveLogin", TYPE).invoke(adapter, true)
                    assertTrue(reservation is AppAttestationTestLogin)
                    assertTrue((reservation as AppAttestationTestLogin).enabled)
                    val operation = sdkBegin(grant, null, account, true, reservation)
                    assertEquals(choice != "skip_challenge_acquisition", callback(operation, "beforeChallenge"))
                    val challenge = callback(operation, "challengeInput", "synthetic-challenge")
                    assertEquals(when (choice) {
                        "local_provider_failure" -> null
                        "different_challenge_hash" -> "synthetic-challenge:authflowtester-different-challenge"
                        else -> "synthetic-challenge"
                    }, challenge)
                    assertNull(callback(operation, "attestationParameter", null))
                    assertEquals(if (choice == "omit_parameter") null else "synthetic-attestation",
                        callback(operation, "attestationParameter", "synthetic-attestation"))
                    val response = AppAttestationTestOperations.appAttestationTestTokenResponse(request)
                    if (choice.startsWith("app_attest_failed")) {
                        requireNotNull(response).use {
                            assertEquals(request, it.request)
                            assertEquals(400, it.code)
                            assertEquals(choice, JSONObject(requireNotNull(it.body).string()).getString("error"))
                        }
                    } else assertNull(response)
                    callback(operation, "onTokenResult", "synthetic-result")
                    callback(operation, "onFinished")
                    val report = latestReport()
                    assertEquals(phase, report.getString("phase"))
                    assertEquals(ownerAlias("synthetic-account"), report.getString("owner"))
                    assertTrue(report.getBoolean("enabled"))
                    assertEquals(choice, report.getString("choice"))
                    assertEquals("synthetic-result", report.getString("tokenResult"))
                    assertEquals(1, report.getInt("tokenBuilderCompletions"))
                    sdkBegin(grant, null, account, true, reservation)
                    assertEquals("normal", latestReport().getString("choice"))
                }
            }
            val disabledReservation = controllerType.getMethod("reserveLogin", TYPE).invoke(adapter, false)
            assertFalse((disabledReservation as AppAttestationTestLogin).enabled)
            val noAccount = sdkBegin(null, null, null, true, null)
            assertEquals("unattributed", latestReport().getString("owner"))
            assertTrue(latestReport().getBoolean("enabled"))
            assertEquals("synthetic-challenge", callback(noAccount, "challengeInput", "synthetic-challenge"))
            assertNull(callback(noAccount, "attestationParameter", null))
        }
    }

    /**
     * Verifies exhaustive adapter handling of the retained SDK Event enum and
     * distinguishes preparation requests, Token requests and Task callbacks.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenSdkEvents_whenForwarded_thenEveryStageHasItsExactObservation() {
        val expected = mapOf(
            "DISABLED" to ("preparation" to "off"),
            "UNSUPPORTED_SERVER" to ("preparation" to "unsupported"),
            "CLIENT_UNAVAILABLE" to ("preparation" to "unconfigured"),
            "GENERATION_STARTED" to ("preparation" to "preparing"),
            "CHALLENGE_UNAVAILABLE" to ("preparation" to "unavailable"),
            "ATTESTATION_UNAVAILABLE" to ("preparation" to "preparation_failed"),
            "ATTESTATION_CREATED" to ("preparation" to "attestation_prepared"),
            "CHALLENGE_REQUESTED" to ("challengeRequests" to 1),
            "PROVIDER_PREPARATION_REQUESTED" to ("providerPreparations" to 1),
            "INTEGRITY_TOKEN_REQUESTED" to ("providerRequests" to 1),
            "INTEGRITY_TASK_CALLBACK_RECEIVED" to ("providerCallbacks" to 1),
        )
        val stages = requireNotNull(eventType.enumConstants)
        assertEquals(expected.keys, stages.map { (it as Enum<*>).name }.toSet())
        withInstalledAdapter {
            for (event in stages) {
                val name = (event as Enum<*>).name
                val operation = sdkBegin("refresh_token", "synthetic-owner", null, name != "DISABLED", null)
                callback(operation, "onEvent", event)
                val (key, value) = expected.getValue(name)
                assertEquals(value, latestReport().get(key))
            }
        }
    }

    /**
     * Verifies an HTTP exception has no parsed OAuth result origin.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenHttpFailure_whenSdkRequestsToken_thenNoResultOriginIsReported() {
        val manager = getInstance()
        val enabled = manager.appAttestationEnabled
        val failure = IOException("synthetic-token-transport-failure")
        val client = OkHttpClient.Builder().addInterceptor { throw failure }.build()
        val http = object : HttpAccess(null, null) {

            /**
             * HTTP client that fails before any socket access.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun getOkHttpClient() = client
        }
        try {
            manager.appAttestationEnabled = false
            withInstalledAdapter {
                for (grant in listOf("authorization_code", "refresh_token")) {
                    assertSame(failure, assertThrows(IOException::class.java) {
                        makeTokenEndpointRequest(AppAttestationTestHttpAccess(http), URI("https://token.example"),
                            FormBody.Builder().add("grant_type", grant),
                            manager, "synthetic-owner", "Bearer")
                    })
                    val report = latestReport()
                    assertEquals("not_received", report.getString("resultOrigin"))
                    assertEquals("failed_before_token_result", report.getString("tokenResult"))
                    assertEquals(1, report.getInt("physicalTokenRequests"))
                    assertEquals(0, report.getInt("simulatedResponses"))
                }
            }
        } finally {
            manager.appAttestationEnabled = enabled
        }
    }

    /**
     * Verifies parsed OAuth success and error retain SDK transport provenance.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenHttpResponse_whenSdkParsesToken_thenTransportOriginIsReported() {
        val manager = getInstance()
        val enabled = manager.appAttestationEnabled
        try {
            manager.appAttestationEnabled = false
            withInstalledAdapter {
                for (code in listOf(200, 400)) {
                    val responseBody = if (code == 200) {
                        """{"access_token":"synthetic-token","instance_url":"https://instance.example","id":"https://identity.example/id/synthetic-org/synthetic-user"}"""
                    } else {
                        """{"error":"invalid_grant","error_description":"synthetic-error"}"""
                    }
                    val client = OkHttpClient.Builder().addInterceptor { chain ->
                        Builder().request(chain.request()).protocol(HTTP_1_1)
                            .code(code).message("Synthetic transport fixture")
                            .body(responseBody.toResponseBody()).build()
                    }.build()
                    val http = object : HttpAccess(null, null) {

                        /**
                         * HTTP client returning a controlled OAuth response.
                         *
                         * This is for test purposes only and not intended for
                         * production use.
                         */
                        override fun getOkHttpClient() = client
                    }
                    val request = {
                        makeTokenEndpointRequest(AppAttestationTestHttpAccess(http), URI("https://token.example"),
                            FormBody.Builder().add("grant_type", "refresh_token"),
                            manager, "synthetic-owner", "Bearer")
                    }
                    if (code == 200) assertEquals("synthetic-token", request().authToken)
                    else assertThrows(OAuthFailedException::class.java) { request() }
                    val report = latestReport()
                    assertEquals("sdk_transport", report.getString("resultOrigin"))
                    assertEquals(if (code == 200) "success" else "INVALID_GRANT",
                        report.getString("tokenResult"))
                    assertEquals(1, report.getInt("physicalTokenRequests"))
                    assertEquals(0, report.getInt("simulatedResponses"))
                }
            }
        } finally {
            manager.appAttestationEnabled = enabled
        }
    }

    /**
     * Verifies actual SDK OAuth error parsing and app-adapter finalization for
     * disabled App Attestation, with ordinary HTTP execution prohibited.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenDisabledAttestationAndRealAdapter_whenSdkRequestsToken_thenSyntheticErrorIsParsed() {
        val manager = getInstance()
        val enabled = manager.appAttestationEnabled
        val http = object : HttpAccess(null, null) {

            /**
             * Rejects ordinary HTTP execution.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun getOkHttpClient() = OkHttpClient.Builder().addInterceptor {
                error("Synthetic OAuth response must bypass ordinary transport")
            }.build()
        }
        try {
            manager.appAttestationEnabled = false
            withInstalledAdapter {
                for (grant in listOf("authorization_code", "refresh_token")) {
                    val phase = if (grant == "refresh_token") "refresh" else "code_exchange"
                    arm(phase, "synthetic-owner", "app_attest_failed")
                    val failure = assertThrows(OAuthFailedException::class.java) {
                        makeTokenEndpointRequest(AppAttestationTestHttpAccess(http), URI("https://token.example"),
                            FormBody.Builder().add("grant_type", grant).add("client_id", "synthetic-client"),
                            manager, "synthetic-owner", "Bearer")
                    }
                    assertEquals("app_attest_failed", failure.tokenErrorResponse.error)
                    assertEquals(APP_ATTESTATION_FAILED, failure.tokenErrorResponse.errorCode)
                    assertEquals(400, failure.httpStatusCode)
                    assertEquals("injected_oauth_response", latestReport().getString("resultOrigin"))
                    val report = latestReport()
                    assertEquals(phase, report.getString("phase"))
                    assertFalse(report.getBoolean("enabled"))
                    assertEquals("off", report.getString("preparation"))
                    assertEquals(0, report.getInt("challengeRequests"))
                    assertEquals(0, report.getInt("providerRequests"))
                    assertEquals(0, report.getInt("providerPreparations"))
                    assertFalse(report.getBoolean("parameterPresent"))
                    assertEquals(0, report.getInt("physicalTokenRequests"))
                    assertEquals(1, report.getInt("simulatedResponses"))
                    assertEquals(APP_ATTESTATION_FAILED.name, report.getString("tokenResult"))
                    assertEquals(1, report.getInt("tokenBuilderCompletions"))
                }
            }
        } finally {
            manager.appAttestationEnabled = enabled
        }
    }

    /**
     * Retained SDK callback installation boundary.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val bridge = forName("com.salesforce.androidsdk.auth.AppAttestationTestHooks")

    /**
     * Retained SDK controller contract implemented by the real app adapter.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val controllerType = bridge.declaredClasses.single { it.simpleName == "Controller" }

    /**
     * Retained SDK operation callback contract.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val operationType = bridge.declaredClasses.single { it.simpleName == "Operation" }

    /**
     * Authoritative retained SDK App Attestation stage vocabulary.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val eventType = bridge.declaredClasses.single { it.simpleName == "Event" }

    /**
     * Installs the real app adapter for [block] and restores prior callbacks
     * on return or failure.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun withInstalledAdapter(block: (Any) -> Unit) {
        val controllerField = bridge.getDeclaredField("installedController").apply { isAccessible = true }
        val previousController = controllerField.get(null)
        try {
            val adapter = controller(controllerType, operationType)
            bridge.getMethod("appAttestationTestInstall", controllerType)
                .invoke(null, adapter)
            block(adapter)
        } finally {
            controllerField.set(null, previousController)
        }
    }

    /**
     * Begins an operation through the SDK's retained callback entry point.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun sdkBegin(grant: String?, owner: String?, account: UserAccount?,
        enabled: Boolean, reservation: Any?) = requireNotNull(
        bridge.getMethod("appAttestationTestBeginOperation", String::class.java, String::class.java,
            UserAccount::class.java, TYPE, Any::class.java)
            .invoke(null, grant, owner, account, enabled, reservation),
    )

    /**
     * Invokes a uniquely named retained SDK operation callback.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun callback(operation: Any, name: String, vararg arguments: Any?) =
        operationType.methods.single { it.name == name }.invoke(operation, *arguments)

    /**
     * Returns the most recently recorded app-owned operation report.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun latestReport(): JSONObject {
        val operations = JSONObject(snapshot()).getJSONArray("operations")
        return operations.getJSONObject(operations.length() - 1)
    }

    /**
     * Creates an enabled App Attestation policy fixture for a phase and owner.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun begin(phase: String, owner: String) = beginOperation(
        if (phase == "refresh") "refresh_token" else "authorization_code",
        owner, null, true, null,
    )
}
