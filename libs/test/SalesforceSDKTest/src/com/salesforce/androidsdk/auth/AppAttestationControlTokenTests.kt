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
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.gms.tasks.Tasks.forException
import com.google.android.gms.tasks.Tasks.forResult
import com.google.android.play.core.integrity.IntegrityServiceException
import com.google.android.play.core.integrity.StandardIntegrityManager
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityToken
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenProvider
import com.google.android.play.core.integrity.model.StandardIntegrityErrorCode.INTEGRITY_TOKEN_PROVIDER_INVALID
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.auth.AppAttestationClient.Companion.supportsTokenServer
import com.salesforce.androidsdk.auth.AppAttestationOperations.arm
import com.salesforce.androidsdk.auth.AppAttestationOperations.reserveLogin
import com.salesforce.androidsdk.auth.AppAttestationOperations.reset
import com.salesforce.androidsdk.auth.AppAttestationOperations.snapshot
import com.salesforce.androidsdk.auth.AppAttestationOperations.testAccess
import com.salesforce.androidsdk.auth.AppAttestationOperations.withLogin
import com.salesforce.androidsdk.auth.OAuth2.OAuthFailedException
import com.salesforce.androidsdk.auth.OAuth2.TokenEndpointResponse
import com.salesforce.androidsdk.auth.OAuth2.makeTokenEndpointRequest
import com.salesforce.androidsdk.auth.OAuthErrorCode.Companion.from
import com.salesforce.androidsdk.rest.RestClient
import com.salesforce.androidsdk.rest.RestResponse
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol.HTTP_1_1
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI
import java.security.MessageDigest.getInstance

/**
 * Exercises production OAuth token request handling and App Attestation
 * generation with controlled Salesforce Challenge, Google Play Integrity Token
 * Provider and OAuth HTTP dependencies.
 *
 * This is for test purposes only and not intended for production use.
 */
@RunWith(AndroidJUnit4::class)
class AppAttestationControlTokenTests {
    /**
     * Controlled Google Play Integrity Token Provider returning synthetic
     * Integrity Tokens.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var provider: StandardIntegrityTokenProvider
    /**
     * Controlled Google Play Integrity manager with configurable Token Provider
     * preparation results.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var integrity: StandardIntegrityManager
    /**
     * Controlled HTTP transport returning a Salesforce Challenge fixture.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var rest: RestClient
    /**
     * SDK manager fixture with controlled App Attestation configuration and App
     * Attestation client access.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var manager: SalesforceSDKManager
    /**
     * Production App Attestation client using a controlled Google Play
     * Integrity manager and Salesforce Challenge HTTP transport.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var client: AppAttestationClient
    /**
     * Captured OAuth token HTTP requests.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val requests = mutableListOf<Request>()
    /**
     * Controlled OAuth token HTTP transport returning synthetic OAuth success
     * responses.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var http: HttpAccess

    /**
     * Creates isolated App Attestation controls, a controlled Google Play
     * Integrity Token Provider, a Salesforce Challenge fixture and OAuth token
     * response fixtures.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Before fun setUp() {
        reset()
        testAccess = true
        val token = mockk<StandardIntegrityToken> { every { token() } returns "synthetic-integrity-token" }
        provider = mockk { every { request(any()) } returns forResult(token) }
        integrity = mockk<StandardIntegrityManager> {
            every { prepareIntegrityToken(any()) } returns forResult(provider)
        }
        val challenge = mockk<RestResponse> {
            every { isSuccess } returns true
            every { asString() } returns "synthetic-challenge"
        }
        rest = mockk { every { sendSync(any()) } returns challenge }
        client = AppAttestationClient(
            mockk<Context>(), "synthetic-device", 123456L, integrity,
            { "unused-ui-client" }, rest,
        ).also { it.integrityTokenProvider = provider }
        manager = mockk(relaxed = true) {
            every { appAttestationEnabled } returns true
            every { appAttestationClient } returns client
            every { deviceId } returns "synthetic-device"
        }
        requests.clear()
        http = mockk {
            every { okHttpClient } returns mockk {
                every { newCall(any()) } answers {
                    val request = firstArg<Request>()
                    requests += request
                    mockk {
                        every { execute() } returns Response.Builder()
                            .request(request).protocol(HTTP_1_1).code(200).message("OK")
                            .body(
                                """{"access_token":"synthetic-access","instance_url":"https://token.example","id":"https://token.example/id/org/user"}"""
                                    .toResponseBody("application/json".toMediaType()),
                            ).build()
                    }
                }
            }
        }
    }

    /**
     * Resets App Attestation test-fault reservations and disables SDK-test
     * access to App Attestation operation observations.
     *
     * This is for test purposes only and not intended for production use.
     */
    @After fun tearDown() {
        reset()
        testAccess = false
    }

