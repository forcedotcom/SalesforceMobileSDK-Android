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
import androidx.test.platform.app.InstrumentationRegistry.getInstrumentation
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks.forException
import com.google.android.gms.tasks.Tasks.forResult
import com.google.android.play.core.integrity.IntegrityServiceException
import com.google.android.play.core.integrity.StandardIntegrityManager
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityToken
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenProvider
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenRequest
import com.google.android.play.core.integrity.model.StandardIntegrityErrorCode.INTEGRITY_TOKEN_PROVIDER_INVALID
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.auth.AppAttestationContext.captureAppAttestationTransaction
import com.salesforce.androidsdk.auth.AppAttestationContext.withAppAttestationTransaction
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Controller
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.ATTESTATION_CREATED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.CHALLENGE_REQUESTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.DISABLED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.GENERATION_STARTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.INTEGRITY_TASK_CALLBACK_RECEIVED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.INTEGRITY_TOKEN_REQUESTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.PROVIDER_PREPARATION_REQUESTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestBindOperation
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestCurrentOperation
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestRestoreOperation
import com.salesforce.androidsdk.auth.OAuth2.OAuthFailedException
import com.salesforce.androidsdk.auth.OAuth2.TokenEndpointResponse
import com.salesforce.androidsdk.auth.OAuth2.makeTokenEndpointRequest
import com.salesforce.androidsdk.auth.OAuth2.swapJWTForTokens
import com.salesforce.androidsdk.auth.dpop.DPoPKeyManager
import com.salesforce.androidsdk.auth.dpop.DPoPKeyManager.aliasForCredentialsIdentifier
import com.salesforce.androidsdk.auth.dpop.DPoPKeyManager.generateOrLoadKeyPair
import com.salesforce.androidsdk.auth.dpop.DPoPKeyManager.loadKeyPair
import com.salesforce.androidsdk.auth.dpop.DPoPNonceCache
import com.salesforce.androidsdk.auth.dpop.DPoPProofBuilder
import com.salesforce.androidsdk.auth.dpop.DPoPProofBuilder.buildProof
import com.salesforce.androidsdk.rest.RestClient
import com.salesforce.androidsdk.rest.RestResponse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.unmockkObject
import io.mockk.verify
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol.HTTP_1_1
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.URI
import java.security.KeyPair
import java.security.MessageDigest.getInstance
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import com.salesforce.androidsdk.auth.dpop.DPoPNonceCache.get as getDPoPNonce
import com.salesforce.androidsdk.auth.dpop.DPoPNonceCache.store as storeDPoPNonce

/**
 * Exercises real SDK OAuth and App Attestation paths with controlled callbacks,
 * provider Tasks and HTTP responses.
 *
 * This is for test purposes only and not intended for production use.
 */
@RunWith(AndroidJUnit4::class)
class AppAttestationControlTokenTests {

    /**
     * Controlled Google Play Integrity Token Provider.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var provider: StandardIntegrityTokenProvider

    /**
     * Controlled Google Play Integrity manager.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var integrity: StandardIntegrityManager

    /**
     * Controlled Salesforce App Attestation ECA Plug-In challenge transport.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var rest: RestClient

    /**
     * SDK manager fixture supplying the actual App Attestation client.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var manager: SalesforceSDKManager

    /**
     * Controlled resolver for server-specific OAuth client IDs.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var consumerKeyProvider: RemoteAccessConsumerKeyProvider

    /**
     * Actual App Attestation client with controlled provider and HTTP
     * dependencies.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var client: AppAttestationClient

    /**
     * Controlled OAuth HTTP transport.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var http: HttpAccess

    /**
     * Recording App Attestation test controller.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var controller: RecordingAppAttestationController

    /**
     * Previously installed App Attestation test controller.
     *
     * This is for test purposes only and not intended for production use.
     */
    private var previousController: Controller? = null

