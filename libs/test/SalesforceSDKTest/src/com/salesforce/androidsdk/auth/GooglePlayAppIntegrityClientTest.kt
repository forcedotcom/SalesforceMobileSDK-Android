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
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks.forResult
import com.google.android.play.core.integrity.StandardIntegrityManager
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityToken
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenProvider
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercises Google Play App Integrity independently of Salesforce encoding.
 *
 * This is for test purposes only and not intended for production use.
 */
@RunWith(AndroidJUnit4::class)
class GooglePlayAppIntegrityClientTest {

    /**
     * Verifies warm-up starts at construction, pending preparation is reused,
     * UTF-8 input is hashed and the raw Integrity Token is returned unchanged.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenPendingPreparation_whenRequested_thenHashAndRawTokenArePreserved() = runTest {
        val preparation = TaskCompletionSource<StandardIntegrityTokenProvider>()
        val capturedRequest = slot<StandardIntegrityTokenRequest>()
        val token = mockk<StandardIntegrityToken> {
            every { token() } returns "synthetic/raw+token=="
        }
        val provider = mockk<StandardIntegrityTokenProvider> {
            every { request(capture(capturedRequest)) } returns forResult(token)
        }
        val manager = mockk<StandardIntegrityManager> {
            every { prepareIntegrityToken(any()) } returns preparation.task
        }
        val client = GooglePlayAppIntegrityClient(123456789, manager)
        verify(exactly = 1) { manager.prepareIntegrityToken(any()) }
        val result = async(start = UNDISPATCHED) {
            client.requestToken("Synthetic Challenge é")
        }
        assertFalse(result.isCompleted)
        preparation.setResult(provider)
        assertEquals("synthetic/raw+token==", result.await())
        assertEquals("562883286f27e9491b42f727ff7042bb90e3f4544c6a8037d6c9bc85cc476c8c", capturedRequest.captured.requestHash())
        verify(exactly = 1) { manager.prepareIntegrityToken(any()) }
        verify(exactly = 1) { provider.request(any()) }
    }

    /**
     * Verifies synchronous Google Play App Integrity Token request failures
     * propagate without being converted to an unavailable Token result.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenSynchronousTokenRequestFailure_whenRequested_thenFailurePropagates() {
        val failure = IllegalStateException("Synthetic synchronous Token request failure")
        val provider = mockk<StandardIntegrityTokenProvider> {
            every { request(any()) } throws failure
        }
        val manager = mockk<StandardIntegrityManager> {
            every { prepareIntegrityToken(any()) } returns forResult(provider)
        }
        val client = GooglePlayAppIntegrityClient(123456789, manager)
        val actual = assertThrows(IllegalStateException::class.java) {
            runBlocking { client.requestToken("Synthetic Challenge") }
        }
        assertSame(failure, actual)
        verify(exactly = 1) { manager.prepareIntegrityToken(any()) }
        verify(exactly = 1) { provider.request(any()) }
    }
}
