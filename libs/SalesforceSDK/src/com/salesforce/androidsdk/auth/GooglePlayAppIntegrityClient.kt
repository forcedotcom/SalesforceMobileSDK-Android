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
import com.salesforce.androidsdk.util.SalesforceSDKLogger.w
import kotlinx.coroutines.tasks.await
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/**
 * Prepares and reuses a Google Play App Integrity Token Provider and requests
 * Integrity Tokens. Construction starts asynchronous provider preparation.
 *
 * @param googleCloudProjectNumber The numeric Google Cloud project number for
 * provider preparation; not the string Google Cloud project ID.
 * @param integrityManager The Google Play App Integrity API manager.
 */
internal class GooglePlayAppIntegrityClient(
    private val googleCloudProjectNumber: Long,
    private val integrityManager: StandardIntegrityManager,
) {

    /** The prepared Google Play App Integrity Token Provider, if available. */
    @Volatile
    internal var integrityTokenProvider: StandardIntegrityTokenProvider? = null

    /** The latest Google Play App Integrity Token Provider preparation task. */
    private var integrityTokenProviderPreparation: Task<StandardIntegrityTokenProvider>? = null

    init {
        prepareIntegrityTokenProvider()
    }

    /**
     * Starts asynchronous Google Play App Integrity Token Provider preparation
     * for [googleCloudProjectNumber]. Caches the preparation task, stores the
     * provider on success and logs preparation failures.
     */
    @Synchronized
    @VisibleForTesting
    internal fun prepareIntegrityTokenProvider(): Task<StandardIntegrityTokenProvider> =
        GooglePlayAppIntegrityRequests.prepareProvider(
            integrityManager,
            PrepareIntegrityTokenRequest.builder()
                .setCloudProjectNumber(googleCloudProjectNumber)
                .build()
        ).addOnSuccessListener(
            ::onPrepareIntegrityTokenProviderSuccess
        ).addOnFailureListener(
            ::onPrepareIntegrityTokenProviderFailure
        ).also { integrityTokenProviderPreparation = it }

    /**
     * Returns pending or successful Google Play App Integrity Token Provider
     * preparation, starting another attempt when no task exists or it failed.
     */
    @Synchronized
    private fun getOrStartIntegrityTokenProviderPreparation(): Task<StandardIntegrityTokenProvider> {
        val preparation = integrityTokenProviderPreparation
        return if (preparation != null && (!preparation.isComplete || preparation.isSuccessful)) {
            preparation
        } else prepareIntegrityTokenProvider()
    }

    /** Stores the prepared Google Play App Integrity Token Provider. */
    @VisibleForTesting
    internal fun onPrepareIntegrityTokenProviderSuccess(tokenProvider: StandardIntegrityTokenProvider) {
        integrityTokenProvider = tokenProvider
    }

    /**
     * Logs the exception type and message from a Google Play App Integrity
     * Token Provider preparation failure.
     */
    @VisibleForTesting
    internal fun onPrepareIntegrityTokenProviderFailure(exception: Exception) {
        val details = "${exception.javaClass.simpleName}: ${exception.message.orEmpty()}"
        w(javaClass.name, "Failed to prepare Google Play App Integrity Token Provider ($details); appAttestationEnabled is unchanged")
    }

    /**
     * Requests a Google Play App Integrity Token using the SHA-256 hash of
     * [requestInput]. Reuses the cached Google Play App Integrity Token
     * Provider or pending preparation. Retries once with a newly prepared
     * Google Play App Integrity Token Provider on
     * INTEGRITY_TOKEN_PROVIDER_INVALID when
     * [canRetryOnInvalidTokenProvider] is true.
     *
     * Returns the unencoded Integrity Token, or null on other Token task
     * failures or an exhausted invalid-provider retry. Preparation failures
     * and synchronous Token request failures propagate.
     */
    suspend fun requestToken(
        requestInput: String,
        integrityTokenProvider: StandardIntegrityTokenProvider? = this.integrityTokenProvider,
        canRetryOnInvalidTokenProvider: Boolean = true,
    ): String? {
        val integrityTokenProviderResolved = integrityTokenProvider ?: getOrStartIntegrityTokenProviderPreparation().await()
        val requestHashBytes = MessageDigest.getInstance("SHA-256")
            .digest(requestInput.toByteArray(UTF_8))
        val requestHash = requestHashBytes.joinToString("") { "%02x".format(it) }
        val integrityTokenResponse = GooglePlayAppIntegrityRequests.requestToken(
            integrityTokenProviderResolved,
            StandardIntegrityTokenRequest.builder()
                .setRequestHash(requestHash)
                .build()
        )
        return runCatching {
            integrityTokenResponse.await()
            integrityTokenResponse.result.token()
        }.getOrElse { error ->
            if (canRetryOnInvalidTokenProvider && (error as? IntegrityServiceException)?.errorCode == INTEGRITY_TOKEN_PROVIDER_INVALID) {
                val refreshedProvider = prepareIntegrityTokenProvider().await()
                requestToken(
                    requestInput = requestInput,
                    integrityTokenProvider = refreshedProvider,
                    canRetryOnInvalidTokenProvider = false,
                )
            } else {
                null
            }
        }
    }

    /** Google Play App Integrity API manager construction. */
    internal companion object {

        /** Creates a standard Google Play App Integrity API manager. */
        fun createIntegrityManager(context: Context): StandardIntegrityManager = createStandard(context)
    }
}