    /**
     * Actual outgoing OAuth requests.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val requests = mutableListOf<Request>()

    /**
     * Factory for controlled real-transport responses.
     *
     * This is for test purposes only and not intended for production use.
     */
    private var responseForRequest: (Request) -> Response = { successResponse(it) }

    /**
     * Creates controlled Salesforce App Attestation ECA Plug-In challenge,
     * provider and OAuth dependencies and installs recording SDK callbacks.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Before fun setUp() {
        controller = RecordingAppAttestationController()
        previousController = replaceAppAttestationTestController(controller)
        val token = mockk<StandardIntegrityToken> { every { token() } returns "synthetic-integrity-token" }
        provider = mockk { every { request(any()) } returns forResult(token) }
        // Complete startup preparation before per-case provider changes.
        val warmup = TaskCompletionSource<StandardIntegrityTokenProvider>()
        integrity = mockk { every { prepareIntegrityToken(any()) } returns warmup.task }
        val challenge = mockk<RestResponse> {
            every { isSuccess } returns true
            every { asString() } returns "synthetic-challenge"
        }
        rest = mockk { every { sendSync(any()) } returns challenge }
        consumerKeyProvider = mockk {
            coEvery { getRemoteConsumerKey(any()) } returns "configured-client"
        }
        client = AppAttestationClient(
            mockk<Context>(), "synthetic-device", 123456L, integrity,
            consumerKeyProvider, rest,
        )
        warmup.setResult(provider)
        getInstrumentation().waitForIdleSync()
        every { integrity.prepareIntegrityToken(any()) } returns forResult(provider)
        manager = mockk(relaxed = true) {
            every { appAttestationEnabled } returns true
            every { appAttestationClient } returns client
            every { deviceId } returns "synthetic-device"
        }
        requests.clear()
        responseForRequest = { successResponse(it) }
        http = mockk {
            every { okHttpClient } returns mockk {
                every { newCall(any()) } answers {
                    val request = firstArg<Request>()
                    requests += request
                    mockk {
                        every { execute() } answers {
                            controller.operations.lastOrNull()?.responseForRequest(request)
                                ?: responseForRequest(request)
                        }
                    }
                }
            }
        }
    }

    /**
     * Restores the App Attestation test controller and releases the mocks.
     *
     * This is for test purposes only and not intended for production use.
     */
    @After fun tearDown() {
        replaceAppAttestationTestController(previousController)
        unmockkAll()
    }