    /**
     * Verifies production App Attestation generation and reporting of the
     * parsed synthetic OAuth token response.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenNormalOperation_whenTokenSucceeds_thenActualAttestationAndResultAreReported() {
        tokenRequest()
        assertNotNull(requests.single().url.queryParameter("attestation"))
        val report = operation()
        assertTrue(report.getBoolean("parameterPresent"))
        assertEquals("attestation_prepared", report.getString("preparation"))
        assertEquals("success", report.getString("tokenResult"))
        assertEquals(1, report.getInt("tokenBuilderCompletions"))
        assertEquals(1, report.getInt("challengeRequests"))
        assertEquals(1, report.getInt("providerRequests"))
        val text = snapshot()
        listOf("synthetic-integrity-token", "synthetic-access", "synthetic-challenge", "owner-a").forEach {
            assertFalse(text.contains(it))
        }
    }

    /**
     * Verifies omission of the entire OAuth attestation parameter after
     * production App Attestation generation for one OAuth token operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenOmission_whenRequestRuns_thenWholeParameterIsAbsentAfterAttestationPreparation() {
        arm("refresh", "owner-a", "omit_parameter")
        tokenRequest()
        assertNull(requests.single().url.queryParameter("attestation"))
        assertEquals("attestation_prepared", operation().getString("preparation"))
        verify(exactly = 1) { rest.sendSync(any()) }
        verify(exactly = 1) { provider.request(any()) }
        tokenRequest()
        assertNotNull(requests.last().url.queryParameter("attestation"))
    }

    /**
     * Verifies that the selected App Attestation test fault skips Salesforce
     * Challenge HTTP requests and Google Play Integrity Token requests.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenSkippedChallenge_whenRequestRuns_thenNoChallengeOrProviderRequestOccurs() {
        arm("refresh", "owner-a", "skip_challenge_acquisition")
        tokenRequest()
        assertNull(requests.single().url.queryParameter("attestation"))
        verify(exactly = 0) { rest.sendSync(any()) }
        verify(exactly = 0) { provider.request(any()) }
        assertEquals("challenge_skipped_simulated", operation().getString("preparation"))
    }

    /**
     * Verifies that the challenge-hash test fault changes the Google Play
     * Integrity Token request hash input after fetching the Salesforce
     * Challenge fixture.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenMismatch_whenRequestRuns_thenRealChallengeIsFetchedAndOnlyIntegrityTokenInputChanges() {
        arm("refresh", "owner-a", "different_challenge_hash")
        tokenRequest()
        verify(exactly = 1) { rest.sendSync(match { it.path.contains("consumerKey=synthetic-client") }) }
        val expectedHash = getInstance("SHA-256")
            .digest("synthetic-challenge:authflowtester-different-challenge".toByteArray())
            .joinToString("") { "%02x".format(it) }
        verify(exactly = 1) { provider.request(match { it.toString().contains(expectedHash) }) }
        assertNotNull(requests.single().url.queryParameter("attestation"))
    }

    /**
     * Verifies continued ordinary OAuth token handling after a simulated
     * unavailable Google Play Integrity Token, without an injected OAuth error
     * response.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenLocalFailure_whenRequestRuns_thenNoOAuthErrorIsInvented() {
        arm("refresh", "owner-a", "local_provider_failure")
        tokenRequest()
        assertEquals("provider_failure_simulated", operation().getString("preparation"))
        assertEquals("success", operation().getString("tokenResult"))
        assertNull(requests.single().url.queryParameter("attestation"))
        verify(exactly = 0) { provider.request(any()) }
    }

    /**
     * Verifies that each selected synthetic OAuth error is parsed through
     * production OAuth token response handling.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenSimulatedErrors_whenRequestRuns_thenRealOAuthParserDeliversExactErrorOnce() {
        for (choice in listOf("app_attest_failed", "app_attest_failed_retry")) {
            arm("refresh", "owner-a", choice)
            val error = assertThrows(OAuthFailedException::class.java) { tokenRequest() }
            assertEquals(choice, error.tokenErrorResponse.error)
            assertEquals(from(choice), error.tokenErrorResponse.errorCode)
            assertEquals(0, requests.size)
            assertEquals(1, operation().getInt("simulatedResponses"))
            assertEquals(1, operation().getInt("tokenBuilderCompletions"))
        }
    }

    /**
     * Verifies that appAttestationEnabled=false skips App Attestation client
     * access, Salesforce Challenge requests and Google Play Integrity Token
     * requests.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenGateOff_whenRequestRuns_thenNoClientOrAttestationWorkOccurs() {
        every { manager.appAttestationEnabled } returns false
        tokenRequest()
        assertNull(requests.single().url.queryParameter("attestation"))
        verify(exactly = 0) { manager.appAttestationClient }
        verify(exactly = 0) { rest.sendSync(any()) }
        verify(exactly = 0) { provider.request(any()) }
    }

    /**
     * Verifies App Attestation parameter inclusion across false/true/false/true
     * appAttestationEnabled values for OAuth authorization code exchange and
     * OAuth token refresh.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenPreparedClient_whenGateCyclesForCodeAndRefresh_thenOnlyEnabledRequestsGetAttestation() {
        var enabled = false
        every { manager.appAttestationEnabled } answers { enabled }
        for (grant in listOf("authorization_code", "refresh_token")) {
            for (setting in listOf(false, true, false, true)) {
                enabled = setting
                tokenRequest(grant = grant)
                assertEquals(setting, requests.last().url.queryParameter("attestation") != null)
                assertEquals(if (setting) "attestation_prepared" else "off", operation().getString("preparation"))
                assertEquals(if (grant == "refresh_token") "refresh" else "code_exchange", operation().getString("phase"))
            }
        }
        verify(exactly = 1) { integrity.prepareIntegrityToken(any()) }
        verify(exactly = 4) { rest.sendSync(any()) }
        verify(exactly = 4) { provider.request(any()) }
        assertEquals(8, requests.size)
    }

    /**
     * Verifies that OAuth authorization code exchange retains the browser
     * attempt's captured appAttestationEnabled=true value after the SDK value
     * becomes false. Verifies that the next OAuth token operation captures
     * false.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenEnabledBrowserAttempt_whenGateTurnsOffBeforeExchange_thenCapturedDecisionIsRetained() {
        val login = reserveLogin(manager)
        every { manager.appAttestationEnabled } returns false
        withLogin(login) {
            tokenRequest(grant = "authorization_code")
        }
        assertNotNull(requests.single().url.queryParameter("attestation"))
        assertTrue(operation().getBoolean("enabled"))
        tokenRequest(grant = "authorization_code")
        assertNull(requests.last().url.queryParameter("attestation"))
        assertFalse(operation().getBoolean("enabled"))
        verify(exactly = 1) { manager.appAttestationClient }
        verify(exactly = 1) { rest.sendSync(any()) }
        verify(exactly = 1) { provider.request(any()) }
    }

    /**
     * Verifies that an in-flight OAuth token operation retains its captured
     * appAttestationEnabled value and the next operation captures the updated
     * SDK value.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenGateChangesDuringChallenge_whenRequestFinishes_thenOriginalOperationKeepsAttestation() {
        every { rest.sendSync(any()) } answers {
            every { manager.appAttestationEnabled } returns false
            mockk { every { isSuccess } returns true; every { asString() } returns "synthetic-challenge" }
        }
        tokenRequest()
        assertNotNull(requests.single().url.queryParameter("attestation"))
        tokenRequest()
        assertNull(requests.last().url.queryParameter("attestation"))
    }

    /**
     * Verifies that Google Play Integrity Token Provider recovery retains the
     * Salesforce Challenge hash input without consuming another App Attestation
     * test fault.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenBoundMismatch_whenProviderRecovers_thenNextChoiceStaysArmed() {
        val invalid = mockk<IntegrityServiceException>(relaxed = true) {
            every { errorCode } returns INTEGRITY_TOKEN_PROVIDER_INVALID
        }
        val recoveredToken = mockk<StandardIntegrityToken> {
            every { token() } returns "synthetic-recovered-integrity-token"
        }
        var first = true
        every { provider.request(any()) } answers {
            if (first) {
                first = false
                arm("refresh", "owner-a", "omit_parameter")
                forException(invalid)
            } else forResult(recoveredToken)
        }
        arm("refresh", "owner-a", "different_challenge_hash")
        tokenRequest()
        assertNotNull(requests.single().url.queryParameter("attestation"))
        val inputHash = getInstance("SHA-256")
            .digest("synthetic-challenge:authflowtester-different-challenge".toByteArray())
            .joinToString("") { "%02x".format(it) }
        verify(exactly = 2) { provider.request(match { it.toString().contains(inputHash) }) }
        val armed = JSONObject(snapshot()).getJSONArray("armed")
        assertEquals("omit_parameter", armed.getJSONObject(0).getString("choice"))
        tokenRequest()
        assertNull(requests.last().url.queryParameter("attestation"))
    }

    /**
     * Verifies exclusion of Salesforce login-pool and unsupported OAuth
     * endpoints before Salesforce Challenge or Google Play Integrity Token
     * requests.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenExcludedServer_whenRequestRuns_thenChallengeAndIntegrityTokenAreSkipped() {
        for (server in listOf("https://login.salesforce.com", "https://test.salesforce.com/",
            "https://welcome.salesforce.com/discovery", "http://token.example")) {
            requests.clear()
            tokenRequest(server)
            assertNull(requests.single().url.queryParameter("attestation"))
            assertEquals("unsupported", operation().getString("preparation"))
        }
        verify(exactly = 0) { rest.sendSync(any()) }
        verify(exactly = 0) { provider.request(any()) }
    }

    /**
     * Verifies that OAuth token server URIs without a hostname are ineligible
     * for App Attestation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenHostlessServer_whenCheckingSupport_thenExcludedBeforeProviderAccess() {
        assertFalse(supportsTokenServer(URI("/relative-path")))
    }

    /**
     * Verifies that a missing OAuth client ID prevents Salesforce Challenge
     * requests and App Attestation generation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenMissingClientId_whenRequestRuns_thenNoChallengeOrEmptyEnvelopeIsSent() {
        makeTokenEndpointRequest(
            http, URI("https://token.example"), FormBody.Builder().add("grant_type", "refresh_token"),
            manager, "owner-a", null,
        )
        assertNull(requests.single().url.queryParameter("attestation"))
        verify(exactly = 0) { rest.sendSync(any()) }
        verify(exactly = 0) { provider.request(any()) }
    }

    /**
     * Invokes production OAuth token request handling with a controlled OAuth
     * grant type and token server URI.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun tokenRequest(
        server: String = "https://token.example", grant: String = "refresh_token",
    ): TokenEndpointResponse {
        val body = FormBody.Builder().add("grant_type", grant).add("client_id", "synthetic-client")
        if (grant == "refresh_token") body.add("refresh_token", "synthetic-refresh")
        else body.add("code", "synthetic-code").add("code_verifier", "synthetic-verifier")
        return makeTokenEndpointRequest(http, URI(server), body, manager, "owner-a", null)
    }
    /**
     * Returns the latest redacted App Attestation/OAuth token operation as a
     * JSON object.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun operation(): JSONObject {
        val operations = JSONObject(snapshot()).getJSONArray("operations")
        return operations.getJSONObject(operations.length() - 1)
    }
}
