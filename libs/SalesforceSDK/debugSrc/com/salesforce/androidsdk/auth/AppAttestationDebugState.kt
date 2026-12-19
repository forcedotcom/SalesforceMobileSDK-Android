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

import com.salesforce.androidsdk.app.SalesforceSDKManager
import java.util.WeakHashMap

/**
 * Debug-only transaction reservations and initialization observations.
 *
 * This is for test purposes only and not intended for production use.
 */
internal object AppAttestationDebugState {

    /**
     * Reservations keyed by their live production transaction objects.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val reservations = WeakHashMap<AppAttestationTransaction, Any>()

    /**
     * Warm-up requests keyed by their live SDK manager instances.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val warmupRequests = WeakHashMap<SalesforceSDKManager, Boolean>()

    /**
     * Associates a non-null test reservation with a transaction.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized
    fun reserve(transaction: AppAttestationTransaction, reservation: Any?) {
        if (reservation != null) reservations[transaction] = reservation
    }

    /**
     * Returns a transaction's reservation, optionally consuming it once.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized
    fun reservation(transaction: AppAttestationTransaction, consume: Boolean = false) =
        if (consume) reservations.remove(transaction) else reservations[transaction]

    /**
     * Records that SDK initialization requested App Attestation warm-up.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized
    fun recordWarmupRequest(manager: SalesforceSDKManager) {
        warmupRequests[manager] = true
    }

    /**
     * Whether SDK initialization requested App Attestation warm-up.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Synchronized
    fun wasWarmupRequested(manager: SalesforceSDKManager) = warmupRequests[manager] == true
}

/**
 * The debug reservation associated with this App Attestation transaction.
 *
 * This is for test purposes only and not intended for production use.
 */
internal val AppAttestationTransaction.testReservation
    get() = AppAttestationDebugState.reservation(this)
