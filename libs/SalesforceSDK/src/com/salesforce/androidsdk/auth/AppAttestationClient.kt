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
import androidx.annotation.VisibleForTesting
import com.google.android.gms.tasks.Task
import com.google.android.play.core.integrity.IntegrityManagerFactory.createStandard
import com.google.android.play.core.integrity.IntegrityServiceException
import com.google.android.play.core.integrity.StandardIntegrityManager
import com.google.android.play.core.integrity.StandardIntegrityManager.PrepareIntegrityTokenRequest
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenProvider
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenRequest
import com.google.android.play.core.integrity.model.StandardIntegrityErrorCode.INTEGRITY_TOKEN_PROVIDER_INVALID
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.INTEGRITY_TASK_CALLBACK_RECEIVED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.INTEGRITY_TOKEN_REQUESTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.PROVIDER_PREPARATION_REQUESTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestCurrentOperation
import com.salesforce.androidsdk.config.LoginServerManager.WELCOME_LOGIN_URL
import com.salesforce.androidsdk.config.LoginServerManager.isPoolServer
import com.salesforce.androidsdk.rest.AppAttestationChallengeApiClient
import com.salesforce.androidsdk.rest.RestClient
import com.salesforce.androidsdk.util.SalesforceSDKLogger.w
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.Base64

/**
 * Provides the Salesforce External Client App (ECA) remote access consumer key.
 * This is typically sourced from the boot configuration.
 *
 * This interface is not intended for public use outside of Salesforce Mobile
 * SDK.
 */
fun interface RemoteAccessConsumerKeyProvider {
    /**
     * Returns the current remote access consumer key or null if not available.
     * @param loginServer The login server
     * @return The remote access consumer key or null if not available
     */
    suspend fun getRemoteConsumerKey(loginServer: String): String?
}

/**
 * App attestation features supporting the Salesforce App Attestation External
 * Client App (ECA) Plugin, the Salesforce App Attestation ECA Plug-In challenge
 * API, Google Play Integrity API and integration of app attestation with
 * Salesforce Authentication.
 *
 * This class is not intended for public use outside of Salesforce Mobile SDK.
 *
 * TODO: Make this class internal once Java support is removed. ECJ20260421
 *
 * @param deviceId The device id, usually provided by the Salesforce SDK Manager
 * @param googleCloudProjectId The Google Cloud Project ID used with Google Play
 * Integrity API
 * @param integrityManager The Google Play App Integrity API Integrity Manager.
 * This parameter is intended for testing purposes only. Defaults to a new
 * instance
 * @param remoteAccessConsumerKeyProvider Provides the Salesforce ECA remote
 * access consumer key, usually sourced from the boot config
 * @param restClient The REST client, usually provided by the Salesforce SDK
 * Manager's unauthenticated REST client
 */
