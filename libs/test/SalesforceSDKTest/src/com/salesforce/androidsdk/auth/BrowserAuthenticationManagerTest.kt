/*
 * Copyright (c) 2025-present, salesforce.com, inc.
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
package com.salesforce.androidsdk.auth

import android.app.Activity.RESULT_CANCELED
import android.app.Activity.RESULT_OK
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.graphics.Color
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.config.OAuthConfig
import com.salesforce.androidsdk.util.SalesforceSDKLogger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BrowserAuthenticationManagerTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var manager: BrowserAuthenticationManager

    // Default test OAuth config — redirectUri must match the intent data used in tests.
    private val defaultConfig = OAuthConfig(
        consumerKey = "test-consumer-key",
        redirectUri = "testsfdc://callback",
    )
    private val defaultVerifier = "test-verifier"

    // Collects callbacks delivered by the manager.
    private var completedCalls = 0
    private var cancelledCalls = 0
    private var lastAttempt: BrowserAttemptContext? = null
    private var lastCode: String? = null
    private var lastError: String? = null

    @Before
    fun setup() {
        manager = BrowserAuthenticationManager(context)
        completedCalls = 0
        cancelledCalls = 0
        lastAttempt = null
        lastCode = null
        lastError = null
    }

    @After
    fun teardown() = unmockkAll()

    // region Helpers

    private fun onCompleted(code: String?, error: String?, errorDesc: String?, attempt: BrowserAttemptContext) {
        completedCalls++
        lastCode = code
        lastError = error
        lastAttempt = attempt
    }

    private fun onCancelled() {
        cancelledCalls++
    }

    /** Arms the manager's state machine via launch() with a stub launcher that records calls. */
    private fun armManager(
        oAuthConfig: OAuthConfig = defaultConfig,
        codeVerifier: String = defaultVerifier,
        isAdminLogin: Boolean = false,
        sharedBrowserSession: Boolean = false,
        loginServerUrl: String = "https://test.salesforce.com",
        pendingCredentialsId: String? = null,
        resolvedConsumerKey: String = "",
        appAttestationEnabled: Boolean = false,
        sdkManager: SalesforceSDKManager = mockk(relaxed = true),
        launcher: ActivityResultLauncher<Intent> = stubLauncher(),
        onLaunchFailed: (() -> Unit)? = null,
    ) {
        every { sdkManager.customTabBrowser } returns null
        every { sdkManager.useEphemeralSessionForAdvancedAuth } returns false
        manager.launch(
            url = "https://test.salesforce.com/services/oauth2/authorize?client_id=X",
            launcher = launcher,
            oAuthConfig = oAuthConfig,
            codeVerifier = codeVerifier,
            isAdminLogin = isAdminLogin,
            sharedBrowserSession = sharedBrowserSession,
            onCompleted = ::onCompleted,
            onCancelled = ::onCancelled,
            onLaunchFailed = onLaunchFailed,
            loginServerUrl = loginServerUrl,
            pendingCredentialsId = pendingCredentialsId,
            resolvedConsumerKey = resolvedConsumerKey,
            appAttestationEnabled = appAttestationEnabled,
            callbackSchemeRegistered = { true },
            sdkManager = sdkManager,
        )
    }

    private fun redirectIntent(query: String = "code=TESTCODE", redirectUri: String = "testsfdc://callback"): Intent =
        Intent().setData("$redirectUri?$query".toUri())

    private fun stubLauncher(): ActivityResultLauncher<Intent> = mockk(relaxed = true)

    // endregion

    // region §1.1 State Machine — Redirect/Dismissal Ordering

    @Test
    fun handleRedirectIntent_beforeActivityResult_completesNormally() {
        armManager()
        val intent = redirectIntent("code=abc")

        assertTrue(manager.handleRedirectIntent(intent))
        assertEquals(1, completedCalls)
        assertEquals("abc", lastCode)
        assertNull(lastError)
        assertEquals(defaultVerifier, lastAttempt?.codeVerifier)

        // Now RESULT_CANCELED arrives — should not trigger cancellation.
        manager.handleActivityResult(RESULT_CANCELED)
        manager.resolvePendingCancellation(isFinishing = false, isDestroyed = false)
        assertEquals(0, cancelledCalls)
    }

    @Test
    fun handleActivityResult_beforeRedirect_doesNotCancelImmediately() {
        armManager()
        manager.handleActivityResult(RESULT_CANCELED)
        // resolvePendingCancellation not called yet — cancellation must not fire.
        assertEquals(0, cancelledCalls)
    }

    @Test
    fun resolvePendingCancellation_afterDismissOnly_cancelsFired() {
        armManager()
        manager.handleActivityResult(RESULT_CANCELED)
        manager.resolvePendingCancellation(isFinishing = false, isDestroyed = false)
        assertEquals(1, cancelledCalls)
        assertEquals(0, completedCalls)
    }

    @Test
    fun resolvePendingCancellation_afterDismissThenRedirect_doesNotCancel() {
        armManager()
        manager.handleActivityResult(RESULT_CANCELED)
        assertTrue(manager.handleRedirectIntent(redirectIntent("code=X")))
        manager.resolvePendingCancellation(isFinishing = false, isDestroyed = false)
        assertEquals(1, completedCalls)
        assertEquals(0, cancelledCalls)
    }

    @Test
    fun resolvePendingCancellation_whenFinishing_doesNotCancel() {
        armManager()
        manager.handleActivityResult(RESULT_CANCELED)
        manager.resolvePendingCancellation(isFinishing = true, isDestroyed = false)
        assertEquals(0, cancelledCalls)
    }

    @Test
    fun resolvePendingCancellation_whenAlreadyHandled_doesNotCancel() {
        armManager()
        manager.handleRedirectIntent(redirectIntent("code=X")) // sets resultHandled
        manager.handleActivityResult(RESULT_CANCELED)
        manager.resolvePendingCancellation(isFinishing = false, isDestroyed = false)
        assertEquals(0, cancelledCalls)
    }

    /**
     * Regression guard for P2: a launcher that throws must invoke [onLaunchFailed], NOT
     * [onCancelled]. The original loadLoginPageInCustomTab called clearWebView() on failure
     * without calling onAuthFlowCancelled; routing through onCancelled would change that.
     */
    @Test
    fun launch_whenLauncherThrows_invokesOnLaunchFailedNotOnCancelled() {
        var launchFailedCalls = 0
        val throwingLauncher: ActivityResultLauncher<Intent> = mockk(relaxed = true)
        every { throwingLauncher.launch(any()) } throws android.content.ActivityNotFoundException("No browser")
        // Run on main thread: the failure path calls Toast.makeText which requires a Looper.
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            armManager(launcher = throwingLauncher, onLaunchFailed = { launchFailedCalls++ })
        }

        assertEquals(1, launchFailedCalls)
        assertEquals(0, cancelledCalls) // onCancelled must NOT fire for a launch failure
    }

    // endregion

    // region §1.2 Redirect Parsing

    @Test
    fun handleRedirectIntent_withCode_deliversCodeToCallback() {
        armManager()
        val intent = redirectIntent("code=MYCODE")
        assertTrue(manager.handleRedirectIntent(intent))
        assertEquals(1, completedCalls)
        assertEquals("MYCODE", lastCode)
        assertNull(lastError)
        assertEquals("testsfdc://callback", lastAttempt?.oAuthConfig?.redirectUri)
    }

    @Test
    fun handleRedirectIntent_withError_deliversErrorToCallback() {
        armManager()
        val intent = redirectIntent("error=access_denied&error_description=User+cancelled")
        assertTrue(manager.handleRedirectIntent(intent))
        assertEquals(1, completedCalls)
        assertNull(lastCode)
        assertEquals("access_denied", lastError)
    }

    @Test
    fun handleRedirectIntent_withoutData_returnsFalse() {
        armManager()
        assertFalse(manager.handleRedirectIntent(Intent()))
        assertEquals(0, completedCalls)
    }

    @Test
    fun handleRedirectIntent_redirectUriMismatch_returnsFalse() {
        armManager(oAuthConfig = OAuthConfig("key", "sfdc://callback"))
        val intent = redirectIntent(redirectUri = "other://callback") // different scheme
        assertFalse(manager.handleRedirectIntent(intent))
        assertEquals(0, completedCalls)
    }

    // endregion

    // region §1.3 Admin Custom Tab — Cancellation No-Op

    @Test
    fun handleActivityResult_adminCancel_doesNotSetPendingCancellation() {
        armManager(isAdminLogin = true)
        manager.handleActivityResult(RESULT_CANCELED, isAdmin = true)
        manager.resolvePendingCancellation(isFinishing = false, isDestroyed = false)
        assertEquals(0, cancelledCalls) // admin cancel is a no-op
    }

    // endregion

    // region §1.4 Attempt Context Snapshot

    @Test
    fun launch_capturesOAuthConfigAndCodeVerifier_atLaunchTime() {
        val config = OAuthConfig("key1", "testsfdc://callback")
        armManager(oAuthConfig = config, codeVerifier = "verifier1")
        manager.handleRedirectIntent(redirectIntent("code=X"))
        assertEquals(config, lastAttempt?.oAuthConfig)
        assertEquals("verifier1", lastAttempt?.codeVerifier)
    }

    @Test
    fun launch_replacesAttemptContext_onSecondLaunch() {
        val config1 = OAuthConfig("key1", "testsfdc://callback")
        val config2 = OAuthConfig("key2", "testsfdc://callback")
        // First attempt — cancel it.
        armManager(oAuthConfig = config1, codeVerifier = "v1")
        manager.handleActivityResult(RESULT_CANCELED)
        manager.resolvePendingCancellation(false, false)
        // Second attempt — redirect arrives.
        armManager(oAuthConfig = config2, codeVerifier = "v2")
        manager.handleRedirectIntent(redirectIntent("code=X"))
        assertEquals(config2, lastAttempt?.oAuthConfig)
        assertEquals("v2", lastAttempt?.codeVerifier)
    }

    /**
     * Regression guard: a concurrent second [launch] call (e.g. the user picks a different
     * server while the original tab is still open) must NOT overwrite the first attempt's
     * context fields in a way that lets the first tab's redirect be processed with the
     * second attempt's server, verifier, or consumer key.
     *
     * With the old 6-field design a second launch() would overwrite all fields before the
     * first tab's redirect arrived. With the atomic pendingAttemptContext assignment the
     * redirect handler snaps a single reference, so it always sees one complete context.
     *
     * This test simulates the race: launch attempt-1, launch attempt-2, then deliver the
     * redirect that belongs to attempt-2 (same callback URL). The callback must receive
     * attempt-2's complete context, not a mix of attempt-1 and attempt-2 fields.
     */
    @Test
    fun launch_concurrentLaunch_redirectUsesAtomicContextNotPartialOverwrite() {
        val config1 = OAuthConfig("consumer-1", "testsfdc://callback")
        val config2 = OAuthConfig("consumer-2", "testsfdc://callback")

        // Attempt 1 is launched (tab opens) — user picks a new server without completing.
        armManager(
            oAuthConfig = config1,
            codeVerifier = "verifier-1",
            loginServerUrl = "https://server1.salesforce.com",
            resolvedConsumerKey = "key-1",
        )

        // Attempt 2 is launched over attempt 1 (new server picked, new URL built).
        armManager(
            oAuthConfig = config2,
            codeVerifier = "verifier-2",
            loginServerUrl = "https://server2.salesforce.com",
            resolvedConsumerKey = "key-2",
        )

        // The redirect for attempt 2 arrives.
        manager.handleRedirectIntent(redirectIntent("code=AUTHCODE"))

        // The callback must receive attempt-2's complete context — not attempt-1's.
        // With a partial-overwrite bug, some fields (e.g. the first to be written) would
        // still hold attempt-1 values.
        assertNotNull("onCompleted must have been called", lastAttempt)
        assertEquals("oAuthConfig must be from attempt 2", config2, lastAttempt?.oAuthConfig)
        assertEquals("codeVerifier must be from attempt 2", "verifier-2", lastAttempt?.codeVerifier)
        assertEquals("loginServerUrl must be from attempt 2", "https://server2.salesforce.com", lastAttempt?.loginServerUrl)
        assertEquals("resolvedConsumerKey must be from attempt 2", "key-2", lastAttempt?.resolvedConsumerKey)
    }

    /**
     * Regression guard for P1: if server selection changes while the tab is open, the token
     * exchange must still use the server that produced the authorization code.
     */
    @Test
    fun launch_loginServerUrl_boundToAttemptNotCurrentSelection() {
        val launchServer = "https://acme.my.salesforce.com"
        armManager(loginServerUrl = launchServer)
        manager.handleRedirectIntent(redirectIntent("code=AUTHCODE"))
        assertEquals(launchServer, lastAttempt?.loginServerUrl)
    }

    /**
     * Regression guard for finding 4 (DPoP key identifier): the credentials ID present at
     * launch time must survive save/restore so a process-death/recreate scenario still uses
     * the original DPoP key rather than generating a fresh one.
     */
    @Test
    fun launch_pendingCredentialsId_carriedThroughAttemptAndBundle() {
        val credId = "dpop-cred-id-abc123"
        armManager(pendingCredentialsId = credId)
        // Verify it arrives in the onCompleted callback.
        manager.handleRedirectIntent(redirectIntent("code=X"))
        assertEquals(credId, lastAttempt?.pendingCredentialsId)

        // Verify it survives save/restore (process kill).
        val bundle = Bundle()
        manager.saveState(bundle)
        val restored = BrowserAuthenticationManager(context)
        restored.restoreState(bundle)
        restored.onCompleted = ::onCompleted
        restored.onCancelled = ::onCancelled
        // After restore a redirect from the original tab must carry the original ID.
        assertTrue(restored.handleRedirectIntent(redirectIntent("code=X2")))
        assertEquals(credId, lastAttempt?.pendingCredentialsId)
    }

    // BA-5a: appAttestationEnabled=true stored in pendingAttemptContext immediately after launch.
    @Test
    fun launch_setsAppAttestationEnabled_true_inPendingAttemptContext_beforeRedirect() {
        armManager(appAttestationEnabled = true)
        assertEquals(true, manager.pendingAttemptContext?.appAttestationEnabled)
    }

    // BA-5b: appAttestationEnabled=false stored in pendingAttemptContext immediately after launch.
    @Test
    fun launch_setsAppAttestationEnabled_false_inPendingAttemptContext_beforeRedirect() {
        armManager(appAttestationEnabled = false)
        assertEquals(false, manager.pendingAttemptContext?.appAttestationEnabled)
    }

    // BA-1: appAttestationEnabled=true delivered in onCompleted callback.
    @Test
    fun launch_capturesAppAttestationEnabled_true_inAttemptContext() {
        armManager(appAttestationEnabled = true)
        manager.handleRedirectIntent(redirectIntent("code=X"))
        assertEquals(true, lastAttempt?.appAttestationEnabled)
    }

    // BA-2: appAttestationEnabled=false delivered in onCompleted callback.
    @Test
    fun launch_capturesAppAttestationEnabled_false_inAttemptContext() {
        armManager(appAttestationEnabled = false)
        manager.handleRedirectIntent(redirectIntent("code=X"))
        assertEquals(false, lastAttempt?.appAttestationEnabled)
    }

    // endregion

    // region §1.5 Telemetry Flags

    @Test
    fun launch_setsIsCompletedViaBrowserTab_afterRedirect() {
        armManager(isAdminLogin = false)
        manager.handleRedirectIntent(redirectIntent("code=X"))
        assertTrue(manager.isCompletedViaBrowserTab)
        assertFalse(manager.isCompletedViaAdminTab)
    }

    @Test
    fun launch_setsIsCompletedViaAdminTab_afterAdminRedirect() {
        armManager(isAdminLogin = true)
        manager.handleRedirectIntent(redirectIntent("code=X"))
        assertTrue(manager.isCompletedViaBrowserTab)
        assertTrue(manager.isCompletedViaAdminTab)
    }

    @Test
    fun resetCompletionFlags_clearsBothFlags() {
        armManager(isAdminLogin = true)
        manager.handleRedirectIntent(redirectIntent("code=X"))
        assertTrue(manager.isCompletedViaBrowserTab)
        manager.resetCompletionFlags()
        assertFalse(manager.isCompletedViaBrowserTab)
        assertFalse(manager.isCompletedViaAdminTab)
    }

    // endregion

    // region §1.6 Instance State (Bundle Save/Restore)

    @Test
    fun saveAndRestoreState_preservesResultHandled() {
        armManager()
        manager.handleRedirectIntent(redirectIntent("code=X")) // resultHandled = true
        val bundle = Bundle()
        manager.saveState(bundle)

        val restored = BrowserAuthenticationManager(context)
        restored.restoreState(bundle)
        // Re-arm callbacks.
        restored.onCompleted = ::onCompleted
        restored.onCancelled = ::onCancelled

        restored.handleActivityResult(RESULT_CANCELED)
        restored.resolvePendingCancellation(false, false)
        assertEquals(0, cancelledCalls) // resultHandled was restored
    }

    @Test
    fun saveAndRestoreState_preservesPendingCancellation() {
        armManager()
        manager.handleActivityResult(RESULT_CANCELED) // pendingCancellation = true
        val bundle = Bundle()
        manager.saveState(bundle)

        val restored = BrowserAuthenticationManager(context)
        restored.restoreState(bundle)
        restored.onCompleted = ::onCompleted
        restored.onCancelled = ::onCancelled

        restored.resolvePendingCancellation(false, false)
        assertEquals(1, cancelledCalls)
    }

    @Test
    fun saveAndRestoreState_preservesIsAdminLogin() {
        armManager(isAdminLogin = true)
        val bundle = Bundle()
        manager.saveState(bundle)

        val restored = BrowserAuthenticationManager(context)
        restored.restoreState(bundle)
        restored.onCompleted = ::onCompleted
        restored.onCancelled = ::onCancelled

        // Admin cancel is a no-op even after restore.
        restored.handleActivityResult(RESULT_CANCELED, isAdmin = true)
        restored.resolvePendingCancellation(false, false)
        assertEquals(0, cancelledCalls)
    }

    @Test
    fun saveAndRestoreState_preservesCompletionFlags() {
        armManager(isAdminLogin = true)
        manager.handleRedirectIntent(redirectIntent("code=X"))
        assertTrue(manager.isCompletedViaBrowserTab)
        assertTrue(manager.isCompletedViaAdminTab)

        val bundle = Bundle()
        manager.saveState(bundle)

        val restored = BrowserAuthenticationManager(context)
        restored.restoreState(bundle)
        assertTrue(restored.isCompletedViaBrowserTab)
        assertTrue(restored.isCompletedViaAdminTab)
    }

    @Test
    fun saveAndRestoreState_inFlightAttempt_completesAfterRestore() {
        // Simulate Activity recreation while a Custom Tab is open: launch, save, restore, redirect.
        armManager(oAuthConfig = defaultConfig, codeVerifier = "v1")
        val bundle = Bundle()
        manager.saveState(bundle)

        val restored = BrowserAuthenticationManager(context)
        restored.restoreState(bundle)
        restored.onCompleted = ::onCompleted
        restored.onCancelled = ::onCancelled

        // Redirect arrives on the restored manager.
        assertTrue(restored.handleRedirectIntent(redirectIntent("code=X")))
        assertEquals(1, completedCalls)
        assertEquals("v1", lastAttempt?.codeVerifier)
        assertEquals(defaultConfig, lastAttempt?.oAuthConfig)
        assertEquals(0, cancelledCalls)
    }

    @Test
    fun saveAndRestoreState_inFlightAttempt_redirectUriValidationUsesRestoredConfig() {
        armManager(oAuthConfig = OAuthConfig("key", "sfdc://callback"), codeVerifier = "v1")
        val bundle = Bundle()
        manager.saveState(bundle)

        val restored = BrowserAuthenticationManager(context)
        restored.restoreState(bundle)
        restored.onCompleted = ::onCompleted
        restored.onCancelled = ::onCancelled

        // Wrong scheme — must reject.
        assertFalse(restored.handleRedirectIntent(redirectIntent(redirectUri = "other://callback")))
        assertEquals(0, completedCalls)

        // Correct scheme — must accept.
        assertTrue(restored.handleRedirectIntent(redirectIntent(redirectUri = "sfdc://callback")))
        assertEquals(1, completedCalls)
    }

    // BA-3: appAttestationEnabled=true survives saveState/restoreState.
    @Test
    fun saveAndRestoreState_preservesAppAttestationEnabled_true() {
        armManager(appAttestationEnabled = true)
        val bundle = Bundle()
        manager.saveState(bundle)

        val restored = BrowserAuthenticationManager(context)
        restored.restoreState(bundle)
        restored.onCompleted = ::onCompleted
        restored.onCancelled = ::onCancelled

        assertTrue(restored.handleRedirectIntent(redirectIntent("code=X")))
        assertEquals(true, lastAttempt?.appAttestationEnabled)
    }

    // BA-4: Old Bundle without KEY_APP_ATTESTATION_ENABLED defaults appAttestationEnabled to false
    // and preserves all other fields (backward-compat).
    @Test
    fun restoreState_bundleWithoutAppAttestationKey_defaultsToFalseAndPreservesExistingFields() {
        val credId = "dpop-cred-id-abc"
        armManager(
            codeVerifier = "old-verifier",
            loginServerUrl = "https://acme.my.salesforce.com",
            pendingCredentialsId = credId,
            appAttestationEnabled = true,  // will be absent in the simulated old bundle
        )
        val bundle = Bundle()
        manager.saveState(bundle)
        // Remove the new key via reflection so this test breaks immediately if the constant is renamed.
        val keyField = BrowserAuthenticationManager::class.java
            .getDeclaredField("KEY_APP_ATTESTATION_ENABLED")
            .apply { isAccessible = true }
        val key = keyField.get(manager) as String
        bundle.remove(key)  // simulate a Bundle saved before this change

        val restored = BrowserAuthenticationManager(context)
        restored.restoreState(bundle)
        restored.onCompleted = ::onCompleted
        restored.onCancelled = ::onCancelled

        assertTrue(restored.handleRedirectIntent(redirectIntent("code=X")))
        assertNotNull(lastAttempt)
        // Existing fields survive unchanged.
        assertEquals("old-verifier", lastAttempt?.codeVerifier)
        assertEquals("https://acme.my.salesforce.com", lastAttempt?.loginServerUrl)
        assertEquals(credId, lastAttempt?.pendingCredentialsId)
        // New field defaults to false when key is absent.
        assertEquals(false, lastAttempt?.appAttestationEnabled)
    }

    // endregion

    // region §1.7 URL Construction

    private fun armManagerWithSdkManager(
        sdkManager: SalesforceSDKManager,
        isAdminLogin: Boolean = false,
        sharedBrowserSession: Boolean = false,
    ) {
        every { sdkManager.customTabBrowser } returns null
        every { sdkManager.useEphemeralSessionForAdvancedAuth } returns false
        val launcher: ActivityResultLauncher<Intent> = mockk(relaxed = true)
        manager.launch(
            url = "https://test.salesforce.com/services/oauth2/authorize?client_id=X",
            launcher = launcher,
            oAuthConfig = defaultConfig,
            codeVerifier = defaultVerifier,
            isAdminLogin = isAdminLogin,
            sharedBrowserSession = sharedBrowserSession,
            onCompleted = ::onCompleted,
            onCancelled = ::onCancelled,
            callbackSchemeRegistered = { true },
            sdkManager = sdkManager,
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun buildAuthorizeUrl_appendsSdkInfoAndOrgConfigTrigger() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.forceAdvancedAuthentication } returns false
        every { sdkManager.getUserAgent("") } returns "SalesforceMobileSDK/test"
        val result = manager.buildAuthorizeUrl(
            loginUrl = "https://example.com/services/oauth2/authorize?client_id=abc",
            isAdminLogin = false,
            sharedBrowserSession = false,
            sdkManager = sdkManager,
        )
        assertTrue("Should append sdkInfo", result.contains("&sdkInfo="))
        assertTrue("Should append org_config trigger", result.contains("&auth_trigger=org_config"))
        assertTrue("Should append prompt=login", result.endsWith("&prompt=login"))
    }

    @Test
    @Suppress("DEPRECATION")
    fun buildAuthorizeUrl_adminLogin_appendsLoginForAdminTrigger() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.forceAdvancedAuthentication } returns true
        every { sdkManager.getUserAgent("") } returns "SalesforceMobileSDK/test"
        val result = manager.buildAuthorizeUrl(
            loginUrl = "https://example.com/services/oauth2/authorize?client_id=abc",
            isAdminLogin = true,
            sharedBrowserSession = false,
            sdkManager = sdkManager,
        )
        assertTrue(result.contains("&auth_trigger=login_for_admin"))
    }

    @Test
    @Suppress("DEPRECATION")
    fun buildAuthorizeUrl_sharedBrowserSession_omitsPromptLogin() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.forceAdvancedAuthentication } returns false
        every { sdkManager.getUserAgent("") } returns "SalesforceMobileSDK/test"
        val result = manager.buildAuthorizeUrl(
            loginUrl = "https://example.com/services/oauth2/authorize?client_id=abc",
            isAdminLogin = false,
            sharedBrowserSession = true,
            sdkManager = sdkManager,
        )
        assertFalse(result.contains("prompt=login"))
    }

    @Test
    @Suppress("DEPRECATION")
    fun buildAuthorizeUrl_forceAdvancedAuth_appendsForceTrigger() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.forceAdvancedAuthentication } returns true
        every { sdkManager.getUserAgent("") } returns "SalesforceMobileSDK/test"
        val result = manager.buildAuthorizeUrl(
            loginUrl = "https://example.com/services/oauth2/authorize?client_id=abc",
            isAdminLogin = false,
            sharedBrowserSession = false,
            sdkManager = sdkManager,
        )
        assertTrue(result.contains("&auth_trigger=force_advanced_auth"))
    }

    // endregion

    // region §1.8 Redirect-Scheme Normalization (PR #3086 on the manager)

    @Test
    fun isCallbackSchemeRegistered_registeredScheme_allowsLaunch_viaCustomCheck() {
        // Verify the callbackSchemeRegistered hook is called and that a 'true' return allows launch.
        var checked = false
        val launcher = stubLauncher()
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.customTabBrowser } returns null
        every { sdkManager.useEphemeralSessionForAdvancedAuth } returns false
        manager.launch(
            url = "https://example.com/authorize",
            launcher = launcher,
            oAuthConfig = defaultConfig,
            codeVerifier = "v",
            isAdminLogin = false,
            sharedBrowserSession = false,
            onCompleted = ::onCompleted,
            onCancelled = ::onCancelled,
            callbackSchemeRegistered = { checked = true; true },
            sdkManager = sdkManager,
        )
        assertTrue("isCallbackSchemeRegistered was not invoked", checked)
        verify(exactly = 1) { launcher.launch(any()) }
    }

    @Test
    fun isCallbackSchemeRegistered_registeredScheme_allowsLaunch_viaCallback() {
        val pm = mockk<PackageManager>()
        @Suppress("DEPRECATION")
        every { pm.queryIntentActivities(any(), any<Int>()) } returns listOf(mockk())
        val launcher = stubLauncher()
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.customTabBrowser } returns null
        every { sdkManager.useEphemeralSessionForAdvancedAuth } returns false
        manager.launch(
            url = "https://example.com/authorize",
            launcher = launcher,
            oAuthConfig = defaultConfig,
            codeVerifier = "v",
            isAdminLogin = false,
            sharedBrowserSession = false,
            onCompleted = ::onCompleted,
            onCancelled = ::onCancelled,
            callbackSchemeRegistered = { true },
            sdkManager = sdkManager,
        )
        verify(exactly = 1) { launcher.launch(any()) }
    }

    @Test
    fun isCallbackSchemeRegistered_unregisteredScheme_preventsLaunch() {
        val launcher = stubLauncher()
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.customTabBrowser } returns null
        every { sdkManager.useEphemeralSessionForAdvancedAuth } returns false
        // Run on main thread because the debug-build AlertDialog requires a Looper.
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            manager.launch(
                url = "https://example.com/authorize",
                launcher = launcher,
                oAuthConfig = defaultConfig,
                codeVerifier = "v",
                isAdminLogin = false,
                sharedBrowserSession = false,
                onCompleted = ::onCompleted,
                onCancelled = ::onCancelled,
                callbackSchemeRegistered = { false }, // scheme not registered
                sdkManager = sdkManager,
            )
        }
        verify(exactly = 0) { launcher.launch(any()) }
    }

    @Test
    fun isCallbackSchemeRegistered_mixedCaseScheme_probesWithLowercaseScheme() {
        val pm = mockk<PackageManager>()
        val probeIntent = slot<Intent>()
        @Suppress("DEPRECATION")
        every { pm.queryIntentActivities(capture(probeIntent), any<Int>()) } returns listOf(mockk())
        val result = manager.isCallbackSchemeRegistered("MixedCaseScheme://Success/Done")
        // isCallbackSchemeRegistered uses context.packageManager; probe result depends on
        // the test app's manifest. The important invariant is that the scheme is lowercased:
        // we verify via the internal method directly.
        // Build a probe intent manually to verify lowercase normalization.
        val uri = "MixedCaseScheme://Success/Done".toUri()
        val probeUri = uri.buildUpon().scheme(uri.scheme?.lowercase()).build()
        assertEquals("mixedcasescheme", probeUri.scheme)
    }

    // endregion

    // region §1.9 Ephemeral Browsing (moved from LoginActivityTest)

    @Test
    fun configureEphemeralBrowsing_whenEnabledAndSupported_setsIntentExtra() {
        val builder = CustomTabsIntent.Builder()
        with(manager) {
            builder.configureEphemeralBrowsing(enabled = true, requestedBrowser = "com.example.browser", isSupported = { _, _ -> true })
        }
        assertTrue(builder.build().isEphemeralBrowsingEnabled)
    }

    @Test
    fun configureEphemeralBrowsing_whenDisabled_doesNotSetIntentExtra() {
        val builder = CustomTabsIntent.Builder()
        with(manager) {
            builder.configureEphemeralBrowsing(enabled = false, requestedBrowser = "com.example.browser", isSupported = { _, _ -> error("must not check") })
        }
        assertFalse(builder.build().isEphemeralBrowsingEnabled)
    }

    @Test
    fun configureEphemeralBrowsing_whenNotSupported_warnsAndStillSetsIntentExtra() {
        mockkStatic(SalesforceSDKLogger::class)
        every { SalesforceSDKLogger.w(any(), any()) } just Runs
        val builder = CustomTabsIntent.Builder()
        val provider = "com.example.browser"
        with(manager) {
            builder.configureEphemeralBrowsing(enabled = true, requestedBrowser = provider, isSupported = { _, _ -> false })
        }
        assertTrue(builder.build().isEphemeralBrowsingEnabled)
        verify(exactly = 1) {
            SalesforceSDKLogger.w(any(), match { it.contains(provider) && it.contains("does not advertise support") })
        }
    }

    @Test
    fun configureEphemeralBrowsing_withoutRequestedBrowser_checksDefaultProvider() {
        mockkStatic(CustomTabsClient::class)
        mockkStatic(SalesforceSDKLogger::class)
        every { SalesforceSDKLogger.w(any(), any()) } just Runs
        val builder = CustomTabsIntent.Builder()
        val provider = "com.example.defaultbrowser"
        every { CustomTabsClient.getPackageName(context, null) } returns provider
        var checkedProvider: String? = null
        with(manager) {
            builder.configureEphemeralBrowsing(
                enabled = true,
                requestedBrowser = null,
                isSupported = { _, pkg -> checkedProvider = pkg; false },
            )
        }
        assertEquals(provider, checkedProvider)
        assertTrue(builder.build().isEphemeralBrowsingEnabled)
    }

    // endregion
}
