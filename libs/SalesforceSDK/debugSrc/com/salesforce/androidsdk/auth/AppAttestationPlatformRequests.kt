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

import com.google.android.gms.tasks.Task
import com.google.android.play.core.integrity.StandardIntegrityManager
import com.google.android.play.core.integrity.StandardIntegrityManager.PrepareIntegrityTokenRequest
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityToken
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenProvider
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenRequest
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.CHALLENGE_REQUESTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.INTEGRITY_TASK_CALLBACK_RECEIVED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.INTEGRITY_TOKEN_REQUESTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Event.PROVIDER_PREPARATION_REQUESTED
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestCurrentOperation
import com.salesforce.androidsdk.rest.RestClient
import com.salesforce.androidsdk.rest.RestRequest
import com.salesforce.androidsdk.rest.RestResponse

/** Executes Google Play Integrity and Salesforce Challenge API requests. */
internal object AppAttestationPlatformRequests {

    /** Starts Google Play Integrity Token Provider preparation. */
    fun prepareProvider(
        manager: StandardIntegrityManager,
        request: PrepareIntegrityTokenRequest,
    ): Task<StandardIntegrityTokenProvider> {
        val operation = appAttestationTestCurrentOperation()
        operation?.onEvent(PROVIDER_PREPARATION_REQUESTED)
        val task = manager.prepareIntegrityToken(request)
        if (operation != null) {
            task.addOnSuccessListener {
                operation.onEvent(INTEGRITY_TASK_CALLBACK_RECEIVED)
            }.addOnFailureListener {
                operation.onEvent(INTEGRITY_TASK_CALLBACK_RECEIVED)
            }
        }
        return task
    }

    /**
     * Requests a Google Play Integrity Token with the supplied request hash.
     */
    fun requestToken(
        provider: StandardIntegrityTokenProvider,
        request: StandardIntegrityTokenRequest,
    ): Task<StandardIntegrityToken> {
        val operation = appAttestationTestCurrentOperation()
        operation?.onEvent(INTEGRITY_TOKEN_REQUESTED)
        return provider.request(request).also { task ->
            if (operation != null) {
                task.addOnCompleteListener {
                    operation.onEvent(INTEGRITY_TASK_CALLBACK_RECEIVED)
                }
            }
        }
    }

    /** Sends a Salesforce App Attestation ECA Plug-In challenge request. */
    fun sendChallenge(client: RestClient, request: RestRequest): RestResponse {
        appAttestationTestCurrentOperation()?.onEvent(CHALLENGE_REQUESTED)
        return client.sendSync(request)
    }
}
