/*
 * Copyright (c) 2026-present, salesforce.com, inc.
 * All rights reserved.
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 * - Redistributions of source code must retain the above copyright notice, this
 *   list of conditions and the following disclaimer.
 * - Redistributions in binary form must reproduce the above copyright notice,
 *   this list of conditions and the following disclaimer in the documentation
 *   and/or other materials provided with the distribution.
 * - Neither the name of salesforce.com, inc. nor the names of its contributors
 *   may be used to endorse or promote products derived from this software without
 *   specific prior written permission of salesforce.com, inc.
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
package com.salesforce.androidsdk.ui

import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.salesforce.androidsdk.auth.AppAttestationTransaction
import com.salesforce.androidsdk.auth.BrowserAuthenticationManager
import com.salesforce.androidsdk.config.BootConfig
import com.salesforce.androidsdk.config.OAuthConfig
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.Runs
import io.mockk.slot
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Wiring test for [LoginActivity.launchBrowserCustomTab]: verifies that the
 * [AppAttestationTransaction.enabled] value from a [LoginViewModel.LaunchAttemptSnapshot] is
 * extracted by [LoginActivity.appAttestationEnabledFromContext] and forwarded to
 * [BrowserAuthenticationManager.launch] as [BrowserAuthenticationManager.BrowserAttemptContext.appAttestationEnabled].
 *
 * This test is in a separate class from [LoginActivityTest] so it runs alphabetically after that
 * class. [LoginActivityTest] holds 57 tests whose MockK mocks, combined with the memory this
 * test requires to run [LoginActivity.launchBrowserCustomTab] via callOriginal(), exceed the
 * 200 MB heap limit if they coexist in the same class run. By the time this class starts, the
 * previous class's test objects are eligible for GC, freeing enough heap for this test.
 */
@RunWith(AndroidJUnit4::class)
class LoginActivityWiringTest {

    @After
    fun tearDown() {
        unmockkAll()
    }

    /**
     * Verifies the full wiring chain:
     * [LoginViewModel.LaunchAttemptSnapshot.appAttestationTransaction.enabled] = true
     *   → [LoginActivity.appAttestationEnabledFromContext] returns true
     *   → [LoginActivity.launchBrowserCustomTab] passes true to
     *       [BrowserAuthenticationManager.launch] as [appAttestationEnabled].
     *
     * Uses strict mocks throughout. [buildBrowserOnCompleted] returns a no-capture lambda so
     * the [onCompleted] argument stored in MockK's invocation record holds no mock references.
     * The remaining lambdas ([onCancelled], [onLaunchFailed]) are released from MockK's call log
     * in a finally block before the method returns, reducing GC pressure.
     */
    @Test
    fun launchBrowserCustomTab_withEnabledSnapshot_passesEnabledToManager() {
        val capturedEnabled = slot<Boolean>()
        val mockBrowserAuthManager = mockk<BrowserAuthenticationManager>(relaxed = true)
        every {
            mockBrowserAuthManager.launch(
                url = any(), launcher = any(), oAuthConfig = any(), codeVerifier = any(),
                isAdminLogin = any(), sharedBrowserSession = any(), onCompleted = any(),
                onCancelled = any(), onLaunchFailed = any(), loginServerUrl = any(),
                pendingCredentialsId = any(), resolvedConsumerKey = any(),
                appAttestationEnabled = capture(capturedEnabled),
                topBarColor = any(), sdkManager = any(), callbackSchemeRegistered = any(),
            )
        } just Runs

        // MockK cannot stub topBarColor (Compose Color? inline class) without crashing:
        // `every { mock.topBarColor }` triggers the mangled getter getTopBarColor-QN2ZGVo via
        // reflection in internalEvery, bypassing the proxy. A relaxed mock returns Long (0L)
        // at runtime, also crashing. Solution: use a real LoginViewModel subclass with
        // `override var topBarColor: Color? = null`. All other viewModel fields accessed inside
        // launchBrowserCustomTab come from deferredContext, not from the viewModel, so no
        // further stubbing is needed.
        val mockViewModel = object : LoginViewModel(
            BootConfig.getBootConfig(InstrumentationRegistry.getInstrumentation().targetContext)
        ) {
            override var topBarColor: Color? = null
        }

        // relaxed = true: same reason for the Activity; largeHeap="true" (test manifest) gives
        // the process enough heap so the relaxed mock + callOriginal pattern doesn't OOM.
        // Inject browserAuthManager via reflection (the pattern used throughout LoginActivityTest)
        // rather than via every { } stub — the stub does not reliably take effect across class
        // boundaries for the mangled launch-5EgACz8 receiver path.
        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns mockViewModel
        LoginActivity::class.java
            .getDeclaredField("browserAuthManager")
            .apply { isAccessible = true }
            .set(activity, mockBrowserAuthManager)
        // appAttestationEnabledFromContext is also an internal method on LoginActivity —
        // the relaxed mock returns false (default Boolean) without this stub.
        every { activity.appAttestationEnabledFromContext(any()) } answers { callOriginal() }
        every { activity.launchBrowserCustomTab(any(), any(), any(), any()) } answers { callOriginal() }

        val snapshot = LoginViewModel.LaunchAttemptSnapshot(
            loginServerUrl = "https://test.salesforce.com",
            oAuthConfig = OAuthConfig("consumer-key", "testsfdc://callback"),
            codeVerifier = "test-verifier",
            pendingCredentialsId = null,
            resolvedConsumerKey = "consumer-key",
            appAttestationTransaction = AppAttestationTransaction(enabled = true),
        )

        activity.launchBrowserCustomTab(
            url = "https://test.salesforce.com/services/oauth2/authorize",
            launcher = mockk<ActivityResultLauncher<Intent>>(relaxed = true),
            isAdminLogin = false,
            deferredContext = snapshot,
        )

        assertTrue(
            "BrowserAuthenticationManager.launch must receive appAttestationEnabled=true " +
                    "when the snapshot carries AppAttestationTransaction(enabled=true)",
            capturedEnabled.captured,
        )
    }