class AppAttestationClient(
    context: Context,
    @property:VisibleForTesting
    internal val deviceId: String,
    @property:VisibleForTesting
    internal val googleCloudProjectId: Long,
    @property:VisibleForTesting
    internal val integrityManager: StandardIntegrityManager = createStandard(context),
    @property:VisibleForTesting
    internal val remoteAccessConsumerKeyProvider: RemoteAccessConsumerKeyProvider,
    @property:VisibleForTesting
    internal val restClient: RestClient,
) {

    /**
     * The Salesforce App Attestation ECA Plug-In challenge API host or null to
     * disable Salesforce App Attestation.
     */
    @Volatile
    internal var apiHostName: String? = null

    /** The Google Play Integrity API Token Provider */
    @Volatile
    @VisibleForTesting
    internal var integrityTokenProvider: StandardIntegrityTokenProvider? = null

    /** The latest Google Play Integrity Token Provider preparation task. */
    private var integrityTokenProviderPreparation: Task<StandardIntegrityTokenProvider>? = null

    init {
        prepareIntegrityTokenProvider()
    }

    /**
     * Starts asynchronous Google Play Integrity Token Provider preparation for
     * [googleCloudProjectId]. Returns a task that completes with the Google
     * Play Integrity Token Provider or a preparation exception.
     *
     * Stores the Google Play Integrity Token Provider on success and logs
     * preparation failures.
     */
    @Synchronized
    @VisibleForTesting
    internal fun prepareIntegrityTokenProvider(): Task<StandardIntegrityTokenProvider> {
        // Test support: observe Integrity Token Provider preparation.
        val testOperation = appAttestationTestCurrentOperation()
        testOperation?.onEvent(PROVIDER_PREPARATION_REQUESTED)
        return integrityManager.prepareIntegrityToken(
            PrepareIntegrityTokenRequest.builder()
                .setCloudProjectNumber(googleCloudProjectId)
                .build(),
        ).addOnSuccessListener { provider ->
            testOperation?.onEvent(INTEGRITY_TASK_CALLBACK_RECEIVED)
            onPrepareIntegrityTokenProviderSuccess(provider)
        }.addOnFailureListener { error ->
            testOperation?.onEvent(INTEGRITY_TASK_CALLBACK_RECEIVED)
            onPrepareIntegrityTokenProviderFailure(error)
        }.also { integrityTokenProviderPreparation = it }
    }

    /**
     * Returns pending or successful Google Play Integrity Token Provider
     * preparation, starting another attempt when no task exists or it failed.
     */
    @Synchronized
    private fun getOrStartIntegrityTokenProviderPreparation(): Task<StandardIntegrityTokenProvider> {
        val preparation = integrityTokenProviderPreparation
        return if (preparation != null && (!preparation.isComplete || preparation.isSuccessful)) {
            preparation
        } else prepareIntegrityTokenProvider()
    }

    /**
     * A success callback used by [prepareIntegrityTokenProvider].
     * @param tokenProvider The Google Play API Integrity Token Provider
     */
    @VisibleForTesting
    internal fun onPrepareIntegrityTokenProviderSuccess(tokenProvider: StandardIntegrityTokenProvider) {
        integrityTokenProvider = tokenProvider
    }

    /**
     * Logs the exception type and message from a Google Play Integrity Token
     * Provider preparation failure.
     *
     * @param exception The Google Play Integrity Token Provider preparation
     * exception.
     */
    @VisibleForTesting
    internal fun onPrepareIntegrityTokenProviderFailure(exception: Exception) {
        val details = "${exception.javaClass.simpleName}: ${exception.message.orEmpty()}"
        w(javaClass.name, "Failed to prepare Google Play Integrity Token Provider ($details); appAttestationEnabled is unchanged")
    }

    /**
     * Creates a Salesforce App Attestation External Client App (ECA) Plug-In
     * "attestation" parameter from [appAttestationChallenge]. Uses the SHA-256
     * hash of the Salesforce App Attestation ECA Plug-In challenge in a Google
     * Play Integrity Token request and Base64-encodes the returned Token.
     *
     * This method is not intended for public use outside of Salesforce Mobile
     * SDK.
     *
     * TODO: Make this Kotlin-internal once it is no longer referenced by Java. ECJ20260420
     *
     * @param appAttestationChallenge The Salesforce App Attestation ECA Plug-In
     * challenge to use
     * @param integrityTokenProvider The Google Play App Integrity API Integrity
     * Token Provider.  This parameter is intended for testing purposes only
     * @param canRetryOnInvalidTokenProvider When true (the default), a single
     * inline retry with a freshly prepared Integrity Token Provider is allowed
     * if the request fails with [INTEGRITY_TOKEN_PROVIDER_INVALID].  The
     * recursive retry call sets this false to guarantee at most one retry
     * and prevent unbounded recursion on the caller thread
     * @return The "attestation" value usable in Salesforce OAuth authorization
     * and token refresh requests or null if the value cannot be created
     */
    suspend fun createAppAttestation(
        appAttestationChallenge: String,
        integrityTokenProvider: StandardIntegrityTokenProvider? = this.integrityTokenProvider,
        canRetryOnInvalidTokenProvider: Boolean = true,
    ): String? {
        // Guard to ensure the Google Play Integrity API Integrity Provider was asynchronously resolved or do so synchronously now.
        val integrityTokenProviderResolved = integrityTokenProvider ?: getOrStartIntegrityTokenProviderPreparation().await()

        // Hash the Salesforce App Attestation ECA Plug-In challenge.
        val salesforceAppAttestationChallengeHashByteArray = MessageDigest.getInstance("SHA-256")
            .digest(appAttestationChallenge.toByteArray(UTF_8))
        val salesforceAppAttestationChallengeHashHexString = salesforceAppAttestationChallengeHashByteArray.joinToString("") { "%02x".format(it) }

        // Test support: observe Google Play Integrity Token requests.
        val testOperation = appAttestationTestCurrentOperation()
        testOperation?.onEvent(INTEGRITY_TOKEN_REQUESTED)

        // Request the Google Play Integrity Token.
        val integrityTokenResponse = integrityTokenProviderResolved.request(
            StandardIntegrityTokenRequest.builder()
                .setRequestHash(salesforceAppAttestationChallengeHashHexString)
                .build()
        )

        // Test support: observe completion with the captured callbacks.
        if (testOperation != null) {
            integrityTokenResponse.addOnCompleteListener { testOperation.onEvent(INTEGRITY_TASK_CALLBACK_RECEIVED) }
        }

        /*
         * Wait for the Google Play Integrity API response and return the
         * Base64-encoded Salesforce OAuth authorization attestation parameter
         * JSON. This may block the calling thread if the Google Play Integrity
         * API introduces latency, though latency is expected to minimal as the
         * API will have been prepared earlier in most scenarios.
         */
        return runCatching {
            integrityTokenResponse.await()

            // When the Google Play Integrity API response is received, return the Base64-encoded Salesforce OAuth authorization attestation parameter JSON.
            OAuthAuthorizationAttestation(
                attestationId = deviceId,
                attestationData = Base64.getEncoder().encodeToString(
                    integrityTokenResponse.getResult().token().encodeToByteArray()
                )
            ).toBase64String()
        }.getOrElse { e ->
            // If the Google Play Integrity API failed due to the Integrity Token Provider being expired, re-prepare it once for an inline retry.
            // The retry call passes canRetryOnInvalidTokenProvider = false to cap retries at one attempt and prevent unbounded recursion on the caller thread if the freshly prepared provider also reports INTEGRITY_TOKEN_PROVIDER_INVALID.
            if (canRetryOnInvalidTokenProvider && (e as? IntegrityServiceException)?.errorCode == INTEGRITY_TOKEN_PROVIDER_INVALID) {
                val refreshedProvider = prepareIntegrityTokenProvider().await()
                createAppAttestation(
                    appAttestationChallenge = appAttestationChallenge,
                    integrityTokenProvider = refreshedProvider,
                    canRetryOnInvalidTokenProvider = false,
                )
            } else {
                null
            }
        }
    }

    /**
     * A blocking Java-callable wrapper for [createAppAttestation]
     *
     * This method is not intended for public use outside of Salesforce Mobile
     * SDK.
     *
     * TODO: Remove method when no longer referenced by Java. ECJ20260420
     * @param appAttestationChallenge The Salesforce App Attestation ECA Plug-In
     * challenge to use
     */
    fun createAppAttestationBlocking(appAttestationChallenge: String) = runBlocking {
        createAppAttestation(appAttestationChallenge)
    }

    /**
     * Fetches a new Salesforce App Attestation ECA Plug-In challenge.
     *
     * @return The Salesforce App Attestation ECA Plug-In challenge, or null if
     * App Attestation is disabled (apiHostName is null) or the remote access
     * consumer key is unavailable
     * @throws java.io.IOException if the network request fails
     * @throws org.json.JSONException if the response cannot be parsed
     */
    internal suspend fun fetchMobileAppAttestationChallenge(): String? {

        /*
         * Create the Salesforce App Attestation ECA Plug-In challenge API
         * client and fetch a new challenge.
         */
        val apiHost = apiHostName ?: return null
        val appAttestationChallengeApiClient = AppAttestationChallengeApiClient(
            apiHostName = apiHost,
            restClient = restClient
        )
        return appAttestationChallengeApiClient.fetchChallenge(
            attestationId = deviceId,
            remoteConsumerKey = remoteAccessConsumerKeyProvider.getRemoteConsumerKey(apiHost) ?: return null
        )
    }

    /**
     * Synchronously fetches a Salesforce App Attestation ECA Plug-In challenge
     * using [server]'s hostname and the OAuth [clientId]. Returns null when the
     * server is ineligible for App Attestation or the OAuth client ID is absent
     * or blank.
     */
    internal fun fetchChallengeForTokenBlocking(server: URI, clientId: String?): String? {
        if (!isOAuthTokenServerEligibleForAppAttestation(server) || clientId.isNullOrBlank()) return null
        return AppAttestationChallengeApiClient(server.host, restClient).fetchChallenge(deviceId, clientId)
    }

    /**
     * Fetches a Salesforce App Attestation ECA Plug-In challenge for [server]
     * using its configured OAuth client ID. Returns null for an ineligible
     * server or unavailable client ID. JWT-bearer token forms do not carry a
     * client_id field.
     */
    internal fun fetchChallengeForJwtBearerBlocking(server: URI): String? = runBlocking {
        if (!isOAuthTokenServerEligibleForAppAttestation(server)) return@runBlocking null
        val clientId = remoteAccessConsumerKeyProvider.getRemoteConsumerKey(server.toString())
        fetchChallengeForTokenBlocking(server, clientId)
    }

    /**
     * OAuth token endpoint eligibility rules for App Attestation.
     *
     * This object is not intended for public use outside of Salesforce Mobile
     * SDK.
     */
    internal companion object {

        /**
         * Whether [server] is an HTTPS endpoint with a hostname outside the
         * Salesforce login-pool and Welcome servers.
         *
         * This method is not intended for public use outside of Salesforce
         * Mobile SDK.
         */
        fun isOAuthTokenServerEligibleForAppAttestation(server: URI): Boolean {
            val host = server.host ?: return false
            val origin = "https://${host.lowercase()}"
            return server.scheme.equals("https", ignoreCase = true) &&
                !isPoolServer(origin) &&
                host.lowercase() != URI(WELCOME_LOGIN_URL).host
        }
    }

    /**
     * Fetches a new Salesforce App Attestation ECA Plug-In challenge.
     *
     * This method is not intended for public use outside of Salesforce Mobile
     * SDK.
     *
     * @return The Salesforce App Attestation ECA Plug-In challenge, or null if
     * the Salesforce App Attestation API hostname or OAuth client ID is
     * unavailable.
     * @throws java.io.IOException if the network request fails
     * @throws org.json.JSONException if the response cannot be parsed
     */
    fun fetchMobileAppAttestationChallengeBlocking(): String? = runBlocking {
        fetchMobileAppAttestationChallenge()
    }
}

/**
 * A Salesforce OAuth 2.0 authorization "attestation" parameter.
 * @param attestationId The attestation id used to request the Salesforce App
 * Attestation ECA Plug-In challenge.  This is intended to be the Salesforce
 * Mobile SDK device id
 * @param attestationData The token provided by the Google Play Integrity API
 */
@Serializable
internal data class OAuthAuthorizationAttestation(
    val attestationId: String,
    val attestationData: String,
) {

    /**
     * Returns a Base64-encoded JSON representation of this object.
     *
     * Note: Standard Base64 alphabet with padding is used by design. The
     * Salesforce App Attestation server-side contract requires the
     * standard (not URL-safe) Base64 encoding with padding, and the value
     * is consumed as-is without URI percent-encoding at the token endpoint
     * (see OAuth2.makeTokenEndpointRequest). This has been verified
     * end-to-end; do not switch to Base64.getUrlEncoder() or strip padding.
     */
    fun toBase64String(): String? = Base64.getEncoder().encodeToString(Json.encodeToString(serializer(), this).encodeToByteArray())
}

