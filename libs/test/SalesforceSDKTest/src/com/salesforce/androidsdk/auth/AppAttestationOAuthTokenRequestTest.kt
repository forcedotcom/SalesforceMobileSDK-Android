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

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.auth.AppAttestationContext.captureAppAttestationTransaction
import com.salesforce.androidsdk.auth.AppAttestationContext.withAppAttestationTransaction
import com.salesforce.androidsdk.auth.OAuth2.OAuthFailedException
import com.salesforce.androidsdk.auth.OAuth2.getTokenRequestParameter
import com.salesforce.androidsdk.auth.OAuth2.makeTokenEndpointRequest
import com.salesforce.androidsdk.auth.OAuth2.swapJWTForTokens
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol.HTTP_1_1
import okhttp3.Request
import okhttp3.Response.Builder
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI

/**
 * Exercises ordinary token exchange with controlled generation and transport.
 *
 * This is for test purposes only and not intended for production use.
 */
@RunWith(AndroidJUnit4::class)
class AppAttestationOAuthTokenRequestTest {

    /**
     * OAuth requests captured before socket-free responses are returned.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val requests = mutableListOf<Request>()

    /**
     * The controlled App Attestation client.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var client: AppAttestationClient

    /**
     * The controlled SDK manager and runtime enablement setting.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var manager: SalesforceSDKManager

    /**
     * Whether controlled OAuth transport returns a successful Token response.
     *
     * This is for test purposes only and not intended for production use.
     */
    private var successfulTokenResponse = false

    /**
     * HTTP access returning controlled OAuth responses without a socket.
     *
     * This is for test purposes only and not intended for production use.
     */
    private lateinit var http: HttpAccess

    /**
     * Installs controlled client and transport dependencies.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Before fun setUp() {
        client = mockk {
            every { fetchChallengeForTokenBlocking(any(), "synthetic-client") } returns "synthetic-challenge"
            every { fetchChallengeForJwtBearerBlocking(URI("https://token.example")) } returns "synthetic-challenge"
            every { createAppAttestationBlocking("synthetic-challenge") } returns "synthetic-attestation"
        }
        manager = mockk(relaxed = true) {
            every { appAttestationEnabled } returns true
            every { appAttestationClient } returns client
            every { deviceId } returns "synthetic-device"
        }
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            val body = if (successfulTokenResponse) {
                """{"access_token":"synthetic-access","instance_url":"https://token.example","id":"https://token.example/id/org/user"}"""
            } else {
                """{"error":"invalid_grant","error_description":"synthetic"}"""
            }
            Builder().request(chain.request()).protocol(HTTP_1_1)
                .code(if (successfulTokenResponse) 200 else 400)
                .message("Controlled OAuth response")
                .body(body.toResponseBody())
                .build()
        }.build()
        http = object : HttpAccess(null, null) {

            /**
             * Returns socket-free OAuth transport.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun getOkHttpClient() = transport
        }
    }

    /**
     * Restores replaced SDK singleton mocks.
     *
     * This is for test purposes only and not intended for production use.
     */
    @After fun tearDown() { unmockkAll() }

    /**
     * Verifies OAuth parameter lookup preserves the last duplicate value,
     * including an empty value, and returns null for an absent parameter.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenRepeatedAndMissingFormFields_whenRead_thenLastValuesArePreserved() {
        val body = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", "first-client")
            .add("grant_type", "refresh_token")
            .add("client_id", "")
            .build()
        assertEquals("refresh_token", getTokenRequestParameter(body, "grant_type"))
        assertEquals("", getTokenRequestParameter(body, "client_id"))
        assertNull(getTokenRequestParameter(body, "scope"))
        assertEquals(4, body.size)
    }

    /**
     * Verifies successful ordinary OAuth preserves the parsed Token and its
     * credentials identifier while App Attestation is disabled.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenSuccessfulOAuth_whenAttestationDisabled_thenTokenAndCredentialsAreRetained() {
        every { manager.appAttestationEnabled } returns false
        successfulTokenResponse = true
        val token = makeTokenEndpointRequest(
            http, URI("https://token.example"),
            FormBody.Builder().add("grant_type", "refresh_token"),
            manager, "synthetic-owner",
        )
        assertEquals("synthetic-access", token.authToken)
        assertEquals("synthetic-owner", token.credentialsIdentifier)
        assertNull(requests.single().url.queryParameter("attestation"))
        verify(exactly = 0) { manager.appAttestationClient }
    }

    /**
     * Verifies disabled App Attestation bypasses generation before OAuth error
     * parsing.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenDisabledAttestation_whenRefreshing_thenGenerationIsBypassed() {
        every { manager.appAttestationEnabled } returns false
        val failure = tokenRequest("refresh_token")
        assertEquals("invalid_grant", failure.tokenErrorResponse.error)
        assertNull(requests.single().url.queryParameter("attestation"))
        verify(exactly = 0) { manager.appAttestationClient }
    }

    /**
     * Verifies enabled requests retain App Attestation and their original form.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenEnabledAttestation_whenRefreshing_thenValueAndFormAreRetained() {
        tokenRequest("refresh_token")
        val request = requests.single()
        assertEquals("synthetic-attestation", request.url.queryParameter("attestation"))
        val form = request.body as FormBody
        assertEquals(listOf("grant_type", "client_id"), (0 until form.size).map(form::name))
        verify(exactly = 1) { client.createAppAttestationBlocking("synthetic-challenge") }
    }

    /**
     * Verifies code exchange honors captured enablement after the live flag
     * changes.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenCapturedDisabledTransaction_whenEnabled_thenExchangeStillBypasses() {
        every { manager.appAttestationEnabled } returns false
        val transaction = captureAppAttestationTransaction(manager)
        every { manager.appAttestationEnabled } returns true
        withAppAttestationTransaction(transaction) { tokenRequest("authorization_code") }
        assertFalse(transaction.enabled)
        assertNull(requests.single().url.queryParameter("attestation"))
        verify(exactly = 0) { manager.appAttestationClient }
    }

    /**
     * Verifies JWT exchange retains its configured-client generation path and
     * its original assertion-only form.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenJwtWithoutClientField_whenEnabled_thenConfiguredClientPathRuns() {
        mockkObject(SalesforceSDKManager.Companion)
        every { SalesforceSDKManager.getInstance() } returns manager
        assertThrows(OAuthFailedException::class.java) {
            swapJWTForTokens(http, URI("https://token.example"), "synthetic-assertion")
        }
        assertTrue(requests.single().url.queryParameter("attestation") != null)
        val form = requests.single().body as FormBody
        assertEquals(listOf("grant_type", "assertion"), (0 until form.size).map(form::name))
        verify(exactly = 1) { client.fetchChallengeForJwtBearerBlocking(URI("https://token.example")) }
    }

    /**
     * Calls the ordinary SDK token endpoint entry with a controlled grant.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun tokenRequest(grant: String): OAuthFailedException =
        assertThrows(OAuthFailedException::class.java) {
            makeTokenEndpointRequest(http, URI("https://token.example"),
                FormBody.Builder().add("grant_type", grant).add("client_id", "synthetic-client"),
                manager, "synthetic-owner", "Bearer")
        }
}