    /**
     * Verifies Salesforce App Attestation ECA Plug-In challenge acquisition,
     * Integrity Token generation and OAuth transport with parsed-result and
     * finalization callbacks.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenRecordingCallbacks_whenTokenSucceeds_thenActualStagesAndResultAreDelivered() {
        val token = tokenRequest()
        assertEquals("owner-a", token.credentialsIdentifier)
        val operation = controller.operations.single()
        assertNotNull(requests.single().url.queryParameter("attestation"))
        assertTrue(operation.events.containsAll(listOf(GENERATION_STARTED, CHALLENGE_REQUESTED, INTEGRITY_TOKEN_REQUESTED, ATTESTATION_CREATED)))
        assertEquals("success", operation.result)
        assertEquals(1, operation.finishes)
        assertEquals("owner-a", operation.credentialsIdentifier)
        assertEquals("refresh_token", operation.grant)
    }

    /**
     * Verifies ordinary SDK generation and HTTP transport without any test
     * operation callbacks.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenNoController_whenTokenSucceeds_thenNormalGenerationAndTransportRemain() {
        replaceAppAttestationTestController(null)
        tokenRequest()
        assertNotNull(requests.single().url.queryParameter("attestation"))
        assertTrue(controller.operations.isEmpty())
        verify(exactly = 1) { rest.sendSync(any()) }
        verify(exactly = 1) { provider.request(any()) }
    }

    /**
     * Verifies captured appAttestationEnabled=false skips the App Attestation
     * client, Salesforce App Attestation ECA Plug-In challenge acquisition and
     * Google Play Integrity work while ordinary OAuth continues.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenGateOff_whenTokenRuns_thenClientAndGenerationAreSkipped() {
        every { manager.appAttestationEnabled } returns false
        tokenRequest()
        assertNull(requests.single().url.queryParameter("attestation"))
        assertEquals(listOf(DISABLED), controller.operations.single().events.toList())
        verify(exactly = 0) { manager.appAttestationClient }
        verify(exactly = 0) { rest.sendSync(any()) }
        verify(exactly = 0) { provider.request(any()) }
    }

    /**
     * Verifies optional parameter transformation after actual Attestation
     * generation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenControllerOmission_whenTokenRuns_thenGeneratedParameterCanBeRemoved() {
        controller.configure = { it.transformAttestation = { null } }
        tokenRequest()
        assertFalse(requests.single().url.queryParameterNames.contains("attestation"))
        verify(exactly = 1) { rest.sendSync(any()) }
        verify(exactly = 1) { provider.request(any()) }
    }

    /**
     * Verifies interception of Salesforce App Attestation ECA Plug-In challenge
     * acquisition before HTTP or provider work.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenControllerSkipsChallenge_whenTokenRuns_thenGenerationIsNotEntered() {
        controller.configure = { it.allowChallenge = false }
        tokenRequest()
        assertNull(requests.single().url.queryParameter("attestation"))
        verify(exactly = 0) { rest.sendSync(any()) }
        verify(exactly = 0) { provider.request(any()) }
    }

    /**
     * Verifies that the provider hashes the callback-supplied Salesforce App
     * Attestation ECA Plug-In challenge after its acquisition.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenControllerChangesChallenge_whenTokenRuns_thenProviderHashesReturnedInput() {
        controller.configure = { it.transformChallenge = { value -> "$value:controlled-change" } }
        tokenRequest()
        val hash = getInstance("SHA-256").digest("synthetic-challenge:controlled-change".toByteArray())
            .joinToString("") { "%02x".format(it) }
        verify(exactly = 1) { provider.request(match { it.toString().contains(hash) }) }
        assertNotNull(requests.single().url.queryParameter("attestation"))
    }

    /**
     * Verifies the nullable Salesforce App Attestation ECA Plug-In challenge
     * input hook without inventing an OAuth error response.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenControllerReturnsUnavailableInput_whenTokenRuns_thenOrdinaryOAuthContinues() {
        controller.configure = { it.transformChallenge = { null } }
        tokenRequest()
        assertNull(requests.single().url.queryParameter("attestation"))
        assertEquals("success", controller.operations.single().result)
        verify(exactly = 0) { provider.request(any()) }
    }

    /**
     * Verifies controlled HTTP responses pass through the SDK OAuth
     * error parser and finalization boundary.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenControlledTransportResponse_whenTokenRuns_thenProductionParserDeliversItsError() {
        for (error in listOf("app_attest_failed", "app_attest_failed_retry")) {
            controller.configure = { operation ->
                operation.response = { request ->
                    Response.Builder().request(request).protocol(HTTP_1_1).code(400).message("Controlled error")
                        .body("""{"error":"$error","error_description":"synthetic"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
            val failure = assertThrows(OAuthFailedException::class.java) { tokenRequest() }
            assertEquals(error, failure.tokenErrorResponse.error)
            assertEquals(1, controller.operations.last().finishes)
        }
        assertEquals(2, requests.size)
    }

    /**
     * Verifies JWT-bearer exchange resolves the App Attestation OAuth client
     * ID against the token server, independently of
     * [AppAttestationClient.apiHostName].
     * The JWT token form retains its existing fields.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenJwtBearerWithoutClientField_whenEnabled_thenConfiguredClientIsUsed() {
        mockkObject(SalesforceSDKManager.Companion)
        try {
            every { SalesforceSDKManager.getInstance() } returns manager
            client.apiHostName = "unrelated.example"
            coEvery { consumerKeyProvider.getRemoteConsumerKey(any()) } answers {
                when (firstArg<String>()) {
                    "https://token.example" -> "configured-client"
                    "https://unrelated.example" -> "unrelated-client"
                    else -> null
                }
            }
            var enabled = false
            every { manager.appAttestationEnabled } answers { enabled }
            swapJWTForTokens(http, URI("https://token.example"), "synthetic-assertion")
            assertNull(requests.single().url.queryParameter("attestation"))
            verify(exactly = 0) { rest.sendSync(any()) }
            coVerify(exactly = 0) { consumerKeyProvider.getRemoteConsumerKey(any()) }
            enabled = true
            swapJWTForTokens(http, URI("https://token.example"), "synthetic-assertion")
            assertNotNull(requests.last().url.queryParameter("attestation"))
            coVerify(exactly = 1) {
                consumerKeyProvider.getRemoteConsumerKey("https://token.example")
            }
            coVerify(exactly = 0) {
                consumerKeyProvider.getRemoteConsumerKey("https://unrelated.example")
            }
            verify(exactly = 1) {
                rest.sendSync(match {
                    it.path.startsWith("https://token.example/mobile/attest/challenge?") &&
                        it.path.contains("consumerKey=configured-client")
                })
            }
            for (request in requests) {
                val body = request.body as FormBody
                assertEquals(listOf("grant_type", "assertion"), (0 until body.size).map(body::name))
                assertEquals("synthetic-assertion", body.value(1))
            }
        } finally {
            unmockkObject(SalesforceSDKManager.Companion)
        }
    }

    /**
     * Verifies independent flag capture across code-exchange and refresh
     * operations.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenGateCycles_whenCodeAndRefreshRun_thenEachOperationCapturesItsSetting() {
        var enabled = false
        every { manager.appAttestationEnabled } answers { enabled }
        for (grant in listOf("authorization_code", "refresh_token")) {
            for (setting in listOf(false, true, false, true)) {
                enabled = setting
                tokenRequest(grant = grant)
                assertEquals(setting, requests.last().url.queryParameter("attestation") != null)
                assertEquals(setting, controller.operations.last().enabled)
            }
        }
        verify(exactly = 1) { integrity.prepareIntegrityToken(any()) }
        verify(exactly = 4) { provider.request(any()) }
    }

    /**
     * Verifies transfer of the browser setting and opaque reservation to code
     * exchange.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenBrowserCapture_whenGateTurnsOff_thenExchangeUsesCapturedDecision() {
        val attestationTransaction = captureAppAttestationTransaction(manager)
        every { manager.appAttestationEnabled } returns false
        withAppAttestationTransaction(attestationTransaction) { tokenRequest(grant = "authorization_code") }
        assertNotNull(requests.single().url.queryParameter("attestation"))
        assertTrue(controller.operations.single().enabled)
        assertSame(controller.reservations.single(), controller.operations.single().reservation)
        tokenRequest(grant = "authorization_code")
        assertNull(requests.last().url.queryParameter("attestation"))
        assertFalse(controller.operations.last().enabled)
    }

    /**
     * Verifies in-flight enablement consistency and capture of the next
     * operation setting.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenGateChangesDuringChallenge_whenOperationFinishes_thenCapturedDecisionSurvives() {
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
     * Verifies a delayed provider-preparation Task listener reports to the
     * original App Attestation operation after the thread binding changes.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenDelayedPreparation_whenBindingChanges_thenOriginalOperationReceivesCallback() {
        val delayed = TaskCompletionSource<StandardIntegrityTokenProvider>()
        every { integrity.prepareIntegrityToken(any()) } returns delayed.task
        val received = CountDownLatch(1)
        val original = RecordingAppAttestationOperation(null, "original", null, true, null)
        original.eventReceived = { if (it == INTEGRITY_TASK_CALLBACK_RECEIVED) received.countDown() }
        val previousOperation = appAttestationTestBindOperation(original)
        try {
            assertSame(delayed.task, client.googlePlayAppIntegrityClient.prepareIntegrityTokenProvider())
        } finally {
            appAttestationTestRestoreOperation(original, previousOperation)
        }
        val replacement = RecordingAppAttestationOperation(null, "replacement", null, true, null)
        val previousReplacementOperation = appAttestationTestBindOperation(replacement)
        try {
            assertFalse(delayed.task.isComplete)
            assertEquals(listOf(PROVIDER_PREPARATION_REQUESTED), original.events.toList())
            assertEquals(0, original.events.count { it == INTEGRITY_TASK_CALLBACK_RECEIVED })
            delayed.setResult(provider)
            assertTrue(received.await(5, SECONDS))
            assertEquals(1, original.events.count { it == INTEGRITY_TASK_CALLBACK_RECEIVED })
            assertTrue(replacement.events.isEmpty())
            assertSame(replacement, appAttestationTestCurrentOperation())
            verify(exactly = 2) { integrity.prepareIntegrityToken(any()) }
            verify(exactly = 0) { provider.request(any()) }
        } finally {
            appAttestationTestRestoreOperation(replacement, previousReplacementOperation)
        }
    }

    /**
     * Verifies callback/input retention through baseline provider recovery
     * without creating another logical operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenProviderRecovery_whenGenerationRetries_thenSameCallbackSessionIsUsed() {
        val invalid = mockk<IntegrityServiceException>(relaxed = true) {
            every { errorCode } returns INTEGRITY_TOKEN_PROVIDER_INVALID
        }
        val recovered = mockk<StandardIntegrityToken> { every { token() } returns "synthetic-recovered" }
        val tokenRequests = mutableListOf<StandardIntegrityTokenRequest>()
        var first = true
        every { provider.request(any()) } answers {
            tokenRequests += firstArg<StandardIntegrityTokenRequest>()
            if (first) {
                first = false
                controller.configure = { it.transformAttestation = { null } }
                forException(invalid)
            } else forResult(recovered)
        }
        controller.configure = { it.transformChallenge = { value -> "$value:controlled-change" } }
        tokenRequest()
        assertEquals(1, controller.operations.size)
        assertEquals(2, controller.operations.single().events.count { it == INTEGRITY_TOKEN_REQUESTED })
        val hash = getInstance("SHA-256").digest("synthetic-challenge:controlled-change".toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals(listOf(hash, hash), tokenRequests.map { it.requestHash() })
        assertEquals(1, controller.operations.single().events.count { it == PROVIDER_PREPARATION_REQUESTED })
        assertEquals(1, controller.operations.single().finishes)
        verify(exactly = 1) { rest.sendSync(any()) }
        verify(exactly = 2) { integrity.prepareIntegrityToken(any()) }
        verify(exactly = 2) { provider.request(any()) }
        assertNotNull(requests.single().url.queryParameter("attestation"))
        tokenRequest()
        assertEquals(2, controller.operations.size)
        assertNull(requests.last().url.queryParameter("attestation"))
    }

    /**
     * Verifies real SDK endpoint and OAuth client-ID exclusions before provider
     * requests.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenExcludedServerOrMissingClient_whenTokenRuns_thenGenerationIsSkipped() {
        for (server in listOf("https://login.salesforce.com", "https://test.salesforce.com/",
            "https://welcome.salesforce.com/discovery", "http://token.example")) {
            tokenRequest(server)
            assertNull(requests.last().url.queryParameter("attestation"))
        }
        makeTokenEndpointRequest(http, URI("https://token.example"),
            FormBody.Builder().add("grant_type", "refresh_token"), manager, "owner-a", "Bearer")
        assertNull(requests.last().url.queryParameter("attestation"))
        verify(exactly = 0) { rest.sendSync(any()) }
        verify(exactly = 0) { provider.request(any()) }
    }

    /**
     * Verifies Salesforce App Attestation ECA Plug-In challenge transport
     * failure aborts OAuth and restores the outer App Attestation observation
     * binding with one finalization.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenChallengeFailure_whenTokenAborts_thenOuterBindingIsRestored() {
        val failure = IOException("synthetic-challenge-failure")
        every { rest.sendSync(any()) } throws failure
        val outer = RecordingAppAttestationOperation(null, "outer", null, true, null)
        val previousOperation = appAttestationTestBindOperation(outer)
        try {
            assertSame(failure, assertThrows(IOException::class.java) { tokenRequest() })
            assertSame(outer, appAttestationTestCurrentOperation())
            assertEquals(1, controller.operations.single().finishes)
            assertNull(controller.operations.single().result)
            assertTrue(requests.isEmpty())
            verify(exactly = 0) { provider.request(any()) }
        } finally {
            appAttestationTestRestoreOperation(outer, previousOperation)
        }
    }

    /**
     * Verifies failed provider preparation aborts OAuth and restores the outer
     * App Attestation observation binding with one finalization.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenPreparationFailure_whenTokenAborts_thenOuterBindingIsRestored() {
        val failure = IOException("synthetic-preparation-failure")
        client.googlePlayAppIntegrityClient.integrityTokenProvider = null
        every { integrity.prepareIntegrityToken(any()) } returns forException(failure)
        client.googlePlayAppIntegrityClient.prepareIntegrityTokenProvider()
        val outer = RecordingAppAttestationOperation(null, "outer", null, true, null)
        val previousOperation = appAttestationTestBindOperation(outer)
        try {
            assertSame(failure, assertThrows(IOException::class.java) { tokenRequest() })
            assertSame(outer, appAttestationTestCurrentOperation())
            assertEquals(1, controller.operations.single().finishes)
            assertNull(controller.operations.single().result)
            assertTrue(requests.isEmpty())
            verify(exactly = 1) { rest.sendSync(any()) }
            verify(exactly = 0) { provider.request(any()) }
        } finally {
            appAttestationTestRestoreOperation(outer, previousOperation)
        }
    }

    /**
     * Verifies a non-retryable Integrity Token Task failure permits ordinary
     * OAuth without Attestation and restores App Attestation observation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenTokenTaskFailure_whenOAuthContinues_thenAttestationIsOmitted() {
        every { provider.request(any()) } returns forException(IOException("synthetic-token-failure"))
        val outer = RecordingAppAttestationOperation(null, "outer", null, true, null)
        val previousOperation = appAttestationTestBindOperation(outer)
        try {
            tokenRequest()
            assertNull(requests.single().url.queryParameter("attestation"))
            assertEquals("success", controller.operations.single().result)
            assertEquals(1, controller.operations.single().finishes)
            assertSame(outer, appAttestationTestCurrentOperation())
            verify(exactly = 1) { provider.request(any()) }
        } finally {
            appAttestationTestRestoreOperation(outer, previousOperation)
        }
    }

    /**
     * Verifies original HTTP failure propagation, one finalization and restored
     * observation binding.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenHttpFailure_whenTokenAborts_thenFinalizationDoesNotReplaceException() {
        val failure = IOException("synthetic-transport-failure")
        responseForRequest = { throw failure }
        assertSame(failure, assertThrows(IOException::class.java) { tokenRequest() })
        assertEquals(1, controller.operations.single().finishes)
        assertNull(controller.operations.single().result)
        assertNull(appAttestationTestCurrentOperation())
    }

    /**
     * Verifies a local missing-bound-key DPoP failure produces no parsed OAuth
     * outcome, sends no HTTP request and still finalizes test observation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenMissingDpopKey_whenTokenAborts_thenNoParsedOAuthOutcomeIsReported() {
        mockkObject(DPoPKeyManager)
        every { aliasForCredentialsIdentifier(any()) } returns "synthetic-alias"
        every { loadKeyPair("synthetic-alias") } returns null
        every { generateOrLoadKeyPair(any()) } throws AssertionError("Refresh must not create a replacement key")
        val failure = assertThrows(OAuthFailedException::class.java) {
            tokenRequest(tokenType = "DPoP")
        }
        assertEquals("invalid_grant", failure.tokenErrorResponse.error)
        assertNull(controller.operations.single().result)
        assertEquals(1, controller.operations.single().finishes)
        assertTrue(requests.isEmpty())
        verify(exactly = 1) { loadKeyPair("synthetic-alias") }
        verify(exactly = 0) { generateOrLoadKeyPair(any()) }
    }

    /**
     * Verifies one logical callback session, unchanged Attestation and fresh
     * DPoP headers across real SDK nonce retry.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenDpopNonceRetry_whenTransportRetries_thenSameSessionAndAttestationAreRetained() {
        mockkObject(DPoPKeyManager, DPoPNonceCache, DPoPProofBuilder)
        val boundKeyPair = mockk<KeyPair>(relaxed = true)
        every { aliasForCredentialsIdentifier(any()) } returns "synthetic-alias"
        every { loadKeyPair("synthetic-alias") } returns boundKeyPair
        every { generateOrLoadKeyPair(any()) } throws AssertionError("Refresh must reuse its bound key")
        every { getDPoPNonce(any(), any()) } returns "synthetic-nonce"
        every { storeDPoPNonce(any(), any(), any()) } just runs
        every { buildProof(any(), any(), any(), any(), any()) } returnsMany
            listOf("synthetic-first-header", "synthetic-retry-header")
        responseForRequest = { request ->
            if (requests.size == 1) {
                Response.Builder().request(request).protocol(HTTP_1_1).code(400).message("Nonce required")
                    .header("DPoP-Nonce", "synthetic-nonce")
                    .body("""{"error":"use_dpop_nonce"}""".toResponseBody("application/json".toMediaType())).build()
            } else successResponse(request)
        }
        tokenRequest(tokenType = "DPoP")
        assertEquals(1, controller.operations.size)
        assertEquals(2, controller.operations.single().requests.size)
        assertEquals(1, controller.operations.single().finishes)
        assertEquals(requests[0].url.queryParameter("attestation"), requests[1].url.queryParameter("attestation"))
        assertNotNull(requests[0].url.queryParameter("attestation"))
        assertEquals("synthetic-first-header", requests[0].header("DPoP"))
        assertEquals("synthetic-retry-header", requests[1].header("DPoP"))
        verify(exactly = 1) { loadKeyPair("synthetic-alias") }
        verify(exactly = 0) { generateOrLoadKeyPair(any()) }
        verify(exactly = 2) { buildProof("POST", any(), boundKeyPair, any(), null) }
        verify(exactly = 1) { provider.request(any()) }
    }

    /**
     * Builds a controlled successful OAuth response for the supplied request.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun successResponse(request: Request) = Response.Builder()
        .request(request).protocol(HTTP_1_1).code(200).message("OK")
        .body("""{"access_token":"synthetic-access","instance_url":"https://token.example","id":"https://token.example/id/org/user"}""".toResponseBody("application/json".toMediaType()))
        .build()

    /**
     * Invokes production token handling with controlled server, grant and
     * identity.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun tokenRequest(
        server: String = "https://token.example", grant: String = "refresh_token",
        tokenType: String = "Bearer",
    ): TokenEndpointResponse {
        val body = FormBody.Builder().add("grant_type", grant).add("client_id", "synthetic-client")
        if (grant == "refresh_token") body.add("refresh_token", "synthetic-refresh")
        else body.add("code", "synthetic-code").add("code_verifier", "synthetic-verifier")
        return makeTokenEndpointRequest(http, URI(server), body, manager, "owner-a", tokenType)
    }
}