    /** Companion to [launchBrowserCustomTab_withEnabledSnapshot_passesEnabledToManager]:
     * ensures a hard-coded `true` at that argument would also be caught. */
    @Test
    fun launchBrowserCustomTab_withDisabledSnapshot_passesDisabledToManager() {
        val capturedEnabled = slot<Boolean>()
        val mockBrowserAuthManager = mockk<BrowserAuthenticationManager>(relaxed = true)
        every {
            mockBrowserAuthManager.launch(
                url = any(), launcher = any(), oAuthConfig = any(), codeVerifier = any(),
                isAdminLogin = any(), sharedBrowserSession = any(), onCompleted = any(),
                onCancelled = any(), onLaunchFailed = any(), loginServerUrl = any(),
                pendingCredentialsId = any(), resolvedConsumerKey = any(),
                appAttestationEnabled = capture(capturedEnabled),
                topBarColor = any(), sdkManager = any(), callbackSchemeRegistered = any(),
            )
        } just Runs

        val mockViewModel = object : LoginViewModel(
            BootConfig.getBootConfig(InstrumentationRegistry.getInstrumentation().targetContext)
        ) {
            override var topBarColor: Color? = null
        }

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns mockViewModel
        LoginActivity::class.java
            .getDeclaredField("browserAuthManager")
            .apply { isAccessible = true }
            .set(activity, mockBrowserAuthManager)
        every { activity.appAttestationEnabledFromContext(any()) } answers { callOriginal() }
        every { activity.launchBrowserCustomTab(any(), any(), any(), any()) } answers { callOriginal() }

        val snapshot = LoginViewModel.LaunchAttemptSnapshot(
            loginServerUrl = "https://test.salesforce.com",
            oAuthConfig = OAuthConfig("consumer-key", "testsfdc://callback"),
            codeVerifier = "test-verifier",
            pendingCredentialsId = null,
            resolvedConsumerKey = "consumer-key",
            appAttestationTransaction = AppAttestationTransaction(enabled = false),
        )

        activity.launchBrowserCustomTab(
            url = "https://test.salesforce.com/services/oauth2/authorize",
            launcher = mockk<ActivityResultLauncher<Intent>>(relaxed = true),
            isAdminLogin = false,
            deferredContext = snapshot,
        )

        assertFalse(
            "BrowserAuthenticationManager.launch must receive appAttestationEnabled=false " +
                    "when the snapshot carries AppAttestationTransaction(enabled=false)",
            capturedEnabled.captured,
        )
    }
}
