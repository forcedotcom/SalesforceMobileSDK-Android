/*
 * Copyright (c) 2025-present, salesforce.com, inc.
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

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.core.net.toUri
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.Observer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.salesforce.androidsdk.R.string.oauth_display_type
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_NATIVE
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_USER_AGENT_HYBRID
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.auth.dpop.DPoPKeyManager
import com.salesforce.androidsdk.auth.dpop.DPoPProofBuilder
import com.salesforce.androidsdk.config.BootConfig
import com.salesforce.androidsdk.config.LoginServerManager.LoginServer
import com.salesforce.androidsdk.config.LoginServerManager.WELCOME_LOGIN_URL
import com.salesforce.androidsdk.config.OAuthConfig
import com.salesforce.androidsdk.security.BiometricAuthenticationManager
import com.salesforce.androidsdk.security.SalesforceKeyGenerator.getSHA256Hash
import com.salesforce.androidsdk.ui.LoginActivity
import com.salesforce.androidsdk.ui.LoginActivity.Companion.ABOUT_BLANK
import com.salesforce.androidsdk.ui.LoginViewModel
import com.salesforce.androidsdk.util.SalesforceSDKLogger
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.Runs
import io.mockk.just
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.Unconfined
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol.HTTP_1_1
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI
import java.net.URLEncoder

private const val FAKE_SERVER_URL = "shouldMatchNothing.salesforce.com"

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class LoginViewModelTest {
    @get:Rule
    val instantExecutorRule: InstantTaskExecutorRule = InstantTaskExecutorRule()

    private val testDispatcher = StandardTestDispatcher()
    private val context = InstrumentationRegistry.getInstrumentation().context
    private val bootConfig = BootConfig.getBootConfig(context)
    private lateinit var viewModel: LoginViewModel
    private var originalBrowserLoginEnabled = false

    /**
     * The force-browser preference restored after each URL-selection test.
     *
     * This is for test purposes only and not intended for production use.
     */
    private var originalForceAdvancedAuthentication = false
    private var originalUseDPoP = false
    private val pendingServerObserver = Observer<String> {
        // This completes the validation of the pending login server usually performed by the
        // login activity before setting selected server.
        viewModel.selectedServer.value = it
    }
    private val noOpObserver = Observer<String?> { }

    @Before
    @Suppress("DEPRECATION") // Pins the legacy force-browser preference for URL tests.
    fun setup() {
        Dispatchers.setMain(testDispatcher)

        /*
         * Keep URL tests in the WebView unless a case selects browser login.
         * Pin the force-browser preference too, so authentication configuration
         * cannot re-enable browser routing after isBrowserLoginEnabled is set.
         */
        val sdkManager = SalesforceSDKManager.getInstance()
        originalBrowserLoginEnabled = sdkManager.isBrowserLoginEnabled
        originalForceAdvancedAuthentication = sdkManager.forceAdvancedAuthentication
        sdkManager.forceAdvancedAuthentication = false
        sdkManager.isBrowserLoginEnabled = false

        // SDK 14.0 also defaults useDPoP to true, which appends a dpop_jkt param to the authorization
        // URL.  The general URL-shape assertions below build their expected URLs without dpop_jkt, so
        // pin the flag off for the default VM.  The dedicated dpop_jkt tests use a mock manager with an
        // explicit useDPoP value and are unaffected by this.
        originalUseDPoP = sdkManager.useDPoP
        sdkManager.useDPoP = false

        viewModel = LoginViewModel(
            bootConfig = bootConfig,
            backgroundContext = testDispatcher,
        )

        // This is required for the LiveData to actually update during the test
        // because it isn't actually being observed since there is no lifecycle.
        viewModel.pendingServer.observeForever(pendingServerObserver)
        viewModel.selectedServer.observeForever(noOpObserver)
        viewModel.loginUrl.observeForever(noOpObserver)

        testDispatcher.scheduler.advanceUntilIdle()
    }

    @After
    @Suppress("DEPRECATION") // Restores the legacy force-browser preference.
    fun teardown() {
        viewModel.pendingServer.removeObserver(pendingServerObserver)
        viewModel.selectedServer.removeObserver(noOpObserver)
        viewModel.loginUrl.removeObserver(noOpObserver)
        viewModel.browserCustomTabUrl.removeObserver(noOpObserver)
        SalesforceSDKManager.getInstance().loginServerManager.reset()
        SalesforceSDKManager.getInstance().debugOverrideAppConfig = null
        SalesforceSDKManager.getInstance().forceAdvancedAuthentication = originalForceAdvancedAuthentication
        SalesforceSDKManager.getInstance().isBrowserLoginEnabled = originalBrowserLoginEnabled
        SalesforceSDKManager.getInstance().useDPoP = originalUseDPoP
        Dispatchers.resetMain()
    }

    // Google's recommended naming scheme for view model test is "thingUnderTest_TriggerOfTest_ResultOfTest"
    @Test
    fun selectedServer_UpdatesOn_loginServerManagerChange() {
        val loginServerManager = SalesforceSDKManager.getInstance().loginServerManager
        assertEquals(loginServerManager.selectedLoginServer.url, viewModel.selectedServer.value)
        assertNotEquals(FAKE_SERVER_URL, viewModel.selectedServer.value)

        loginServerManager.addCustomLoginServer("fake", FAKE_SERVER_URL)
        assertEquals(FAKE_SERVER_URL, viewModel.selectedServer.value)
    }

    @Test
    fun defaultTitleText_Init_HasExpectedDefault() {
        val regex = "https://login.salesforce.com".toRegex()
        assertTrue(regex.matches(viewModel.defaultTitleText))
    }

    @Test
    fun defaultTitleText_UpdatesOn_LoginUrlIsAboutBlank() {
        viewModel.loginUrl.value = ABOUT_BLANK
        assertEquals("", viewModel.defaultTitleText)
    }

    @Test
    fun defaultTitle_UpdatesOn_loginUrlIsCustom() {
        val customLoginUrl = "https://www.example.com"

        SalesforceSDKManager.getInstance().loginServerManager.setSelectedLoginServer(
            LoginServer(
                "Example",
                customLoginUrl,
                true
            )
        )

        assertEquals(customLoginUrl, viewModel.defaultTitleText)
    }

    @Test
    fun loginUrl_UpdatesOn_selectedServerChange() {
        // Wait for initial values to be set
        assertNotNull(viewModel.selectedServer.value)
        assertNotNull(viewModel.loginUrl.value)

        assertNotEquals(FAKE_SERVER_URL, viewModel.selectedServer.value)
        assertTrue(viewModel.loginUrl.value!!.startsWith(viewModel.selectedServer.value!!))
        assertFalse(viewModel.loginUrl.value!!.contains(FAKE_SERVER_URL))

        viewModel.selectedServer.value = FAKE_SERVER_URL
        testDispatcher.scheduler.advanceUntilIdle()

        assertNotNull(viewModel.loginUrl.value)
        // LoginUrlSource prepends https:// to scheme-less servers before URL generation.
        assertTrue(viewModel.loginUrl.value!!.startsWith("https://$FAKE_SERVER_URL"))
    }

    // region Login for Admin (browserCustomTabUrl) Tests

    @Test
    fun browserCustomTabUrl_IsPopulated_AfterAuthorizationUrlGeneration() {
        // Observe so the MediatorLiveData actually propagates in the test environment.
        viewModel.browserCustomTabUrl.observeForever(noOpObserver)

        val browserCustomTabUrl = viewModel.browserCustomTabUrl.value
        assertNotNull("browserCustomTabUrl should be populated for the admin flow", browserCustomTabUrl)
        assertTrue(
            "browserCustomTabUrl should start with the selected server",
            browserCustomTabUrl!!.startsWith(viewModel.selectedServer.value!!)
        )
        assertTrue(
            "browserCustomTabUrl should point at the OAuth authorize endpoint",
            browserCustomTabUrl.contains("/services/oauth2/authorize")
        )
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated forceAdvancedAuthentication and useWebServerAuthentication flags.
    fun browserCustomTabUrl_UsesWebServerFlow_EvenWhenUserAgentFlowIsActive() {
        viewModel.browserCustomTabUrl.observeForever(noOpObserver)
        viewModel.loginUrl.observeForever(noOpObserver)

        val sdkManager = SalesforceSDKManager.getInstance()
        val originalForceAdvancedAuth = sdkManager.forceAdvancedAuthentication
        val originalBrowserLoginEnabled = sdkManager.isBrowserLoginEnabled
        try {
            // This test validates the User Agent flow WebView modality, which only exists when
            // advanced authentication is NOT forced.  With the force flag on (the default) browser
            // login is enabled, so useWebServerFlow() would be true and the WebView itself would use
            // the Web Server flow — leaving no "User Agent flow active" scenario to validate.  Pin
            // both the flag and the browser-login gate off so the assertion is deterministic
            // regardless of state left on the shared singleton by earlier tests.
            sdkManager.forceAdvancedAuthentication = false
            sdkManager.isBrowserLoginEnabled = false
            // Force User Agent flow for the WebView.
            sdkManager.useWebServerAuthentication = false

            viewModel.reloadWebView()
            testDispatcher.scheduler.advanceUntilIdle()

            val browserCustomTabUrl = viewModel.browserCustomTabUrl.value
            val loginUrl = viewModel.loginUrl.value
            assertNotNull("browserCustomTabUrl should always be generated", browserCustomTabUrl)
            assertNotNull("loginUrl should be generated", loginUrl)
            assertFalse( browserCustomTabUrl == loginUrl)

            // browserCustomTabUrl is the Web Server Flow URL, so it must carry a PKCE code challenge
            // and request a 'code' response type (this is what the admin custom tab needs to complete
            // via the onNewIntent -> completeAdvAuthFlow path).
            assertTrue(
                "browserCustomTabUrl should use response_type=code. URL: $browserCustomTabUrl",
                browserCustomTabUrl!!.contains("response_type=code")
            )
            assertTrue(
                "browserCustomTabUrl should include a PKCE code_challenge. URL: $browserCustomTabUrl",
                browserCustomTabUrl.contains("code_challenge=")
            )

            // In User Agent mode the WebView URL differs from the browser tab URL: it must not be
            // the Web Server Flow (i.e., no response_type=code). The exact response_type depends on
            // whether hybrid authentication is enabled (`token` vs `hybrid_token`), which is not
            // relevant to the admin-flow contract we're validating here.
            assertFalse(
                "loginUrl should NOT use response_type=code when User Agent flow is active. URL: $loginUrl",
                loginUrl!!.contains("response_type=code")
            )
        } finally {
            sdkManager.useWebServerAuthentication = true
            sdkManager.isBrowserLoginEnabled = originalBrowserLoginEnabled
            sdkManager.forceAdvancedAuthentication = originalForceAdvancedAuth
        }
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated forceAdvancedAuthentication and useWebServerAuthentication flags.
    fun browserCustomTabUrl_UsesWebServerFlow_WhenForceFlagOnAndWebServerAuthDisabled() {
        viewModel.browserCustomTabUrl.observeForever(noOpObserver)
        viewModel.loginUrl.observeForever(noOpObserver)

        val originalForceAdvancedAuth = SalesforceSDKManager.getInstance().forceAdvancedAuthentication
        try {
            // Security invariant: even when the force-advanced-authentication flag is on AND the
            // app has opted out of the Web Server flow for the WebView, the browser custom tab
            // (advanced authentication) must always use the Web Server flow (response_type=code +
            // PKCE) and never the User Agent flow (response_type=token).
            SalesforceSDKManager.getInstance().forceAdvancedAuthentication = true
            SalesforceSDKManager.getInstance().useWebServerAuthentication = false

            viewModel.reloadWebView()
            testDispatcher.scheduler.advanceUntilIdle()

            val browserCustomTabUrl = viewModel.browserCustomTabUrl.value
            assertNotNull("browserCustomTabUrl should always be generated", browserCustomTabUrl)

            assertTrue(
                "browserCustomTabUrl should use response_type=code. URL: $browserCustomTabUrl",
                browserCustomTabUrl!!.contains("response_type=code")
            )
            assertTrue(
                "browserCustomTabUrl should include a PKCE code_challenge. URL: $browserCustomTabUrl",
                browserCustomTabUrl.contains("code_challenge=")
            )
            assertFalse(
                "browserCustomTabUrl must never use the User Agent flow (response_type=token). URL: $browserCustomTabUrl",
                browserCustomTabUrl.contains("response_type=token")
            )
        } finally {
            SalesforceSDKManager.getInstance().useWebServerAuthentication = true
            SalesforceSDKManager.getInstance().forceAdvancedAuthentication = originalForceAdvancedAuth
        }
    }

    @Test
    fun browserCustomTabUrl_UpdatesOn_selectedServerChange() {
        viewModel.browserCustomTabUrl.observeForever(noOpObserver)

        val initialUrl = viewModel.browserCustomTabUrl.value
        assertNotNull(initialUrl)
        assertFalse(
            "Initial browserCustomTabUrl should not reference the fake server",
            initialUrl!!.contains(FAKE_SERVER_URL)
        )

        viewModel.selectedServer.value = FAKE_SERVER_URL
        testDispatcher.scheduler.advanceUntilIdle()

        val updatedUrl = viewModel.browserCustomTabUrl.value
        assertNotNull(updatedUrl)
        assertFalse(initialUrl == updatedUrl)
        // LoginUrlSource prepends https:// to scheme-less servers before URL generation.
        assertTrue(
            "browserCustomTabUrl should start with the new server after selectedServer change",
            updatedUrl!!.startsWith("https://$FAKE_SERVER_URL")
        )
    }

    /**
     * Regression guard: the consumer key passed to `onBrowserCustomTabReady` must be the same
     * value used in `OAuth2.getAuthorizationUrl` — not a re-read that could pick up a concurrent
     * `clientId` change. Injects the mutation inside the stub so it fires deterministically during
     * URL generation, before the callback.
     */
    @Test
    @Suppress("DEPRECATION")
    fun generateAuthorizationUrl_consumerKeyPassedThroughCallback_notReReadAtCallbackTime() {
        val originalKey = bootConfig.remoteAccessConsumerKey + "_original"
        val changedKey  = bootConfig.remoteAccessConsumerKey + "_changed"
        viewModel.clientId = originalKey  // override so consumerKey != bootConfig value

        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns true
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null

        val capturedConsumerKeyInUrl = slot<String>()
        val capturedCallbackConsumerKeys = mutableListOf<String>()
        viewModel.onBrowserCustomTabReady = { _, snapshot -> capturedCallbackConsumerKeys.add(snapshot.resolvedConsumerKey) }

        mockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        try {
            every {
                com.salesforce.androidsdk.auth.OAuth2.getAuthorizationUrl(
                    any(), any(), any(), capture(capturedConsumerKeyInUrl), any(), any(), any(), any(), any(), any()
                )
            } answers {
                // Inject clientId change here — simulates a concurrent mutation that occurs
                // after the coroutine captured the key but before the callback fires.
                viewModel.clientId = changedKey
                callOriginal()
            }

            runBlocking { viewModel.generateAuthorizationUrl("test.salesforce.com", sdkManagerMock) }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
            viewModel.clientId = bootConfig.remoteAccessConsumerKey  // restore
        }

        // getAuthorizationUrl must have received the original key.
        assertTrue("capturedConsumerKeyInUrl was not set", capturedConsumerKeyInUrl.isCaptured)
        assertEquals(originalKey, capturedConsumerKeyInUrl.captured)

        // The callback must also carry the original key, not the mutated one.
        // If the implementation re-reads viewModel.consumerKey at callback time, it would
        // return changedKey (since the mutation fired inside getAuthorizationUrl).
        assertEquals(1, capturedCallbackConsumerKeys.size)
        assertEquals(
            "onBrowserCustomTabReady must carry the key used to build the URL, not a later re-read",
            originalKey,
            capturedCallbackConsumerKeys.single(),
        )
    }

    /**
     * Regression: URL and snapshot must be built from the same request-local config even if the
     * live [LoginViewModel.oAuthConfig] is overwritten (overlapping generation) mid-generation.
     */
    @Test
    fun generateAuthorizationUrl_urlAndSnapshotAgree_whenLiveConfigChangesDuringGeneration() {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns true
        every { sdkManagerMock.debugOverrideAppConfig } returns null
        val resolved = OAuthConfig("resolved-key", "resolved://cb")
        coEvery { sdkManagerMock.resolveOAuthConfigForLoginServer(any()) } returns resolved

        val urls = mutableListOf<String>()
        val snapshots = mutableListOf<LoginViewModel.LaunchAttemptSnapshot>()
        viewModel.onBrowserCustomTabReady = { u, snap -> urls.add(u); snapshots.add(snap) }

        // Overlapping generation overwrites the live config while this one is mid-flight.
        every { sdkManagerMock.useDPoP } answers {
            viewModel.oAuthConfig = OAuthConfig("other-key", "other://cb")
            false
        }

        runBlocking { viewModel.generateAuthorizationUrl("test.salesforce.com", sdkManagerMock) }

        val url = java.net.URLDecoder.decode(urls.single(), "UTF-8")
        val snap = snapshots.single()
        assertEquals(resolved, snap.oAuthConfig)
        assertEquals("resolved-key", snap.resolvedConsumerKey)
        assertTrue("URL must carry the snapshot redirect_uri", url.contains("redirect_uri=resolved://cb"))
        assertTrue("URL must carry the snapshot client_id", url.contains("client_id=resolved-key"))
        assertTrue(!url.contains("other"))
    }

    @Test
    fun generateAuthorizationUrl_InvokesOnBrowserCustomTabReady_WhenBrowserLoginEnabled() {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns true
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null

        val capturedUrls = mutableListOf<String>()
        viewModel.onBrowserCustomTabReady = { url, _ -> capturedUrls.add(url) }

        runBlocking { viewModel.generateAuthorizationUrl("test.salesforce.com", sdkManagerMock) }

        assertEquals(1, capturedUrls.size)
        assertEquals(viewModel.browserCustomTabUrl.value, capturedUrls.single())
    }

    @Test
    fun generateAuthorizationUrl_KeepsWebViewBlank_WhenBrowserLoginEnabled() {
        // In the Custom Tab (Advanced Authentication) path the WebView is never the login surface,
        // so loginUrl is left blank — otherwise the authorization URL briefly loads in the WebView
        // (flashing its host in the action bar) behind the launching Custom Tab and lingers behind
        // the server picker when the Custom Tab is cancelled.  The real authorization URL is still
        // delivered to the Custom Tab via browserCustomTabUrl.
        viewModel.loginUrl.observeForever(noOpObserver)
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns true
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null

        runBlocking { viewModel.generateAuthorizationUrl("test.salesforce.com", sdkManagerMock) }

        assertEquals(ABOUT_BLANK, viewModel.loginUrl.value)
        // The Custom Tab receives the real authorization URL.
        assertTrue(viewModel.browserCustomTabUrl.value!!.contains("/services/oauth2/authorize"))
    }

    @Test
    fun generateAuthorizationUrl_LoadsUrlInWebView_WhenBrowserLoginDisabled() {
        // The WebView login path (no Custom Tab) loads the real authorization URL in the WebView.
        viewModel.loginUrl.observeForever(noOpObserver)
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null

        runBlocking { viewModel.generateAuthorizationUrl("test.salesforce.com", sdkManagerMock) }

        assertNotEquals(ABOUT_BLANK, viewModel.loginUrl.value)
        assertTrue(viewModel.loginUrl.value!!.contains("/services/oauth2/authorize"))
    }

    @Test
    fun generateAuthorizationUrl_InvokesOnBrowserCustomTabReady_WhenSingleServerCustomTabActivity() {
        val vm = object : LoginViewModel(bootConfig) {
            override val singleServerCustomTabActivity = true
        }

        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        // Explicitly NOT browser-login-enabled — singleServerCustomTabActivity alone must trigger.
        every { sdkManagerMock.isBrowserLoginEnabled } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null

        val capturedUrls = mutableListOf<String>()
        vm.onBrowserCustomTabReady = { url, _ -> capturedUrls.add(url) }

        runBlocking { vm.generateAuthorizationUrl("test.salesforce.com", sdkManagerMock) }

        assertEquals(1, capturedUrls.size)
    }

    @Test
    fun generateAuthorizationUrl_DoesNotInvokeOnBrowserCustomTabReady_ByDefault() {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null

        val capturedUrls = mutableListOf<String>()
        viewModel.onBrowserCustomTabReady = { url, _ -> capturedUrls.add(url) }

        runBlocking { viewModel.generateAuthorizationUrl("test.salesforce.com", sdkManagerMock) }

        assertTrue(
            "onBrowserCustomTabReady must NOT fire when neither browser login nor single-server custom tab is active",
            capturedUrls.isEmpty(),
        )
    }

    // endregion

    // region DPoP dpop_jkt Tests

    @Test
    fun generateAuthorizationUrl_WhenUseDPoP_AddsDpopJktToUrl() = runBlocking {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null
        every { sdkManagerMock.useDPoP } returns true

        viewModel.generateAuthorizationUrl("https://myorg.my.salesforce.com", sdkManagerMock)
        val url = viewModel.loginUrl.value ?: ""
        assert(url.contains("dpop_jkt=")) {
            "Expected dpop_jkt in authorization URL when useDPoP=true, got: $url"
        }
        // thumbprint must be 43-char base64url
        val thumbprint = url.toUri().getQueryParameter("dpop_jkt") ?: ""
        assert(thumbprint.matches(Regex("[A-Za-z0-9_-]{43}"))) {
            "dpop_jkt must be 43-char base64url RFC 7638 thumbprint, got: '$thumbprint'"
        }
    }

    private fun browserSdkManagerMock(dpop: Boolean) = mockk<SalesforceSDKManager>(relaxed = true).also {
        every { it.isDebugBuild } returns false
        every { it.useHybridAuthentication } returns false
        every { it.isBrowserLoginEnabled } returns true
        every { it.appConfigForLoginHost } returns { _ -> null }
        every { it.debugOverrideAppConfig } returns null
        every { it.useDPoP } returns dpop
    }

    /**
     * Spec: the snapshot's credential ID is the one the DPoP step used for dpop_jkt, not a later
     * read of the shared slot. An earlier login clearing the slot inside the DPoP step (after the
     * thumbprint is computed) must not leave the URL with dpop_jkt and the snapshot without its ID.
     */
    @Test
    fun generateAuthorizationUrl_dpopJktAndSnapshotCredentialId_match_whenSlotClearedDuringGeneration() {
        val snapshots = mutableListOf<LoginViewModel.LaunchAttemptSnapshot>()
        val urls = mutableListOf<String>()
        viewModel.onBrowserCustomTabReady = { u, snap -> urls.add(u); snapshots.add(snap) }

        mockkObject(DPoPProofBuilder)
        try {
            every { DPoPProofBuilder.jwkThumbprint(any()) } answers {
                viewModel.pendingCredentialsIdentifier = null  // earlier login's completion clears the slot
                callOriginal()
            }
            runBlocking { viewModel.generateAuthorizationUrl("https://myorg.my.salesforce.com", browserSdkManagerMock(true)) }
        } finally {
            unmockkObject(DPoPProofBuilder)
        }

        val credId = snapshots.single().pendingCredentialsId
        assertNotNull("snapshot must carry the credential ID used for dpop_jkt", credId)
        val expected = DPoPProofBuilder.jwkThumbprint(
            DPoPKeyManager.generateOrLoadKeyPair(DPoPKeyManager.aliasForCredentialsIdentifier(credId!!)).public as java.security.interfaces.ECPublicKey
        )
        assertEquals(expected, urls.single().toUri().getQueryParameter("dpop_jkt"))
    }

    /**
     * Two overlapping requests: while request A is building its URL, request B runs to completion
     * (with a fresh credential ID). Each URL's dpop_jkt must still match its own snapshot ID.
     */
    @Test
    fun generateAuthorizationUrl_overlappingRequests_eachUrlThumbprintMatchesItsSnapshotCredentialId() {
        val results = mutableListOf<Pair<String, LoginViewModel.LaunchAttemptSnapshot>>()
        viewModel.onBrowserCustomTabReady = { u, snap -> results.add(u to snap) }
        val sdk = browserSdkManagerMock(true)
        var first = true

        mockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        try {
            every {
                com.salesforce.androidsdk.auth.OAuth2.getAuthorizationUrl(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            } answers {
                if (first) {
                    first = false
                    viewModel.pendingCredentialsIdentifier = null  // B starts a fresh attempt (new key)
                    runBlocking { viewModel.generateAuthorizationUrl("https://other.my.salesforce.com", sdk) }
                }
                callOriginal()
            }
            runBlocking { viewModel.generateAuthorizationUrl("https://myorg.my.salesforce.com", sdk) }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }

        assertEquals(2, results.size)
        assertTrue(results[0].second.pendingCredentialsId != results[1].second.pendingCredentialsId)
        results.forEach { (url, snap) ->
            val expected = DPoPProofBuilder.jwkThumbprint(
                DPoPKeyManager.generateOrLoadKeyPair(DPoPKeyManager.aliasForCredentialsIdentifier(snap.pendingCredentialsId!!)).public as java.security.interfaces.ECPublicKey
            )
            assertEquals(expected, url.toUri().getQueryParameter("dpop_jkt"))
        }
    }

    @Test
    fun generateAuthorizationUrl_nonDpop_snapshotCredentialIdNull_evenIfAnotherAttemptPublishedOne() {
        val snapshots = mutableListOf<LoginViewModel.LaunchAttemptSnapshot>()
        val urls = mutableListOf<String>()
        viewModel.onBrowserCustomTabReady = { u, snap -> urls.add(u); snapshots.add(snap) }
        viewModel.pendingCredentialsIdentifier = "another-attempt"

        runBlocking { viewModel.generateAuthorizationUrl("https://myorg.my.salesforce.com", browserSdkManagerMock(false)) }

        assertNull(urls.single().toUri().getQueryParameter("dpop_jkt"))
        assertNull(snapshots.single().pendingCredentialsId)
    }

    @Test
    fun generateAuthorizationUrl_WhenNotUseDPoP_DoesNotAddDpopJktToUrl() = runBlocking {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null
        every { sdkManagerMock.useDPoP } returns false

        viewModel.generateAuthorizationUrl("https://test.salesforce.com", sdkManagerMock)
        val url = viewModel.loginUrl.value ?: ""
        assert(!url.contains("dpop_jkt")) {
            "Expected no dpop_jkt in authorization URL when useDPoP=false, got: $url"
        }
    }

    @Test
    fun test_givenPendingDPoPKeyDeletionFails_whenGenerateAuthorizationUrlWithDPoPDisabled_thenAuthorizationUrlStillGenerated() = runBlocking {
        val server = "https://test.salesforce.com"
        val credentialsIdentifier = "stale-dpop-credentials-id"
        val expectedAlias = "dpop_$credentialsIdentifier"
        viewModel.pendingCredentialsIdentifier = credentialsIdentifier
        viewModel.additionalParameters["dpop_jkt"] = "stale-thumbprint"

        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null
        every { sdkManagerMock.useDPoP } returns false

        mockkObject(DPoPKeyManager)
        mockkStatic(SalesforceSDKLogger::class)
        try {
            every {
                DPoPKeyManager.aliasForCredentialsIdentifier(credentialsIdentifier)
            } answers { callOriginal() }
            every {
                DPoPKeyManager.deleteKeyPair(expectedAlias)
            } returns false
            every { SalesforceSDKLogger.w(any(), any()) } returns Unit

            viewModel.generateAuthorizationUrl(server, sdkManagerMock)

            val loginUri = viewModel.loginUrl.value!!.toUri()
            val browserCustomTabUri = viewModel.browserCustomTabUrl.value!!.toUri()
            listOf(loginUri, browserCustomTabUri).forEach { authorizationUri ->
                assertEquals("https", authorizationUri.scheme)
                assertEquals("test.salesforce.com", authorizationUri.host)
                assertEquals("/services/oauth2/authorize", authorizationUri.path)
                assertNull(authorizationUri.getQueryParameter("dpop_jkt"))
            }
            assertNull(viewModel.pendingCredentialsIdentifier)
            assertFalse(viewModel.additionalParameters.containsKey("dpop_jkt"))
            verify(exactly = 1) { DPoPKeyManager.deleteKeyPair(expectedAlias) }
            verify(exactly = 1) {
                SalesforceSDKLogger.w(any(), "Failed to delete stale DPoP key pair")
            }
        } finally {
            unmockkStatic(SalesforceSDKLogger::class)
            unmockkObject(DPoPKeyManager)
        }
    }

    @Test
    fun generateAuthorizationUrl_WhenUseDPoP_SetsPendingCredentialsIdentifier() = runBlocking {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null
        every { sdkManagerMock.useDPoP } returns true

        viewModel.generateAuthorizationUrl("https://myorg.my.salesforce.com", sdkManagerMock)
        assert(viewModel.pendingCredentialsIdentifier != null) {
            "Expected pendingCredentialsIdentifier to be set after generateAuthorizationUrl with useDPoP=true"
        }
    }

    @Test
    fun generateAuthorizationUrl_WhenNotUseDPoP_DoesNotSetPendingCredentialsIdentifier() = runBlocking {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null
        every { sdkManagerMock.useDPoP } returns false

        viewModel.generateAuthorizationUrl("https://test.salesforce.com", sdkManagerMock)
        assert(viewModel.pendingCredentialsIdentifier == null) {
            "Expected pendingCredentialsIdentifier to be null when useDPoP=false"
        }
    }

    @Test
    fun generateAuthorizationUrl_WhenUseDPoP_AndPoolServer_AddsDpopJktToUrl() = runBlocking {
        // dpop_jkt must be sent for pool servers when useDPoP=true.
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null
        every { sdkManagerMock.useDPoP } returns true

        viewModel.generateAuthorizationUrl("https://login.salesforce.com", sdkManagerMock)
        val url = viewModel.loginUrl.value ?: ""
        assert(url.contains("dpop_jkt=")) {
            "Expected dpop_jkt in authorization URL for pool server when useDPoP=true, got: $url"
        }
        val thumbprint = url.toUri().getQueryParameter("dpop_jkt") ?: ""
        assert(thumbprint.matches(Regex("[A-Za-z0-9_-]{43}"))) {
            "dpop_jkt must be 43-char base64url RFC 7638 thumbprint, got: '$thumbprint'"
        }
    }

    /**
     * Regression guard for W-23836447: pool server login calls generateAuthorizationUrl multiple
     * times (pool → my-domain redirect).  The dpop_jkt must remain stable across all calls so
     * that the auth code's dpop_jkt binding and the subsequent token-exchange DPoP proof use the
     * same key.
     */
    @Test
    fun test_givenDPoPEnabled_whenGenerateAuthorizationUrlCalledTwice_thenDpopJktIsStable() = runBlocking {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.isBrowserLoginEnabled } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { sdkManagerMock.debugOverrideAppConfig } returns null
        every { sdkManagerMock.useDPoP } returns true

        // First call — simulates pool server issuing the initial /authorize redirect.
        viewModel.generateAuthorizationUrl("https://login.salesforce.com", sdkManagerMock)
        val firstUrl = viewModel.loginUrl.value ?: ""
        val firstThumbprint = firstUrl.toUri().getQueryParameter("dpop_jkt") ?: ""
        val firstCredId = viewModel.pendingCredentialsIdentifier

        assert(firstThumbprint.isNotEmpty()) {
            "Expected dpop_jkt after first generateAuthorizationUrl call, got empty"
        }
        assertNotNull("pendingCredentialsIdentifier must be set after first call", firstCredId)

        // Second call — simulates the pool server redirecting to my-domain /authorize.
        viewModel.generateAuthorizationUrl("https://myorg.my.salesforce.com", sdkManagerMock)
        val secondUrl = viewModel.loginUrl.value ?: ""
        val secondThumbprint = secondUrl.toUri().getQueryParameter("dpop_jkt") ?: ""
        val secondCredId = viewModel.pendingCredentialsIdentifier

        assert(secondThumbprint.isNotEmpty()) {
            "Expected dpop_jkt after second generateAuthorizationUrl call, got empty"
        }
        assertEquals(
            "dpop_jkt must be stable across pool-server redirects (same key must be reused)",
            firstThumbprint,
            secondThumbprint,
        )
        assertEquals(
            "pendingCredentialsIdentifier must be the same across pool-server redirects",
            firstCredId,
            secondCredId,
        )
    }

    /**
     * Regression guard for Fix 2: AtomicReference.compareAndSet uses reference equality.
     * A bundle-restored String has the same value as the original but is a different instance.
     * The credential-slot cleanup must still clear the slot even when the slot and the override
     * hold equal values in distinct String instances (e.g., after process kill and restore).
     */
    @Test
    fun doCodeExchange_credSlotCleared_evenWithDistinctStringInstances() {
        // Simulate process-kill/restore: slot and override hold equal values in different instances.
        val valueAtLaunch = "dpop-id-123"
        val valueRestored = java.lang.String(valueAtLaunch) as String  // new instance, equal value
        // Precondition: they are equal by value but NOT by reference.
        assertEquals(valueAtLaunch, valueRestored)
        assert(valueAtLaunch !== valueRestored) { "Test precondition: distinct instances required" }

        // Arm the slot with the restored instance (as restoreState would do).
        viewModel.pendingCredentialsIdentifier = valueRestored

        mockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        val capturedCredId = slot<String>()
        every {
            com.salesforce.androidsdk.auth.OAuth2.exchangeCode(
                any(), any(), any(), any(), any(), any(), any(), capture(capturedCredId)
            )
        } throws RuntimeException("stop-after-capture")

        try {
            // Browser path: override is the launch-time instance (valueAtLaunch).
            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
                pendingCredentialsIdOverride = valueAtLaunch,
                pendingCredentialsIdOverrideSet = true,
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }

        // The slot must have been cleared: value-based compare should have found the equal
        // restored instance and CAS'd it out, even though it was a different object from
        // the override passed in.
        assertNull(
            "Credential slot must be cleared even when slot and override are distinct String instances",
            viewModel.pendingCredentialsIdentifier,
        )
    }

    /**
     * Regression guard: when a browser attempt captured null for pendingCredentialsId (non-DPoP
     * launch), completing that attempt must NOT use or consume a concurrent DPoP attempt's
     * pendingCredentialsIdentifier from the ViewModel.
     *
     * Fixed by pendingCredentialsIdOverrideSet=true in buildBrowserOnCompleted; doCodeExchange
     * now uses the override branch exclusively when that flag is set.
     */
    @Test
    fun doCodeExchange_browserPathNullOverride_doesNotStealLiveDpopId() {
        // A concurrent DPoP attempt set this ID after the browser launch.
        viewModel.pendingCredentialsIdentifier = "live-dpop-id"

        mockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        val capturedCredId = slot<String>()
        every {
            com.salesforce.androidsdk.auth.OAuth2.exchangeCode(
                any(), any(), any(), any(), any(), any(), any(), capture(capturedCredId)
            )
        } throws RuntimeException("stop-after-capture")

        try {
            // Simulate the browser completion callback: pendingCredentialsIdOverrideSet=true,
            // pendingCredentialsIdOverride=null (non-DPoP attempt captured null at launch time).
            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
                pendingCredentialsIdOverride = null,
                pendingCredentialsIdOverrideSet = true,
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }

        // Assert B (definitive): live ID was NOT consumed — still present in ViewModel.
        assertEquals(
            "Browser attempt must not consume a concurrent DPoP attempt's credentials ID",
            "live-dpop-id",
            viewModel.pendingCredentialsIdentifier,
        )
        // Assert A (corroborating): exchange received a fresh UUID, not the live DPoP ID.
        assertTrue(
            "capturedCredId was not set",
            capturedCredId.isCaptured,
        )
        assertNotEquals(
            "Exchange must not receive the concurrent DPoP attempt's credentials ID",
            "live-dpop-id",
            capturedCredId.captured,
        )
    }

    /**
     * Backward-compatibility guard: legacy / WebView callers that omit pendingCredentialsIdOverrideSet
     * must still use and clear pendingCredentialsIdentifier from the ViewModel as before.
     */
    @Test
    fun doCodeExchange_legacyPath_usesAndClearsLiveDpopId() {
        viewModel.pendingCredentialsIdentifier = "live-dpop-id"

        mockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        val capturedCredId = slot<String>()
        every {
            com.salesforce.androidsdk.auth.OAuth2.exchangeCode(
                any(), any(), any(), any(), any(), any(), any(), capture(capturedCredId)
            )
        } throws RuntimeException("stop-after-capture")

        try {
            // Legacy / WebView call site: no pendingCredentialsIdOverrideSet (defaults to false).
            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }

        // Assert: exchange received the live DPoP ID.
        assertTrue("capturedCredId was not set", capturedCredId.isCaptured)
        assertEquals(
            "Legacy path must use the ViewModel's pendingCredentialsIdentifier",
            "live-dpop-id",
            capturedCredId.captured,
        )
        // Assert: live ID was consumed (cleared).
        assertNull(
            "Legacy path must clear pendingCredentialsIdentifier after use",
            viewModel.pendingCredentialsIdentifier,
        )
    }

    /**
     * Regression guard (Activity-level): the null-ID isolation must be enforced by the production
     * [com.salesforce.androidsdk.ui.LoginActivity.buildBrowserOnCompleted] callback, not just by a
     * direct ViewModel call. Drives the exchange through the real Activity callback so a regression
     * in the callback (e.g. forgetting pendingCredentialsIdOverrideSet=true) would be caught here.
     */
    @Test
    fun buildBrowserOnCompleted_nullCapturedId_doesNotStealLiveDpopId() {
        // Declare mockVm here so it is accessible both inside runOnMainSync and in verify().
        val mockVm = mockk<com.salesforce.androidsdk.ui.LoginViewModel>(relaxed = true)
        every { mockVm.pendingCredentialsIdentifier } returns "live-dpop-id"
        every { mockVm.authFinished } returns androidx.compose.runtime.mutableStateOf(false)
        every { mockVm.singleServerCustomTabActivity } returns false

        mockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        val capturedCredId = slot<String>()
        every {
            com.salesforce.androidsdk.auth.OAuth2.exchangeCode(
                any(), any(), any(), any(), any(), any(), any(), capture(capturedCredId)
            )
        } throws RuntimeException("stop-after-capture")

        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                // Use a LoginActivity subclass with a mock ViewModel (same pattern as
                // LoginActivityCancellationTest) so the Activity is not attached to the
                // Application instance and viewModel access does not throw.
                val activity = object : com.salesforce.androidsdk.ui.LoginActivity() {
                    override val viewModel = mockVm
                }
                // Fire the real production buildBrowserOnCompleted callback with null credId.
                val attempt = com.salesforce.androidsdk.auth.BrowserAttemptContext(
                    oAuthConfig = com.salesforce.androidsdk.config.OAuthConfig(
                        bootConfig.remoteAccessConsumerKey,
                        bootConfig.oauthRedirectURI,
                    ),
                    codeVerifier = "test-verifier",
                    isAdminLogin = false,
                    loginServerUrl = "https://test.salesforce.com",
                    pendingCredentialsId = null,
                    resolvedConsumerKey = bootConfig.remoteAccessConsumerKey,
                    appAttestationEnabled = false,
                )
                activity.browserAuthManager.onCompleted?.invoke("AUTH_CODE", null, null, attempt)
            }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }

        // Assert that the production callback passed pendingCredentialsIdOverrideSet=true and
        // pendingCredentialsIdOverride=null to onWebServerFlowComplete. This is the definitive
        // check: if the flag were omitted, doCodeExchange would take the legacy branch and
        // could steal a live DPoP ID.
        verify {
            mockVm.onWebServerFlowComplete(
                any(),         // code
                any(), any(),  // error callbacks
                loginServer = any(),
                codeVerifierOverride = any(),
                oAuthConfigOverride = any(),
                pendingCredentialsIdOverride = null,
                pendingCredentialsIdOverrideSet = true,
                consumerKeyOverride = any(),
                tokenMigration = any(),
                appAttestationTransactionOverride = any(),
                onAuthFlowFinished = any(),
            )
        }
        // Also verify exchange argument when the exchange was actually attempted.
        if (capturedCredId.isCaptured) {
            assertNotEquals(
                "buildBrowserOnCompleted must not steal the live DPoP ID via browser path",
                "live-dpop-id",
                capturedCredId.captured,
            )
        }
    }

    /**
     * Full-chain regression guard: verifies that [LoginViewModel.onWebServerFlowComplete] carries
     * [consumerKeyOverride] through [LoginViewModel.doCodeExchange] and [onAuthFlowComplete] so both
     * token exchange and account creation use the launch-time consumer key rather than the live
     * ViewModel value.
     *
     * Uses intentionally different values: [snappedConfig].consumerKey = "snap-config-key" vs
     * consumerKeyOverride = "snap-key". If consumerKeyOverride were ignored, exchange would receive
     * "snap-config-key" and the assertion would fail.
     */
    @Test
    fun onWebServerFlowComplete_consumerKeyOverride_reachesExchange() {
        // Full-chain test: consumerKeyOverride must reach exchangeCode even when
        // oAuthConfigOverride has a different consumerKey ("snap-config-key" vs "snap-key").
        // Because effectiveConsumerKey is computed once and passed to both exchangeCode and
        // onAuthFlowComplete, verifying exchangeCode is sufficient to prove both consumers use it.
        mockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)

        val capturedConsumerKey = slot<String>()
        val capturedRedirectUri = slot<String>()
        val snappedConfig = OAuthConfig(
            "snap-config-key",  // different from consumerKeyOverride so the test proves override wins
            "snap://cb",
        )

        try {
            every {
                com.salesforce.androidsdk.auth.OAuth2.exchangeCode(
                    any(), any(), capture(capturedConsumerKey), any(), any(), capture(capturedRedirectUri), any(), any()
                )
            } throws RuntimeException("stop-after-capture")

            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
                loginServer = "https://snap.my.salesforce.com",
                codeVerifierOverride = "snap-v",
                oAuthConfigOverride = snappedConfig,  // consumerKey="snap-config-key", redirectUri="snap://cb"
                pendingCredentialsIdOverride = "snap-cred-id",
                pendingCredentialsIdOverrideSet = true,
                consumerKeyOverride = "snap-key",   // must win over snappedConfig.consumerKey
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }

        // consumerKeyOverride ("snap-key") must win over oAuthConfigOverride.consumerKey ("snap-config-key").
        assertTrue("capturedConsumerKey was not set", capturedConsumerKey.isCaptured)
        assertEquals("snap-key", capturedConsumerKey.captured)
        assertEquals("snap://cb", capturedRedirectUri.captured)
        assertNotEquals(
            "consumerKeyOverride must win over oAuthConfig.consumerKey",
            "snap-config-key",
            capturedConsumerKey.captured,
        )
    }

    /**
     * Full-chain regression: snapshot values from URL generation time must reach BOTH
     * [OAuth2.exchangeCode] and [LoginViewModel.onAuthFlowComplete] even after the ViewModel's
     * live server/config/key fields have been mutated. If `onWebServerFlowComplete` re-read any
     * live field instead of using the override params, changing it after URL generation would
     * silently mismatch the token exchange server and the account-creation consumer key.
     */
    @Test
    fun onWebServerFlowComplete_snapshotValues_reachBothExchangeAndAccountCreation() {
        val snappedConfig = OAuthConfig("snap-config-key", "snap://cb")
        val originalServer = "https://snap.my.salesforce.com"
        val originalVerifier = "snap-verifier"
        val originalConsumerKey = "snap-consumer-key"

        // Intercept both OAuth2.exchangeCode and the top-level onAuthFlowComplete so we can
        // verify the same snapshot values reach both token exchange and account creation.
        mockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        mockkStatic("com.salesforce.androidsdk.auth.AuthenticationUtilitiesKt")

        val capturedExchangeServer = slot<java.net.URI>()
        val capturedExchangeConsumerKey = slot<String>()
        val capturedExchangeRedirectUri = slot<String>()
        val capturedAFCConsumerKey = slot<String>()
        val capturedAFCLoginServer = slot<String>()

        try {
            every {
                com.salesforce.androidsdk.auth.OAuth2.exchangeCode(
                    any(),
                    capture(capturedExchangeServer),
                    capture(capturedExchangeConsumerKey),
                    any(),
                    any(),
                    capture(capturedExchangeRedirectUri),
                    any(),
                    any(),
                )
            } returns mockk<com.salesforce.androidsdk.auth.OAuth2.TokenEndpointResponse>(relaxed = true)

            // Intercept the account-creation step without running the real AccountManager chain.
            coEvery {
                com.salesforce.androidsdk.auth.onAuthFlowComplete(
                    tokenResponse = any(),
                    loginServer = capture(capturedAFCLoginServer),
                    consumerKey = capture(capturedAFCConsumerKey),
                    redirectUri = any(),
                    onAuthFlowError = any(),
                    onAuthFlowSuccess = any(),
                    buildAccountName = any(),
                    nativeLogin = any(),
                    tokenMigration = any(),
                    credentialsIdentifier = any(),
                    context = any(),
                    userAccountManager = any(),
                    blockIntegrationUser = any(),
                    runtimeConfig = any(),
                    updateLoggingPrefs = any(),
                    fetchUserIdentity = any(),
                    fetchUserIdentityResult = any(),
                    startMainActivity = any(),
                    setAdministratorPreferences = any(),
                    addAccount = any(),
                    persistScreenLockFeature = any(),
                    handleScreenLockPolicy = any(),
                    handleBiometricAuthPolicy = any(),
                    handleDuplicateUserAccount = any(),
                    onAuthFlowFinished = any(),
                )
            } just Runs

            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
                loginServer = originalServer,
                codeVerifierOverride = originalVerifier,
                oAuthConfigOverride = snappedConfig,
                pendingCredentialsIdOverride = null,
                pendingCredentialsIdOverrideSet = true,
                consumerKeyOverride = originalConsumerKey,
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
            unmockkStatic("com.salesforce.androidsdk.auth.AuthenticationUtilitiesKt")
        }

        // --- token exchange ---
        assertTrue("exchange server captured", capturedExchangeServer.isCaptured)
        assertEquals(originalServer, capturedExchangeServer.captured.toString())
        assertTrue("exchange consumerKey captured", capturedExchangeConsumerKey.isCaptured)
        assertEquals(originalConsumerKey, capturedExchangeConsumerKey.captured)
        assertEquals("snap://cb", capturedExchangeRedirectUri.captured)

        // --- account creation (onAuthFlowComplete) ---
        assertTrue("onAuthFlowComplete loginServer captured", capturedAFCLoginServer.isCaptured)
        assertEquals("snapshot loginServer must reach account creation", originalServer, capturedAFCLoginServer.captured)
        assertTrue("onAuthFlowComplete consumerKey captured", capturedAFCConsumerKey.isCaptured)
        assertEquals("snapshot consumerKey must reach account creation", originalConsumerKey, capturedAFCConsumerKey.captured)
    }

    // endregion

    // region dpopOverride (migration per-call DPoP intent) Tests

    @Test
    fun generateMigrationAuthorizationPath_WhenDpopOverrideTrue_FlagOff_AddsDpopJktToUrl() {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.useDPoP } returns false

        viewModel.dpopOverride = true
        val path = viewModel.generateMigrationAuthorizationPath(
            server = "https://myorg.my.salesforce.com",
            migrationOAuthConfig = OAuthConfig(
                consumerKey = "3MVG9fake_consumer_key",
                redirectUri = "testsfdc:///axm/detect/oauth/done",
            ),
            sdkManager = sdkManagerMock,
        )

        assert(path.contains("dpop_jkt=")) {
            "Expected dpop_jkt in migration authorization path when dpopOverride=true, even with the global useDPoP flag off, got: $path"
        }
    }

    @Test
    fun generateMigrationAuthorizationPath_WhenDpopOverrideFalse_FlagOn_DoesNotAddDpopJktToUrl() {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.useDPoP } returns true

        viewModel.dpopOverride = false
        val path = viewModel.generateMigrationAuthorizationPath(
            server = "https://myorg.my.salesforce.com",
            migrationOAuthConfig = OAuthConfig(
                consumerKey = "3MVG9fake_consumer_key",
                redirectUri = "testsfdc:///axm/detect/oauth/done",
            ),
            sdkManager = sdkManagerMock,
        )

        assert(!path.contains("dpop_jkt")) {
            "Expected no dpop_jkt in migration authorization path when dpopOverride=false, even with the global useDPoP flag on, got: $path"
        }
    }

    @Test
    fun generateMigrationAuthorizationPath_WhenDpopOverrideNull_FallsBackToGlobalFlag() {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.useDPoP } returns true

        // dpopOverride left at its default (null) — migration should fall back to the global flag,
        // matching pre-existing migration behavior when no per-call intent is supplied.
        assertNull(viewModel.dpopOverride)
        val path = viewModel.generateMigrationAuthorizationPath(
            server = "https://myorg.my.salesforce.com",
            migrationOAuthConfig = OAuthConfig(
                consumerKey = "3MVG9fake_consumer_key",
                redirectUri = "testsfdc:///axm/detect/oauth/done",
            ),
            sdkManager = sdkManagerMock,
        )

        assert(path.contains("dpop_jkt=")) {
            "Expected dpop_jkt in migration authorization path when dpopOverride is null and the global useDPoP flag is on, got: $path"
        }
    }

    @Test
    fun generateMigrationAuthorizationPath_ResetsDpopOverride_AfterUrlIsBuilt() {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.useDPoP } returns false

        viewModel.dpopOverride = true
        viewModel.generateMigrationAuthorizationPath(
            server = "https://myorg.my.salesforce.com",
            migrationOAuthConfig = OAuthConfig(
                consumerKey = "3MVG9fake_consumer_key",
                redirectUri = "testsfdc:///axm/detect/oauth/done",
            ),
            sdkManager = sdkManagerMock,
        )

        assertNull(
            "dpopOverride must be reset to null once the migration URL is built, so it never " +
                "leaks into a later, unrelated login on this shared view model",
            viewModel.dpopOverride,
        )
    }

    @Test
    fun generateAuthorizationUrl_AfterMigrationResetsDpopOverride_GatesPurelyOnGlobalFlag() = runBlocking {
        // Proves the real A-3 guarantee: normal login never sets dpopOverride itself, so under
        // the documented contract (generateMigrationAuthorizationPath always resets it to null
        // once its URL is built) a subsequent generateAuthorizationUrl call on the same shared
        // view model sees dpopOverride == null and gates dpop_jkt purely on the global flag. Both
        // calls target a MY-DOMAIN server (not a pool host), so dpop_jkt would be added here if
        // any stale override leaked through — a pool-host server would strip it either way and
        // make the assertion pass for the wrong reason.
        val migrationSdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { migrationSdkManagerMock.useHybridAuthentication } returns false
        every { migrationSdkManagerMock.useDPoP } returns false

        viewModel.dpopOverride = true
        viewModel.generateMigrationAuthorizationPath(
            server = "https://myorg.my.salesforce.com",
            migrationOAuthConfig = OAuthConfig(
                consumerKey = "3MVG9fake_consumer_key",
                redirectUri = "testsfdc:///axm/detect/oauth/done",
            ),
            sdkManager = migrationSdkManagerMock,
        )
        assertNull(viewModel.dpopOverride)

        val loginSdkManagerMock = mockk<SalesforceSDKManager>(relaxed = true)
        every { loginSdkManagerMock.isDebugBuild } returns false
        every { loginSdkManagerMock.useHybridAuthentication } returns false
        every { loginSdkManagerMock.isBrowserLoginEnabled } returns false
        every { loginSdkManagerMock.appConfigForLoginHost } returns { _ -> null }
        every { loginSdkManagerMock.debugOverrideAppConfig } returns null
        every { loginSdkManagerMock.useDPoP } returns false

        viewModel.generateAuthorizationUrl("https://myorg.my.salesforce.com", loginSdkManagerMock)
        val url = viewModel.loginUrl.value ?: ""
        assert(!url.contains("dpop_jkt")) {
            "Expected no dpop_jkt in normal-login authorization URL after a prior migration call " +
                "reset dpopOverride, got: $url"
        }
    }

    // endregion

    // region frontDoorBridgeUrl Tests

    @Test
    fun isUsingFrontDoorBridge_FalseByDefault() {
        // A fresh ViewModel must report isUsingFrontDoorBridge=false when no frontdoor URL is set.
        val vm = LoginViewModel(bootConfig)
        assertFalse(vm.isUsingFrontDoorBridge)
        assertNull(vm.frontDoorBridgeUrl.value)
    }

    @Test
    fun loginWithFrontDoorBridgeUrl_SetsFrontDoorBridgeUrl_AndIsUsingFrontDoorBridge() {
        val vm = LoginViewModel(bootConfig)
        val frontDoorUrl = "https://test.salesforce.com/frontdoor.jsp?sid=test_session"

        vm.loginWithFrontDoorBridgeUrl(frontDoorUrl, pkceCodeVerifier = "__VERIFIER__")

        assertEquals(frontDoorUrl, vm.frontDoorBridgeUrl.value)
        assertTrue(vm.isUsingFrontDoorBridge)
        assertEquals("__VERIFIER__", vm.frontdoorBridgeCodeVerifier)
    }

    @Test
    fun resetFrontDoorBridgeUrl_ClearsFrontDoorBridgeUrl() {
        val vm = LoginViewModel(bootConfig)
        vm.loginWithFrontDoorBridgeUrl(
            frontdoorBridgeUrl = "https://test.salesforce.com/frontdoor.jsp?sid=test_session",
            pkceCodeVerifier = "__VERIFIER__",
        )
        assertTrue("Precondition: isUsingFrontDoorBridge should be true", vm.isUsingFrontDoorBridge)

        vm.resetFrontDoorBridgeUrl()

        assertNull(vm.frontDoorBridgeUrl.value)
        assertFalse(vm.isUsingFrontDoorBridge)
        assertNull(vm.frontdoorBridgeServer)
        assertNull(vm.frontdoorBridgeCodeVerifier)
    }

    // endregion

    @Test
    fun selectedServer_Changes_GenerateCorrectAuthorizationUrl() {
        val originalServer = viewModel.selectedServer.value!!
        val originalCodeChallenge = getSHA256Hash(viewModel.codeVerifier)
        val originalAuthUrl = generateExpectedAuthorizationUrl(originalServer, originalCodeChallenge)
        assertEquals(originalAuthUrl, viewModel.loginUrl.value)

        viewModel.selectedServer.value = FAKE_SERVER_URL
        testDispatcher.scheduler.advanceUntilIdle()
        val newCodeChallenge = getSHA256Hash(viewModel.codeVerifier)
        assertNotEquals(originalCodeChallenge, newCodeChallenge)
        // LoginUrlSource prepends https:// to scheme-less servers before URL generation.
        val newAuthUrl = generateExpectedAuthorizationUrl("https://$FAKE_SERVER_URL", newCodeChallenge)
        assertEquals(newAuthUrl, viewModel.loginUrl.value)
    }

    @Test
    fun codeVerifier_UpdatesOn_WebViewRefresh() {
        val originalCodeChallenge = getSHA256Hash(viewModel.codeVerifier)
        assertTrue(viewModel.loginUrl.value!!.contains(originalCodeChallenge))

        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()
        val newCodeChallenge = getSHA256Hash(viewModel.codeVerifier)
        assertNotNull(newCodeChallenge)
        assertNotEquals(originalCodeChallenge, newCodeChallenge)
        assertTrue(viewModel.loginUrl.value!!.contains(newCodeChallenge))
    }

    @Test
    fun loginHint_Changes_loginUrl() {
        val server = viewModel.selectedServer.value!!
        val codeChallenge = getSHA256Hash(viewModel.codeVerifier)
        val result = generateExpectedAuthorizationUrl(
            server = server,
            codeChallenge = codeChallenge,
            loginHint = "ietf_example_domain_reserved_for_test@example.com",
        )
        val expectedResult =
            "https://login.salesforce.com/services/oauth2/authorize\\?display=touch&response_type=code&client_id=__CONSUMER_KEY__&scope=api%20openid%20refresh_token%20web&login_hint=ietf_example_domain_reserved_for_test%40example.com&redirect_uri=__REDIRECT_URI__&device_id=[^=]+&code_challenge=[^=]+".toRegex()
        assertTrue(expectedResult.matches(result))
    }

    @Test
    fun applyPendingServer_withWelcomeDiscoveryMyDomain_doesNotPolluteLoginServerManager() {
        val loginServerManager = SalesforceSDKManager.getInstance().loginServerManager
        val originalSelectedServer = loginServerManager.selectedLoginServer
        val originalServersCount = loginServerManager.loginServers.size
        val myDomainUrl = "https://acme.my.salesforce.com"

        viewModel.pendingServer.value = myDomainUrl
        viewModel.applyPendingServer(pendingLoginServer = myDomainUrl)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(myDomainUrl, viewModel.selectedServer.value)
        assertNotNull(viewModel.loginUrl.value)
        assertTrue(viewModel.loginUrl.value!!.startsWith(myDomainUrl))

        assertEquals(originalSelectedServer, loginServerManager.selectedLoginServer)
        assertEquals(originalServersCount, loginServerManager.loginServers.size)
        assertNull(loginServerManager.getLoginServerFromURL(myDomainUrl))
    }

    @Test
    fun testGetValidSeverUrl() {
        assertNull(viewModel.getValidServerUrl(""))
        assertNull(viewModel.getValidServerUrl("not_a_url_at_all"))
        assertNull(viewModel.getValidServerUrl("https://stillnotaurl"))
        assertNull(viewModel.getValidServerUrl("a.com."))
        assertEquals("https://a.com", viewModel.getValidServerUrl("a.com"))
        assertEquals("https://a.b", viewModel.getValidServerUrl("http://a.b"))
        val unchangedUrl = "https://login.salesforce.com"
        assertEquals(unchangedUrl, viewModel.getValidServerUrl(unchangedUrl))
        val endingSlash = "$unchangedUrl/"
        assertEquals(unchangedUrl, viewModel.getValidServerUrl(endingSlash))
    }

    @Test
    fun generateAuthorizationUrl_UsesDebugOverrideAppConfig_WhenSet() {
        // Set custom OAuth config via debugOverrideAppConfig
        val customConsumerKey = "custom_consumer_key_123"
        val customRedirectUri = "custom://redirect"
        val customScopes = listOf("api", "web", "custom_scope")
        SalesforceSDKManager.getInstance().debugOverrideAppConfig = OAuthConfig(
            consumerKey = customConsumerKey,
            redirectUri = customRedirectUri,
            scopes = customScopes
        )

        // Trigger URL generation
        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        // Verify the URL contains the custom consumer key and redirect URI
        val loginUrl = viewModel.loginUrl.value!!
        assertTrue("URL should contain custom consumer key", loginUrl.contains(customConsumerKey))
        assertTrue("URL should contain custom redirect URI", loginUrl.contains("redirect_uri=custom://redirect"))
        assertTrue("URL should contain custom scope", loginUrl.contains("custom_scope"))
    }

    @Test
    fun generateAuthorizationUrl_UsesBootConfig_WhenDebugOverrideAppConfigIsNull() {
        // Ensure debugOverrideAppConfig is null
        SalesforceSDKManager.getInstance().debugOverrideAppConfig = null

        // Trigger URL generation
        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        // Verify the URL contains the boot config values
        val loginUrl = viewModel.loginUrl.value!!
        assertTrue("Expected boot configuration in OAuth URL: " +
            "blank=${loginUrl == ABOUT_BLANK}, " +
            "browser=${SalesforceSDKManager.getInstance().isBrowserLoginEnabled}, " +
            "selectedServer=${viewModel.selectedServer.value != null}",
            loginUrl.contains(bootConfig.remoteAccessConsumerKey))
        assertTrue("URL should contain boot config redirect URI",
            loginUrl.contains("redirect_uri=${bootConfig.oauthRedirectURI}"))
    }

    @Test
    fun generateAuthorizationUrl_UsesAppConfigForLoginHost_WhenDebugOverrideIsNull() {
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalAppConfigForLoginHost = sdkManager.appConfigForLoginHost

        try {
            // Ensure debugOverrideAppConfig is null
            sdkManager.debugOverrideAppConfig = null

            // Set custom appConfigForLoginHost
            val customConsumerKey = "app_config_consumer_key_456"
            val customRedirectUri = "appconfig://redirect"
            val customScopes = listOf("api", "refresh_token", "app_config_scope")
            sdkManager.appConfigForLoginHost = { _ ->
                OAuthConfig(
                    consumerKey = customConsumerKey,
                    redirectUri = customRedirectUri,
                    scopes = customScopes,
                )
            }

            // Trigger URL generation
            viewModel.reloadWebView()
            testDispatcher.scheduler.advanceUntilIdle()

            // Verify the URL contains the custom app config values
            val loginUrl = viewModel.loginUrl.value!!
            assertTrue("URL should contain app config consumer key", loginUrl.contains(customConsumerKey))
            assertTrue("URL should contain app config redirect URI",
                loginUrl.contains("redirect_uri=appconfig://redirect"))
            assertTrue("URL should contain app config scope", loginUrl.contains("app_config_scope"))
        } finally {
            sdkManager.appConfigForLoginHost = originalAppConfigForLoginHost
        }
    }

    @Test
    fun generateAuthorizationUrl_PrefersDebugOverrideAppConfig_OverAppConfigForLoginHost() {
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalAppConfigForLoginHost = sdkManager.appConfigForLoginHost

        try {
            // Set both debugOverrideAppConfig and appConfigForLoginHost
            val debugConsumerKey = "debug_override_key_789"
            val debugRedirectUri = "debug://redirect"
            val debugScopes = listOf("api", "debug_scope")
            sdkManager.debugOverrideAppConfig = OAuthConfig(
                consumerKey = debugConsumerKey,
                redirectUri = debugRedirectUri,
                scopes = debugScopes,
            )

            val appConfigConsumerKey = "app_config_key_should_not_be_used"
            val appConfigRedirectUri = "appconfig://should_not_be_used"
            sdkManager.appConfigForLoginHost = { _ ->
                OAuthConfig(
                    consumerKey = appConfigConsumerKey,
                    redirectUri = appConfigRedirectUri,
                    scopes = listOf("api"),
                )
            }

            // Trigger URL generation
            viewModel.reloadWebView()
            testDispatcher.scheduler.advanceUntilIdle()

            // Verify the URL contains the debug override values, not app config values
            val loginUrl = viewModel.loginUrl.value!!
            assertTrue("URL should contain debug override consumer key",
                loginUrl.contains(debugConsumerKey))
            assertTrue("URL should contain debug override redirect URI",
                loginUrl.contains("redirect_uri=debug://redirect"))
            assertTrue("URL should contain debug scope", loginUrl.contains("debug_scope"))

            // Verify app config values are NOT in the URL
            assertFalse("URL should NOT contain app config consumer key",
                loginUrl.contains(appConfigConsumerKey))
            assertFalse("URL should NOT contain app config redirect URI",
                loginUrl.contains("should_not_be_used"))
        } finally {
            sdkManager.appConfigForLoginHost = originalAppConfigForLoginHost
        }
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated useWebServerAuthentication flag.
    fun generateAuthorizationUrl_ReleaseBuildIgnoresDebugOverrideAppConfig_OverAppConfigForLoginHost() {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = false)
        val appConfigConsumerKey = "app_config_key_should_not_be_used"
        val appConfigRedirectUri = "appconfig://should_not_be_used"
        every { sdkManagerMock.isDebugBuild } returns false
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.useWebServerAuthentication } returns true
        // generateAuthorizationUrl reads isBrowserLoginEnabled to decide whether to invoke
        // the onBrowserCustomTabReady callback; not relevant to this assertion but must be stubbed.
        every { sdkManagerMock.isBrowserLoginEnabled } returns false
        every { sdkManagerMock.useDPoP } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ ->
            OAuthConfig(
                consumerKey = appConfigConsumerKey,
                redirectUri = appConfigRedirectUri,
                scopes = listOf("api"),
            )
        }
        every { sdkManagerMock.appAttestationEnabled } returns false
        val debugConsumerKey = "debug_override_key_789"
        val debugRedirectUri = "debug://redirect"
        val debugScopes = listOf("api", "debug_scope")
        every { sdkManagerMock.debugOverrideAppConfig } returns OAuthConfig(
            consumerKey = debugConsumerKey,
            redirectUri = debugRedirectUri,
            scopes = debugScopes,
        )
        coEvery {
            sdkManagerMock.resolveOAuthConfigForLoginServer(any())
        } returns OAuthConfig(
            consumerKey = appConfigConsumerKey,
            redirectUri = appConfigRedirectUri,
            scopes = listOf("api"),
        )

        // Verify the URL contains the app config values, not the debug override config values
        runBlocking { viewModel.generateAuthorizationUrl("test.salesforce.com", sdkManagerMock) }
        val loginUrlValue = viewModel.loginUrl.value!!
        assertFalse(
            "URL should not contain debug override consumer key",
            loginUrlValue.contains(debugConsumerKey)
        )
        assertFalse(
            "URL should not contain debug override redirect URI",
            loginUrlValue.contains("redirect_uri=debug://redirect")
        )
        assertFalse("URL should not contain debug scope", loginUrlValue.contains("debug_scope"))

        // Verify app config values are in the URL
        assertTrue(
            "URL should contain app config consumer key",
            loginUrlValue.contains(appConfigConsumerKey)
        )
        assertTrue(
            "URL should contain app config redirect URI",
            loginUrlValue.contains("should_not_be_used")
        )
    }

    @Test
    fun generateMigrationAuthorizationPath_UsesMigrationConfig_OverAppConfigForLoginHost() = runTest {
        val sdkManagerMock = mockk<SalesforceSDKManager>(relaxed = false)
        val appConfigConsumerKey = "app_config_key_should_not_be_used"
        val appConfigRedirectUri = "appconfig://should_not_be_used"
        every { sdkManagerMock.useHybridAuthentication } returns false
        every { sdkManagerMock.appConfigForLoginHost } returns { _ ->
            OAuthConfig(
                consumerKey = appConfigConsumerKey,
                redirectUri = appConfigRedirectUri,
                scopes = listOf("api"),
            )
        }
        every { sdkManagerMock.appAttestationEnabled } returns false
        every { sdkManagerMock.useDPoP } returns false
        val debugConsumerKey = "debug_override_key_789"
        val debugRedirectUri = "debug://redirect"
        val debugScopes = listOf("api", "debug_scope")
        every { sdkManagerMock.debugOverrideAppConfig } returns OAuthConfig(
            consumerKey = debugConsumerKey,
            redirectUri = debugRedirectUri,
            scopes = debugScopes,
        )
        val migrationConsumerKey = "migration_override_key_789"
        val migrationRedirectUri = "migration://redirect"
        val migrationScopes = listOf("api", "migration_scope")

        // Verify the URL contains the app config values, not the debug override config values
        val loginUrl = viewModel.generateMigrationAuthorizationPath(
            server = "test.salesforce.com",
            migrationOAuthConfig = OAuthConfig(
                migrationConsumerKey,
                migrationRedirectUri,
                migrationScopes,
            )
        )
        assertFalse(
            "URL should not contain debug override consumer key",
            loginUrl.contains(debugConsumerKey)
        )
        assertFalse(
            "URL should not contain debug override redirect URI",
            loginUrl.contains("redirect_uri=debug://redirect")
        )
        assertFalse("URL should not contain debug scope", loginUrl.contains("debug_scope"))

        // Verify migration config values are in the URL
        assertTrue(
            "URL should contain migration consumer key",
            loginUrl.contains(migrationConsumerKey)
        )
        migrationScopes.forEach { scope ->
            assertTrue(loginUrl.contains(scope))
        }
    }

    @Test
    fun generateAuthorizationUrl_UsesServerSpecificConfig_FromAppConfigForLoginHost() {
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalAppConfigForLoginHost = sdkManager.appConfigForLoginHost

        try {
            // Ensure debugOverrideAppConfig is null
            sdkManager.debugOverrideAppConfig = null

            // Set appConfigForLoginHost that returns different configs based on server
            sdkManager.appConfigForLoginHost = { server ->
                when {
                    server.contains("test.salesforce.com") -> OAuthConfig(
                        consumerKey = "test_consumer_key",
                        redirectUri = "test://redirect",
                        scopes = listOf("api", "test_scope"),
                    )
                    server.contains("login.salesforce.com") -> OAuthConfig(
                        consumerKey = "prod_consumer_key",
                        redirectUri = "prod://redirect",
                        scopes = listOf("api", "prod_scope"),
                    )
                    else -> OAuthConfig(bootConfig)
                }
            }

            // Test with test server
            viewModel.selectedServer.value = "https://test.salesforce.com"
            testDispatcher.scheduler.advanceUntilIdle()
            var loginUrl = viewModel.loginUrl.value!!
            assertTrue("URL should contain test consumer key. URL: $loginUrl",
                loginUrl.contains("test_consumer_key"))
            assertTrue("URL should contain test redirect URI. URL: $loginUrl",
                loginUrl.contains("redirect_uri=test://redirect"))
            assertTrue("URL should contain test scope. URL: $loginUrl",
                loginUrl.contains("test_scope"))

            // Test with production server
            viewModel.selectedServer.value = "https://login.salesforce.com"
            testDispatcher.scheduler.advanceUntilIdle()
            loginUrl = viewModel.loginUrl.value!!
            assertTrue("URL should contain prod consumer key. URL: $loginUrl",
                loginUrl.contains("prod_consumer_key"))
            assertTrue("URL should contain prod redirect URI. URL: $loginUrl",
                loginUrl.contains("redirect_uri=prod://redirect"))
            assertTrue("URL should contain prod scope. URL: $loginUrl",
                loginUrl.contains("prod_scope"))
        } finally {
            sdkManager.appConfigForLoginHost = originalAppConfigForLoginHost
        }
    }

    @Test
    fun generateAuthorizationUrl_HandlesNullScopes_InOAuthConfig() {
        // Set OAuth config with null scopes
        val customConsumerKey = "no_scopes_consumer_key"
        val customRedirectUri = "noscopes://redirect"
        SalesforceSDKManager.getInstance().debugOverrideAppConfig = OAuthConfig(
            consumerKey = customConsumerKey,
            redirectUri = customRedirectUri,
            scopes = null,
        )

        // Trigger URL generation
        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        // Verify the URL is generated correctly without scopes
        val loginUrl = viewModel.loginUrl.value!!
        assertTrue("URL should contain custom consumer key", loginUrl.contains(customConsumerKey))
        assertTrue("URL should contain custom redirect URI",
            loginUrl.contains("redirect_uri=noscopes://redirect"))
        // URL should still be valid even without explicit scopes
        assertTrue("URL should be a valid OAuth URL",
            loginUrl.contains("/services/oauth2/authorize"))
    }

    @Test
    fun reloadWebView_WithFrontDoorBridge_DoesNotReloadUrl() {
        // Set up front door bridge
        val frontDoorUrl = "https://test.salesforce.com/frontdoor.jsp?sid=test_session"
        viewModel.loginWithFrontDoorBridgeUrl(frontDoorUrl, null)

        // Verify front door bridge is active
        assertTrue("isUsingFrontDoorBridge should be true", viewModel.isUsingFrontDoorBridge)
        assertEquals("frontDoorBridgeUrl should be front door URL", frontDoorUrl, viewModel.frontDoorBridgeUrl.value)

        // Precondition: invariant ("frontdoor wins over reload") only holds when the
        // LoginServerManager-selected server is NOT a Welcome Discovery URL.  The Welcome Discovery
        // branch in reloadWebView intentionally runs before the frontdoor short-circuit.
        assertFalse(LoginActivity.isSalesforceWelcomeDiscoveryUrlPath(
            (SalesforceSDKManager.getInstance().loginServerManager.selectedLoginServer?.url ?: "").toUri()))

        // Call reloadWebView
        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        // Verify URL did not change
        assertEquals("frontDoorBridgeUrl should still be front door URL", frontDoorUrl, viewModel.frontDoorBridgeUrl.value)
    }

    @Test
    fun test_givenLoginServerManagerSelectedServerIsWelcomeDiscovery_whenReloadWebView_thenLoginUrlIsDiscoveryMobileUrl() {
        val loginServerManager = SalesforceSDKManager.getInstance().loginServerManager
        loginServerManager.addCustomLoginServer("Welcome", WELCOME_LOGIN_URL)
        // Simulate Phase 2: VM's selectedServer is the discovered My Domain even though
        // LoginServerManager still has Welcome Discovery selected.
        viewModel.selectedServer.value = "https://acme.my.salesforce.com"
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        val resultUri = viewModel.loginUrl.value?.toUri()
        assertNotNull(resultUri)
        assertTrue(LoginActivity.isSalesforceWelcomeDiscoveryMobileUrl(resultUri!!))
        assertEquals(viewModel.oAuthConfig.consumerKey,
            resultUri.getQueryParameter(LoginActivity.SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID))
        assertFalse(viewModel.loginUrl.value!!.contains("/services/oauth2/authorize"))
    }

    @Test
    fun test_givenLoginServerManagerSelectedServerIsNotWelcomeDiscovery_whenReloadWebView_thenLoginUrlIsAuthUrl() {
        // LoginServerManager defaults to Production (login.salesforce.com).
        viewModel.selectedServer.value = "https://login.salesforce.com"
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        val url = viewModel.loginUrl.value
        assertNotNull(url)
        assertTrue(url!!.contains("/services/oauth2/authorize"))
        assertFalse(LoginActivity.isSalesforceWelcomeDiscoveryUrlPath(url.toUri()))
    }

    @Test
    fun test_givenLoginServerManagerSelectedServerIsWelcomeDiscovery_whenIsUsingFrontDoorBridge_andReloadWebView_thenLoginUrlIsDiscoveryMobileUrl() {
        val loginServerManager = SalesforceSDKManager.getInstance().loginServerManager
        loginServerManager.addCustomLoginServer("Welcome", WELCOME_LOGIN_URL)
        val frontdoorUrl = "https://example.my.salesforce.com/secur/frontdoor.jsp?sid=fake"
        viewModel.loginWithFrontDoorBridgeUrl(frontdoorUrl, pkceCodeVerifier = null)
        assertTrue(viewModel.isUsingFrontDoorBridge)
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        val resultUri = viewModel.loginUrl.value?.toUri()
        assertNotNull(resultUri)
        assertTrue(LoginActivity.isSalesforceWelcomeDiscoveryMobileUrl(resultUri!!))
        assertNotEquals(frontdoorUrl, viewModel.loginUrl.value)
    }

    /**
     * Regression guard for the Phase-2 reload bug: when the user is in Phase 2 of the Welcome
     * Discovery flow, viewModel.selectedServer is the discovered My Domain (NOT the Welcome URL),
     * but LoginServerManager retains Welcome as the user's actual server selection.  Reload must
     * return the WebView to Phase 1.
     */
    @Test
    fun test_givenInPhase2OfWelcomeDiscovery_whenReloadWebView_thenLoginUrlReturnsToPhase1() {
        val loginServerManager = SalesforceSDKManager.getInstance().loginServerManager
        loginServerManager.addCustomLoginServer("Welcome", WELCOME_LOGIN_URL)
        // Phase 2 state: VM mirrors the My Domain from applySalesforceWelcomeLoginHintAndHost.
        val myDomainUrl = "https://acme.my.salesforce.com"
        viewModel.selectedServer.value = myDomainUrl
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        val resultUri = viewModel.loginUrl.value?.toUri()
        assertNotNull(resultUri)
        assertEquals("welcome.salesforce.com", resultUri!!.host)
        assertEquals(LoginActivity.SALESFORCE_WELCOME_DISCOVERY_URL_PATH, resultUri.path)
        assertFalse(viewModel.loginUrl.value!!.contains(myDomainUrl))
        assertFalse(viewModel.loginUrl.value!!.contains("/services/oauth2/authorize"))

        // Reload must also realign VM-level selectedServer back to the Welcome URL so the top
        // app bar title (defaultTitleText reads selectedServer.value) and the Compose menu
        // gating ("Login for Admin" hidden when selectedServer is the discovery URL) follow.
        assertEquals(WELCOME_LOGIN_URL, viewModel.selectedServer.value)
    }

    /**
     * Regression guard: reloading while the WebView already shows Welcome Discovery Phase 1.  The
     * discovery URL is deterministic, so the regenerated string is identical to the current one.
     * Because the WebView only reloads when loginUrl changes, reloadWebView must emit an
     * intermediate ABOUT_BLANK so the reassignment is an actual change and the WebView reloads --
     * otherwise the reload button appears to do nothing on Welcome Discovery.
     */
    @Test
    fun test_givenWelcomeDiscoveryAlreadyLoaded_whenReloadWebView_thenLoginUrlEmitsBlankThenDiscoveryUrl() {
        val loginServerManager = SalesforceSDKManager.getInstance().loginServerManager
        loginServerManager.addCustomLoginServer("Welcome", WELCOME_LOGIN_URL)
        // addCustomLoginServer selects the server, which triggers URL generation via LoginUrlSource.
        // Flush it so it does not race the reload below.
        testDispatcher.scheduler.advanceUntilIdle()

        // First reload puts the WebView on the Phase 1 discovery URL.
        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()
        val discoveryUrl = viewModel.loginUrl.value
        assertNotNull(discoveryUrl)
        assertTrue(LoginActivity.isSalesforceWelcomeDiscoveryMobileUrl(discoveryUrl!!.toUri()))

        // Record every subsequent loginUrl emission.
        val emissions = mutableListOf<String?>()
        val observer = Observer<String?> { emissions.add(it) }
        viewModel.loginUrl.observeForever(observer)
        try {
            // Reload again with the identical discovery URL already showing.
            viewModel.reloadWebView()
            testDispatcher.scheduler.advanceUntilIdle()
        } finally {
            viewModel.loginUrl.removeObserver(observer)
        }

        // The blank emission is what forces the WebView to reload despite the unchanged final URL.
        assertTrue("reloadWebView should emit ABOUT_BLANK before the discovery URL", emissions.contains(ABOUT_BLANK))
        assertEquals("loginUrl should settle back on the discovery URL", discoveryUrl, viewModel.loginUrl.value)
    }

    @Test
    fun test_givenConsumerKeyAndAppVersion_whenGenerateSalesforceWelcomeDiscoveryMobileUrl_thenReturnsExpectedUrl() {
        val input = "https://welcome.salesforce.com/discovery".toUri()
        val result = viewModel.generateSalesforceWelcomeDiscoveryMobileUrl(input)

        assertEquals("welcome.salesforce.com", result.host)
        assertEquals("/discovery", result.path)
        assertEquals(viewModel.oAuthConfig.consumerKey,
            result.getQueryParameter(LoginActivity.SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID))
        assertEquals(URLEncoder.encode(SalesforceSDKManager.getInstance().appVersion, "utf8"),
            result.getQueryParameter(LoginActivity.SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_VERSION))
        assertEquals("sfdc://discocallback",
            result.getQueryParameter(LoginActivity.SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CALLBACK_URL))
        // Companion validator round-trip:
        assertTrue(LoginActivity.isSalesforceWelcomeDiscoveryMobileUrl(result))
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated useWebServerAuthentication flag.
    fun reloadWebView_WithUserAgentFlow_SetsAboutBlankFirst() {
        try {
            // Set to User Agent Flow (not Web Server Flow)
            SalesforceSDKManager.getInstance().useWebServerAuthentication = false

            // Ensure we're not using front door bridge
            assertFalse("isUsingFrontDoorBridge should be false", viewModel.isUsingFrontDoorBridge)

            // Get initial URL
            val initialUrl = viewModel.loginUrl.value
            assertNotNull("Initial URL should not be null", initialUrl)
            assertNotEquals("Initial URL should not be ABOUT_BLANK", ABOUT_BLANK, initialUrl)

            // Call reloadWebView
            viewModel.reloadWebView()

            // Verify URL was set to ABOUT_BLANK for User Agent Flow
            assertEquals("loginUrl should be set to ABOUT_BLANK for User Agent Flow",
                ABOUT_BLANK, viewModel.loginUrl.value)

            // Advance the coroutine to generate the new URL
            testDispatcher.scheduler.advanceUntilIdle()

            // Verify a new URL was generated
            val newUrl = viewModel.loginUrl.value
            assertNotNull("New URL should not be null", newUrl)
            assertNotEquals("New URL should not be ABOUT_BLANK", ABOUT_BLANK, newUrl)
            assertNotEquals("New URL should be different from initial", initialUrl, newUrl)
        } finally {
            SalesforceSDKManager.getInstance().useWebServerAuthentication = true
        }
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated useWebServerAuthentication flag.
    fun reloadWebView_WithWebServerFlow_DoesNotSetAboutBlank() {
        assert(SalesforceSDKManager.getInstance().useWebServerAuthentication)
        // Ensure we're not using front door bridge
        assertFalse("isUsingFrontDoorBridge should be false", viewModel.isUsingFrontDoorBridge)

        // Get initial URL
        val initialUrl = viewModel.loginUrl.value
        assertNotNull("Initial URL should not be null", initialUrl)

        // Call reloadWebView
        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        // Verify URL was NOT set to ABOUT_BLANK for Web Server Flow
        assertNotEquals("loginUrl should NOT be ABOUT_BLANK for Web Server Flow",
            ABOUT_BLANK, viewModel.loginUrl.value)

        // Verify a new URL was generated with different code challenge
        val newUrl = viewModel.loginUrl.value
        assertNotNull("New URL should not be null", newUrl)
        assertNotEquals("New URL should not be ABOUT_BLANK", ABOUT_BLANK, newUrl)
        assertNotEquals("New URL should be different from initial (different code challenge)",
            initialUrl, newUrl)
    }

    @Test
    fun reloadWebView_WithNullSelectedServer_DoesNothing() {
        val initialUrl = "test"
        viewModel.loginUrl.value = initialUrl

        // Set selectedServer to null
        viewModel.selectedServer.value = null
        testDispatcher.scheduler.advanceUntilIdle()

        // Call reloadWebView
        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        // Verify URL did not change
        assertEquals("loginUrl should not change when selectedServer is null",
            initialUrl, viewModel.loginUrl.value)
    }

    @Test
    fun generateAuthorizationUrl_UsesBootConfig_WhenAppConfigForLoginHostReturnsNull() {
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalAppConfigForLoginHost = sdkManager.appConfigForLoginHost

        try {
            // Ensure debugOverrideAppConfig is null
            sdkManager.debugOverrideAppConfig = null

            // Set appConfigForLoginHost to return null
            sdkManager.appConfigForLoginHost = { _ -> null }

            // Trigger URL generation
            viewModel.reloadWebView()
            testDispatcher.scheduler.advanceUntilIdle()

            // Verify the URL contains the boot config values (fallback)
            val loginUrl = viewModel.loginUrl.value!!
            assertTrue("URL should contain boot config consumer key when appConfigForLoginHost returns null",
                loginUrl.contains(bootConfig.remoteAccessConsumerKey))
            assertTrue("URL should contain boot config redirect URI when appConfigForLoginHost returns null",
                loginUrl.contains("redirect_uri=${bootConfig.oauthRedirectURI}"))

            // Verify boot config scopes are present
            bootConfig.oauthScopes.forEach { scope ->
                assertTrue("URL should contain boot config scope '$scope' when appConfigForLoginHost returns null",
                    loginUrl.contains(scope))
            }
        } finally {
            sdkManager.appConfigForLoginHost = originalAppConfigForLoginHost
        }
    }

    // region useWebServerFlow Tests

    /**
     * Verifies OAuth browser authorization flow selection from the captured
     * appAttestationEnabled value when the SDK value changes during URL
     * construction.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test
    @Suppress("DEPRECATION") // Pins the independent legacy flow preference.
    fun test_givenGateChangesDuringUrlGeneration_whenSelectingFlow_thenAttemptSnapshotIsUsed() = runBlocking {
        for (initialGate in listOf(true, false)) {
            var gate = initialGate
            val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
            every { sdkManager.appAttestationEnabled } answers { gate }
            every { sdkManager.useWebServerAuthentication } returns false
            every { sdkManager.isBrowserLoginEnabled } returns false
            every { sdkManager.useDPoP } returns false
            every { sdkManager.useHybridAuthentication } answers {

                /*
                 * The first OAuth authorization URL is built after the browser
                 * attempt captures appAttestationEnabled.
                 */
                gate = !initialGate
                false
            }
            coEvery { sdkManager.resolveOAuthConfigForLoginServer(any()) } returns OAuthConfig(
                consumerKey = "synthetic-client",
                redirectUri = "synthetic://callback",
                scopes = listOf("api"),
            )
            val freshViewModel = LoginViewModel(bootConfig, backgroundContext = testDispatcher)
            freshViewModel.generateAuthorizationUrl(
                "https://token.example", sdkManager, Unconfined,
            )
            assertEquals(!initialGate, gate)
            assertEquals(
                if (initialGate) "code" else "token",
                freshViewModel.loginUrl.value?.toUri()?.getQueryParameter("response_type"),
            )
        }
    }

    /**
     * Verifies redirect and telemetry flow selection remains consistent with
     * the generated authorization URL after App Attestation enablement changes.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test
    @Suppress("DEPRECATION") // Pins the independent legacy flow preference.
    fun test_givenGateChangesAfterAuthorization_whenRoutingRedirect_thenCapturedFlowIsUsed() = runBlocking {
        for (initialGate in listOf(true, false)) {
            var gate = initialGate
            val manager = mockk<SalesforceSDKManager>(relaxed = true)
            every { manager.appAttestationEnabled } answers { gate }
            every { manager.useWebServerAuthentication } returns false
            every { manager.isBrowserLoginEnabled } returns false
            every { manager.useDPoP } returns false
            coEvery { manager.resolveOAuthConfigForLoginServer(any()) } returns OAuthConfig(
                consumerKey = "synthetic-client",
                redirectUri = "synthetic://callback",
                scopes = listOf("api"),
            )
            val model = LoginViewModel(bootConfig, backgroundContext = testDispatcher)
            model.generateAuthorizationUrl("https://token.example", manager, Unconfined)
            assertEquals(
                if (initialGate) "code" else "token",
                model.loginUrl.value?.toUri()?.getQueryParameter("response_type"),
            )
            gate = !initialGate
            assertEquals(initialGate, model.useWebServerFlow(manager))
            model.generateAuthorizationUrl("https://token.example", manager, Unconfined)
            assertEquals(!initialGate, model.useWebServerFlow(manager))
        }
    }

    /**
     * Verifies pending and cancelled OAuth URL replacements retain the flow,
     * OAuth configuration, PKCE verifier and token server of the published
     * authorization URL.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test
    @Suppress("DEPRECATION") // Pins the independent legacy flow preference.
    fun test_givenPendingUrlReplacement_whenPublishedOrCancelled_thenAuthorizationStateMatchesUrl() = runBlocking {
        for (initialGate in listOf(true, false)) {
            for (cancelReplacement in listOf(false, true)) {
                var gate = initialGate
                val manager = mockk<SalesforceSDKManager>(relaxed = true)
                every { manager.appAttestationEnabled } answers { gate }
                every { manager.useWebServerAuthentication } returns false
                every { manager.isBrowserLoginEnabled } returns false
                every { manager.useDPoP } returns false
                coEvery { manager.resolveOAuthConfigForLoginServer(any()) } answers {
                    val host = firstArg<String>().toUri().host
                    OAuthConfig(
                        consumerKey = "synthetic-$host",
                        redirectUri = "synthetic://$host",
                        scopes = listOf("api"),
                    )
                }
                val model = LoginViewModel(bootConfig, backgroundContext = testDispatcher)
                model.selectedServer.value = "https://original.example"
                model.generateAuthorizationUrl("https://original.example", manager, Unconfined)
                val originalUrl = model.loginUrl.value
                val originalBrowserUrl = model.browserCustomTabUrl.value
                val originalConfig = model.oAuthConfig
                val originalVerifier = model.codeVerifier
                val background = StandardTestDispatcher(TestCoroutineScheduler())
                gate = !initialGate
                model.selectedServer.value = "https://replacement.example"
                val replacement = CoroutineScope(testDispatcher).launch {
                    model.generateAuthorizationUrl("https://replacement.example", manager, background)
                }
                try {
                    testDispatcher.scheduler.runCurrent()
                    background.scheduler.runCurrent()

                    // Hold the replacement result before main publication.
                    assertEquals(originalUrl, model.loginUrl.value)
                    assertEquals(originalBrowserUrl, model.browserCustomTabUrl.value)
                    assertEquals(initialGate, model.useWebServerFlow(manager))
                    assertSame(originalConfig, model.oAuthConfig)
                    assertEquals(originalVerifier, model.codeVerifier)
                    assertCodeExchangeDestination(model, "https://original.example")
                    if (cancelReplacement) replacement.cancel()
                    testDispatcher.scheduler.runCurrent()
                    if (cancelReplacement) {
                        assertEquals(originalUrl, model.loginUrl.value)
                        assertEquals(originalBrowserUrl, model.browserCustomTabUrl.value)
                        assertEquals(initialGate, model.useWebServerFlow(manager))
                        assertSame(originalConfig, model.oAuthConfig)
                        assertEquals(originalVerifier, model.codeVerifier)
                    } else {
                        assertTrue(replacement.isCompleted)
                        assertFalse(replacement.isCancelled)
                        assertEquals(!initialGate, model.useWebServerFlow(manager))
                        assertEquals("replacement.example", model.loginUrl.value?.toUri()?.host)
                        assertEquals(
                            if (initialGate) "token" else "code",
                            model.loginUrl.value?.toUri()?.getQueryParameter("response_type"),
                        )
                        assertEquals(model.oAuthConfig.consumerKey,
                            model.loginUrl.value?.toUri()?.getQueryParameter("client_id"))
                        assertEquals(getSHA256Hash(model.codeVerifier),
                            model.browserCustomTabUrl.value?.toUri()?.getQueryParameter("code_challenge"))
                        assertNotEquals(originalVerifier, model.codeVerifier)
                    }
                    assertCodeExchangeDestination(model, if (cancelReplacement) {
                        "https://original.example"
                    } else "https://replacement.example")
                } finally {
                    replacement.cancel()
                    testDispatcher.scheduler.runCurrent()
                }
            }
        }
    }

    /**
     * Verifies replacement OAuth URL observers see authentication-type
     * telemetry for the replacement's captured flow, including Login Options
     * changes between User-Agent Flow and Web Server Flow.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test
    @Suppress("DEPRECATION") // Exercises the independent Login Options flag.
    fun test_givenLoginOptionsFlowChange_whenUrlIsPublished_thenAuthTypeTelemetryMatchesUrl() = runBlocking {
        val manager = SalesforceSDKManager.getInstance()
        val previousFlow = manager.useWebServerAuthentication
        val previousHybrid = manager.useHybridAuthentication
        val previousGate = manager.appAttestationEnabled
        val markers = listOf(FEATURE_AUTH_TYPE_NATIVE,
            FEATURE_AUTH_TYPE_USER_AGENT_HYBRID, FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID,
            FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID, FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID)
        val previousMarkers = markers.associateWith(manager::isGlobalFeatureRegistered)
        try {
            manager.appAttestationEnabled = false
            for (hybrid in listOf(false, true)) {
                for (initialFlow in listOf(false, true)) {
                    manager.useHybridAuthentication = hybrid
                    manager.useWebServerAuthentication = initialFlow
                    val model = LoginViewModel(bootConfig, backgroundContext = testDispatcher)
                    lateinit var activity: LoginActivity
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        activity = object : LoginActivity() {
                            /**
                             * The controlled OAuth URL generation model.
                             *
                             * This is for test purposes only and not intended
                             * for production use.
                             */
                            override val viewModel = model
                        }
                    }
                    model.generateAuthorizationUrl("https://telemetry.example", manager, Unconfined)
                    activity.registerAuthTypeFeatureGlobal()
                    val oldMarker = if (initialFlow) {
                        if (hybrid) FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID else FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID
                    } else if (hybrid) FEATURE_AUTH_TYPE_USER_AGENT_HYBRID else FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID
                    val newMarker = if (initialFlow) {
                        if (hybrid) FEATURE_AUTH_TYPE_USER_AGENT_HYBRID else FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID
                    } else if (hybrid) FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID else FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID
                    val originalUrl = model.browserCustomTabUrl.value
                    model.onWebViewUrlReady = activity::registerAuthTypeFeatureGlobal
                    manager.useWebServerAuthentication = !initialFlow
                    activity.registerAuthTypeFeatureGlobal()
                    assertTrue(manager.isGlobalFeatureRegistered(oldMarker))
                    var observedReplacement = false
                    val observer = Observer<String> { url ->
                        if (url != originalUrl) {
                            observedReplacement = true
                            assertTrue("Replacement URL must publish its auth-type marker",
                                manager.isGlobalFeatureRegistered(newMarker))
                            assertFalse(manager.isGlobalFeatureRegistered(oldMarker))
                        }
                    }
                    model.browserCustomTabUrl.observeForever(observer)
                    try {
                        model.generateAuthorizationUrl("https://telemetry.example", manager, Unconfined)
                        assertTrue(observedReplacement)
                    } finally {
                        model.browserCustomTabUrl.removeObserver(observer)
                    }
                }
            }
        } finally {
            manager.useWebServerAuthentication = previousFlow
            manager.useHybridAuthentication = previousHybrid
            manager.appAttestationEnabled = previousGate
            previousMarkers.forEach { (marker, registered) ->
                if (registered) manager.registerUsedAppFeature(marker)
                else manager.unregisterUsedAppFeature(marker)
            }
        }
    }

    /**
     * Verifies a custom tab selected at URL publication retains Web Server Flow
     * for redirect routing when browser login changes during URL generation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test
    @Suppress("DEPRECATION") // Pins the independent legacy flow preference.
    fun test_givenBrowserEnabledBeforePublication_whenCustomTabLaunches_thenRedirectUsesWebServerFlow() = runBlocking {
        var browserEnabled = false
        val manager = mockk<SalesforceSDKManager>(relaxed = true)
        every { manager.appAttestationEnabled } returns false
        every { manager.useWebServerAuthentication } returns false
        every { manager.isBrowserLoginEnabled } answers { browserEnabled }
        every { manager.useDPoP } returns false
        coEvery { manager.resolveOAuthConfigForLoginServer(any()) } returns OAuthConfig(
            consumerKey = "synthetic-client",
            redirectUri = "synthetic://callback",
            scopes = listOf("api"),
        )
        val model = LoginViewModel(bootConfig, backgroundContext = testDispatcher)
        model.generateAuthorizationUrl("https://original.example", manager, Unconfined)
        assertFalse(model.useWebServerFlow(manager))
        var webViewReady = false
        model.onWebViewUrlReady = { webViewReady = true }
        var launchedUrl: String? = null
        model.onBrowserCustomTabReady = { url, _ -> launchedUrl = url }
        val background = StandardTestDispatcher(TestCoroutineScheduler())
        val generation = CoroutineScope(testDispatcher).launch {
            model.generateAuthorizationUrl("https://replacement.example", manager, background)
        }
        try {
            testDispatcher.scheduler.runCurrent()
            background.scheduler.runCurrent()
            browserEnabled = true
            testDispatcher.scheduler.runCurrent()
            assertTrue(generation.isCompleted)
            assertFalse(generation.isCancelled)
            assertEquals(ABOUT_BLANK, model.loginUrl.value)
            assertFalse(webViewReady)
            assertEquals("replacement.example", launchedUrl?.toUri()?.host)
            assertEquals("code", launchedUrl?.toUri()?.getQueryParameter("response_type"))
            assertTrue(model.useWebServerFlow(manager))
        } finally {
            generation.cancel()
            testDispatcher.scheduler.runCurrent()
        }
    }

    /**
     * Verifies selection of OAuth Web Server Flow when App Attestation is the
     * only authentication setting requiring that flow.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated useWebServerAuthentication flag.
    fun useWebServerFlow_ReturnsTrue_WhenAppAttestationEnabled() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.appAttestationEnabled } returns true
        every { sdkManager.useWebServerAuthentication } returns false
        every { sdkManager.isBrowserLoginEnabled } returns false

        val freshViewModel = LoginViewModel(bootConfig)
        assertTrue(freshViewModel.useWebServerFlow(sdkManager))
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated useWebServerAuthentication flag.
    fun useWebServerFlow_ReturnsFalse_WhenNoAttestationAndWebServerAuthDisabled() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.appAttestationEnabled } returns false
        every { sdkManager.useWebServerAuthentication } returns false
        every { sdkManager.isBrowserLoginEnabled } returns false

        val freshViewModel = LoginViewModel(bootConfig)
        assertFalse(freshViewModel.useWebServerFlow(sdkManager))
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated useWebServerAuthentication flag.
    fun useWebServerFlow_ReturnsTrue_WhenUseWebServerAuthenticationIsTrue() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.useWebServerAuthentication } returns true
        every { sdkManager.isBrowserLoginEnabled } returns false
        every { sdkManager.appAttestationEnabled } returns false

        val freshViewModel = LoginViewModel(bootConfig)
        assertTrue(freshViewModel.useWebServerFlow(sdkManager))
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated useWebServerAuthentication flag.
    fun useWebServerFlow_ReturnsTrue_WhenBrowserLoginIsEnabled() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.useWebServerAuthentication } returns false
        every { sdkManager.isBrowserLoginEnabled } returns true
        every { sdkManager.appAttestationEnabled } returns false

        val freshViewModel = LoginViewModel(bootConfig)
        assertTrue(freshViewModel.useWebServerFlow(sdkManager))
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated useWebServerAuthentication flag.
    fun useWebServerFlow_ReturnsTrue_WhenSingleServerCustomTabActivity() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        every { sdkManager.useWebServerAuthentication } returns false
        every { sdkManager.isBrowserLoginEnabled } returns false
        every { sdkManager.appAttestationEnabled } returns false

        val freshViewModel = object : LoginViewModel(bootConfig) {
            override val singleServerCustomTabActivity = true
        }
        assertTrue(freshViewModel.useWebServerFlow(sdkManager))
    }

    @Test
    fun useWebServerFlow_ReturnsTrue_WhenUsingFrontDoorBridgeWithCodeVerifier() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        val freshViewModel = LoginViewModel(bootConfig)
        freshViewModel.loginWithFrontDoorBridgeUrl(
            "https://test.salesforce.com/frontdoor.jsp?sid=test_session",
            pkceCodeVerifier = "__VERIFIER__",
        )

        assertTrue(freshViewModel.useWebServerFlow(sdkManager))
    }

    @Test
    fun useWebServerFlow_ReturnsFalse_WhenUsingFrontDoorBridgeWithoutCodeVerifier() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        val freshViewModel = LoginViewModel(bootConfig)
        freshViewModel.loginWithFrontDoorBridgeUrl(
            "https://test.salesforce.com/frontdoor.jsp?sid=test_session",
            pkceCodeVerifier = null,
        )

        assertFalse(freshViewModel.useWebServerFlow(sdkManager))
    }

    @Test
    fun useWebServerFlow_UsesDefaultSdkManager_WhenNoParameterProvided() {
        val freshViewModel = LoginViewModel(bootConfig)
        assertTrue(freshViewModel.useWebServerFlow())
    }

    // endregion

    @Test
    fun loginViewModel_applyPendingLoginServer_returns_onNullPendingLoginServer() {

        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)

        viewModel.applyPendingServer(sdkManager = sdkManager, pendingLoginServer = null)
        assert(viewModel.previousPendingServer == null)
        verify(exactly = 0) { sdkManager.fetchAuthenticationConfiguration(any(), any(), any()) }
    }

    @Test
    fun loginViewModel_applyPendingLoginServer_setsSelectedServer_whenSingleServerCustomTabActivity() {

        val viewModel = object : LoginViewModel(bootConfig) {
            override val singleServerCustomTabActivity = true
        }

        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        val exampleUrl = "https://www.example.com" // IETF-Reserved Test Domain

        viewModel.applyPendingServer(sdkManager = sdkManager, pendingLoginServer = exampleUrl)

        assert(viewModel.previousPendingServer == exampleUrl)
        assert(viewModel.selectedServer.value == exampleUrl)
        verify(exactly = 0) { sdkManager.fetchAuthenticationConfiguration(any(), any(), any()) }
    }

    @Test
    fun loginViewModel_applyPendingLoginServer_setsSelectedServerWithFetchedAuthConfig() {

        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        val callbackSlot = slot<() -> Unit>()
        every { sdkManager.fetchAuthenticationConfiguration(any(), any(), capture(callbackSlot)) } answers {
            callbackSlot.captured.invoke()
            mockk<Job>()
        }
        val exampleUrl = "https://www.example.com" // IETF-Reserved Test Domain

        val job = mockk<Job>(relaxed = true)
        viewModel.authenticationConfigurationFetchJob = job
        viewModel.applyPendingServer(sdkManager = sdkManager, pendingLoginServer = exampleUrl)

        assert(viewModel.previousPendingServer == exampleUrl)
        assert(viewModel.selectedServer.value == exampleUrl)
        verify(exactly = 1) {
            sdkManager.fetchAuthenticationConfiguration(
                httpAccess = any(),
                loginServerUrl = exampleUrl,
                completion = any(),
            )
        }
        verify(exactly = 1) { job.cancel() }
    }

    // region Re-select Tests (W-23731759 — fix the re-select no-op)

    @Test
    fun test_reselectWelcomeDiscoveryUrl_stillReloadsWebView() {
        // Regression guard: the order-sensitive Welcome Discovery else-if branch in the picker's
        // onNewLoginServerSelected must remain untouched by the re-select fix.
        val loginServerManager = SalesforceSDKManager.getInstance().loginServerManager
        loginServerManager.addCustomLoginServer("Welcome", WELCOME_LOGIN_URL)
        loginServerManager.selectedLoginServer = LoginServer("Welcome", WELCOME_LOGIN_URL, false)
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(LoginActivity.isSalesforceWelcomeDiscoveryUrlPath(WELCOME_LOGIN_URL.toUri()))

        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        val resultUri = viewModel.loginUrl.value?.toUri()
        assertNotNull(resultUri)
        assertTrue(LoginActivity.isSalesforceWelcomeDiscoveryMobileUrl(resultUri!!))
    }

    @Test
    fun test_applyPendingServer_authConfigTimeout_clearsLoading() {
        // fetchAuthenticationConfiguration always invokes its completion, even when its internal
        // withTimeoutOrNull(5s) times out (production code calls completion.invoke() outside the
        // timeout block). Simulate that by having the mocked fetch invoke completion without
        // resolving anything else, and assert applyPendingServer still resolves (posts
        // selectedServer) instead of leaving the caller-set loading spinner hanging forever.
        val exampleUrl = "https://www.example.com"
        viewModel.loading.value = true

        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        val callbackSlot = slot<() -> Unit>()
        every { sdkManager.fetchAuthenticationConfiguration(any(), any(), capture(callbackSlot)) } answers {
            // Simulate the timeout path: the internal fetch work is skipped, but completion
            // still fires unconditionally, exactly like the production withTimeoutOrNull wrapper.
            callbackSlot.captured.invoke()
            mockk<Job>()
        }

        viewModel.applyPendingServer(sdkManager = sdkManager, pendingLoginServer = exampleUrl)
        testDispatcher.scheduler.advanceUntilIdle()

        // The fetch's completion resolved and posted the selected server — the flow is not stuck,
        // so the caller-set loading spinner will be cleared downstream (onPageFinished) rather
        // than hanging indefinitely.
        assertEquals(exampleUrl, viewModel.selectedServer.value)
    }

    @Test
    fun test_applyPendingServer_rapidDoubleApply_singleLaunch() {
        // Applying a pending server twice in quick succession must cancel the prior in-flight fetch
        // job so only a single completion ultimately drives selectedServer/generateAuthorizationUrl.
        val exampleUrl = "https://www.example.com"

        val firstJob = mockk<Job>(relaxed = true)
        viewModel.authenticationConfigurationFetchJob = firstJob

        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        val secondJob = mockk<Job>(relaxed = true)
        every { sdkManager.fetchAuthenticationConfiguration(any(), any(), any()) } returns secondJob

        // First tap: starts a fetch, cancelling nothing (no prior job set by this call).
        viewModel.applyPendingServer(sdkManager = sdkManager, pendingLoginServer = exampleUrl)
        verify(exactly = 1) { firstJob.cancel() }
        assertEquals(secondJob, viewModel.authenticationConfigurationFetchJob)

        // Second, rapid re-tap: must cancel the job started by the first tap before starting a
        // new one.
        val thirdJob = mockk<Job>(relaxed = true)
        every { sdkManager.fetchAuthenticationConfiguration(any(), any(), any()) } returns thirdJob
        viewModel.applyPendingServer(sdkManager = sdkManager, pendingLoginServer = exampleUrl)

        verify(exactly = 1) { secondJob.cancel() }
        assertEquals(thirdJob, viewModel.authenticationConfigurationFetchJob)
        verify(exactly = 2) { sdkManager.fetchAuthenticationConfiguration(any(), any(), any()) }
    }

    @Test
    fun test_reselect_overLivePage_regeneratesDespiteSameHost() {
        // The primary hang regression: when the picker is opened over an already-loaded login
        // page, loginUrl already holds the selected server's host.  Re-posting selectedServer
        // through LoginUrlSource would be swallowed by its same-host guard, so
        // generateAuthorizationUrl would never run and the loading spinner (only cleared by
        // onPageFinished) would hang forever.  Routing the re-select through reloadWebView instead
        // calls generateAuthorizationUrl directly, so the auth URL is regenerated despite the
        // unchanged host and the spinner is owned start-to-finish by generateAuthorizationUrl.
        val currentServerUrl = viewModel.selectedServer.value!!
        // Precondition: loginUrl host matches the selected server (opened over a live page, not
        // about:blank) — exactly the state where the same-host guard would otherwise swallow a
        // re-posted selectedServer.
        assertEquals(currentServerUrl.toUri().host, viewModel.loginUrl.value!!.toUri().host)
        val originalCodeChallenge = getSHA256Hash(viewModel.codeVerifier)

        viewModel.reloadWebView()
        testDispatcher.scheduler.advanceUntilIdle()

        // Regeneration happened (fresh code challenge) despite the unchanged host — the reload was
        // NOT swallowed, so the spinner will clear downstream instead of hanging.
        assertNotEquals(originalCodeChallenge, getSHA256Hash(viewModel.codeVerifier))
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated forceAdvancedAuthentication flag.
    fun test_shouldShowBackButton_isFlagIndependent() {
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalForceAdvancedAuth = sdkManager.forceAdvancedAuthentication
        try {
            sdkManager.forceAdvancedAuthentication = true
            val shouldShowWithFlagOn = viewModel.shouldShowBackButton

            sdkManager.forceAdvancedAuthentication = false
            val shouldShowWithFlagOff = viewModel.shouldShowBackButton

            assertEquals(
                "shouldShowBackButton must not depend on forceAdvancedAuthentication",
                shouldShowWithFlagOn,
                shouldShowWithFlagOff,
            )
        } finally {
            sdkManager.forceAdvancedAuthentication = originalForceAdvancedAuth
        }
    }

    /**
     * Builds a [LoginViewModel] whose [SalesforceSDKManager] is a spy that
     * reports the app is using Native Login, so the WebView LoginActivity is
     * the dismissible fallback, then runs [block] against it. The spy also
     * reports no authenticated users, so the fallback scenario is deterministic
     * regardless of any account state other suite tests leave on the shared
     * SalesforceSDKManager singleton. [configureSpy] may further stub the spy
     * (e.g. a locked biometric manager) before the view model is constructed.
     * The object mock is always torn down.
     */
    private fun withNativeLoginFallbackViewModel(
        configureSpy: (SalesforceSDKManager) -> Unit = {},
        block: (LoginViewModel) -> Unit,
    ) {
        val spySdkManager = spyk(SalesforceSDKManager.getInstance())
        // Any non-null Activity class works; only nativeLoginActivity's
        // nullness gates the fallback, and its concrete type is never read.
        every { spySdkManager.nativeLoginActivity } returns LoginActivity::class.java
        // Pin the no-authenticated-users precondition on the spy rather than
        // asserting on the shared singleton, which sibling tests can pollute.
        every { spySdkManager.userAccountManager.authenticatedUsers } returns emptyList()
        configureSpy(spySdkManager)
        mockkObject(SalesforceSDKManager)
        try {
            every { SalesforceSDKManager.getInstance() } returns spySdkManager
            block(
                LoginViewModel(
                    bootConfig = bootConfig,
                    backgroundContext = testDispatcher,
                )
            )
        } finally {
            unmockkObject(SalesforceSDKManager)
        }
    }

    /**
     * When the app uses Native Login, the WebView LoginActivity is a
     * dismissible fallback whose hardware-back already finishes and returns to
     * the native login activity. The visible back affordance must be shown to
     * match — even with no authenticated users — so the user is never stranded
     * on the fallback WebView.
     */
    @Test
    fun test_shouldShowBackButton_isTrueForNativeLoginFallbackWithNoUsers() {
        withNativeLoginFallbackViewModel { nativeLoginViewModel ->
            assertTrue(
                "Back button must be shown for the Native Login WebView fallback.",
                nativeLoginViewModel.shouldShowBackButton,
            )
        }
    }

    /**
     * The Native Login fallback back affordance must still yield to the
     * biometric lock — a locked user must authenticate rather than navigate
     * back. The helper pins the no-authenticated-users precondition, so the
     * only branch that could show the button is the Native Login one, proving
     * the biometric lock takes precedence over it.
     */
    @Test
    fun test_shouldShowBackButton_isFalseForNativeLoginFallbackWhenBiometricLocked() {
        val lockedBioAuthManager = mockk<BiometricAuthenticationManager> {
            every { locked } returns true
        }
        withNativeLoginFallbackViewModel(
            configureSpy = { spy ->
                every { spy.biometricAuthenticationManager } returns lockedBioAuthManager
            },
        ) { nativeLoginViewModel ->
            assertFalse(
                "Back button must remain hidden while biometric-locked, even for Native Login.",
                nativeLoginViewModel.shouldShowBackButton,
            )
        }
    }

    // endregion

    @Test
    fun loginViewModel_isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin_returnsFalseOnNullPreviousPendingLoginServer() {

        val exampleUrl = "https://www.example.com" // IETF-Reserved Test Domain

        viewModel.previousPendingServer = null
        assertFalse(viewModel.isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin(exampleUrl.toUri()))
    }

    @Test
    fun loginViewModel_isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin_returnsFalseOnUnparsablePreviousPendingLoginServer() {

        val exampleUrl = "https://www.example.com" // IETF-Reserved Test Domain

        viewModel.previousPendingServer = "_invalid_uri_"
        assertFalse(viewModel.isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin(exampleUrl.toUri()))
    }

    @Test
    fun loginViewModel_isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin_returnsTrueOnSwitchToDefault() {

        val exampleUrl = "https://www.example.com" // IETF-Reserved Test Domain

        viewModel.previousPendingServer = WELCOME_LOGIN_URL
        assertTrue(viewModel.isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin(exampleUrl.toUri()))
    }

    @Test
    fun loginViewModel_isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin_returnsFalseOnSwitchToWelcome() {

        val exampleUrl = "https://www.example.com" // IETF-Reserved Test Domain

        viewModel.previousPendingServer = exampleUrl
        assertFalse(viewModel.isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin(WELCOME_LOGIN_URL.toUri()))
    }

    @Test
    fun loginViewModel_isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin_returnsFalseSwitchBetweenDefaultLoginUrls() {

        val exampleUrl = "https://www.example.com" // IETF-Reserved Test Domain

        viewModel.previousPendingServer = "https://other.example.com" // IETF-Reserved Test Domain
        assertFalse(viewModel.isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin(exampleUrl.toUri()))
    }

    @Test
    fun loginViewModel_isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin_returnsFalseSwitchBetweenWelcomeLoginUrls() {

        viewModel.previousPendingServer = WELCOME_LOGIN_URL
        assertFalse(viewModel.isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin(WELCOME_LOGIN_URL.toUri()))
    }

    @Test
    fun loginViewModel_pendingServerObserver_setsPendingServer() {

        val value = LoginServer("Example", "https://www.example.com", true) // IETF-Reserved Test Domain

        val viewModel = mockk<LoginViewModel>(relaxed = true)
        val pendingServer = mockk<MediatorLiveData<String>>(relaxed = true)
        every { pendingServer.value } returns null
        every { viewModel.pendingServer } returns pendingServer
        val observer = viewModel.PendingServerSource(viewModel)

        observer.onChanged(value)

        verify(exactly = 1) { pendingServer.value = value.url }
    }

    @Test
    fun loginViewModel_pendingServerObserver_reloadsWebViewOnRepeatValue() {

        val value = LoginServer("Example", "https://www.example.com", true) // IETF-Reserved Test Domain

        val viewModel = mockk<LoginViewModel>(relaxed = true)
        val pendingServer = mockk<MediatorLiveData<String>>(relaxed = true)
        every { pendingServer.value } returns value.url
        every { viewModel.pendingServer } returns pendingServer
        val observer = viewModel.PendingServerSource(viewModel)

        observer.onChanged(value)

        verify(exactly = 1) { viewModel.reloadWebView() }
    }

    @Test
    fun loginViewModel_loginUrlObserver_generatesUrlForNewServer() = runTest {

        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher)

        val viewModel = mockk<LoginViewModel>(relaxed = true)
        val loginUrl = mockk<MediatorLiveData<String>>(relaxed = true)
        every { loginUrl.value } returns null
        every { viewModel.loginUrl } returns loginUrl
        val observer = viewModel.LoginUrlSource(viewModel, scope)

        val valueNew = "https://www.example.com" // IETF-Reserved Test Domain
        observer.onChanged(valueNew)

        advanceUntilIdle()

        coVerify(exactly = 1) {
            viewModel.generateAuthorizationUrl(
                server = valueNew,
                any(),
                any(),
            )
        }
    }

    @Test
    fun loginViewModel_loginUrlObserver_generatesUrlWhenHostChanges() = runTest {

        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher)

        val viewModel = mockk<LoginViewModel>(relaxed = true)
        val loginUrl = mockk<MediatorLiveData<String>>(relaxed = true)
        // loginUrl currently has a URL with host "other.example.com"
        every { loginUrl.value } returns "https://other.example.com/services/oauth2/authorize?display=touch"
        every { viewModel.loginUrl } returns loginUrl
        val observer = viewModel.LoginUrlSource(viewModel, scope)

        val valueNew = "https://www.example.com" // IETF-Reserved Test Domain
        observer.onChanged(valueNew)

        advanceUntilIdle()

        coVerify(exactly = 1) {
            viewModel.generateAuthorizationUrl(
                server = valueNew,
                any(),
                any(),
            )
        }
    }

    @Test
    fun loginViewModel_loginUrlObserver_ignoresWhenSameHost() = runTest {

        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher)

        val viewModel = mockk<LoginViewModel>(relaxed = true)
        val loginUrl = mockk<MediatorLiveData<String>>(relaxed = true)
        // loginUrl currently has a URL with host "www.example.com"
        every { loginUrl.value } returns "https://www.example.com/services/oauth2/authorize?display=touch"
        every { viewModel.loginUrl } returns loginUrl
        val observer = viewModel.LoginUrlSource(viewModel, scope)

        // Same host
        observer.onChanged("https://www.example.com")

        advanceUntilIdle()

        coVerify(exactly = 0) {
            viewModel.generateAuthorizationUrl(any(), any(), any())
        }
    }

    @Test
    fun loginViewModel_loginUrlObserver_ignoresNull() = runTest {

        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher)

        val viewModel = mockk<LoginViewModel>(relaxed = true)
        val loginUrl = mockk<MediatorLiveData<String>>(relaxed = true)
        every { loginUrl.value } returns "https://other.example.com/services/oauth2/authorize"
        every { viewModel.loginUrl } returns loginUrl
        val observer = viewModel.LoginUrlSource(viewModel, scope)

        observer.onChanged(null)

        advanceUntilIdle()

        coVerify(exactly = 0) {
            viewModel.generateAuthorizationUrl(any(),
                any(),
                any(),
            )
        }
    }

    @Test
    fun loginViewModel_buildAccountName_returnsExpectedValue() {

        // IETF-Reserved Test Domain
        assertEquals(viewModel.buildAccountName("Example@Example.com", "https://www.example.com"), "Example@Example.com (https://www.example.com) (SalesforceSDKTest)")
    }

    @Test
    fun loginViewModel_consumerKey_returnsExpectedValue() {

        assertEquals("__CONSUMER_KEY__", viewModel.consumerKey)
    }

    @Test
    fun loginViewModel_consumerKey_returnsClientIdWhenDifferentThanConsumerKey() {

        viewModel.clientId = "__CLIENT_ID__"
        assertEquals("__CLIENT_ID__", viewModel.consumerKey)
    }

    @Test
    fun loginViewModel_getValidServerUrl_returns() {

        val value = "https://www.example.com" // IETF-Reserved Test Domain

        assertEquals("https://www.example.com", viewModel.getValidServerUrl(value))
    }

    @Test
    fun loginViewModel_getValidServerUrl_returnsNullWhenUrlMissingPeriod() {

        val value = "https://www_example_com" // IETF-Reserved Test Domain

        assertNull(viewModel.getValidServerUrl(value))
    }

    @Test
    fun loginViewModel_getValidServerUrl_returnsNullWhenUrlEndsWithPeriod() {

        val value = "https://www.example." // IETF-Reserved Test Domain

        assertNull(viewModel.getValidServerUrl(value))
    }

    @Test
    fun loginViewModel_getValidServerUrl_returnsNullWhenUrlUnparsable() {

        val value = "(.*&^@Q#Q@#(*&^@Q#@%)"

        assertNull(viewModel.getValidServerUrl(value))
    }

    @Test
    fun loginViewModel_getValidServerUrl_returnsForHttpUrl() {

        val value = "http://www.example.com" // IETF-Reserved Test Domain
        val result = "https://www.example.com" // IETF-Reserved Test Domain

        assertEquals(result, viewModel.getValidServerUrl(value))
    }

    @Test
    fun loginViewModel_getValidServerUrl_returnsForHttpUrlUnparsable() {
        assertNull(viewModel.getValidServerUrl(".!"))
    }

    @Test
    fun loginViewModel_getValidServerUrl_returnsUrlWithoutScheme() {

        val value = "www.example.com" // IETF-Reserved Test Domain
        val result = "https://www.example.com" // IETF-Reserved Test Domain

        assertEquals(result, viewModel.getValidServerUrl(value))
    }

    /**
     * Verifies explicit token server and front-door bridge routing take
     * precedence over the published OAuth authorization server.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test
    fun test_givenPublishedAuthorization_whenExchangeOverridesServer_thenRoutingPrecedenceIsPreserved() = runBlocking {
        val manager = mockk<SalesforceSDKManager>(relaxed = true)
        every { manager.useDPoP } returns false
        coEvery { manager.resolveOAuthConfigForLoginServer(any()) } returns OAuthConfig(bootConfig)
        val model = LoginViewModel(bootConfig, backgroundContext = testDispatcher)
        model.selectedServer.value = "https://selection.example"
        model.generateAuthorizationUrl("https://published.example", manager, Unconfined)
        assertCodeExchangeDestination(model, "https://override.example",
            loginServerOverride = "https://override.example")
        model.loginWithFrontDoorBridgeUrl(
            "https://bridge.example/secur/frontdoor.jsp?sid=synthetic",
            "synthetic-bridge-verifier",
        )
        assertCodeExchangeDestination(model, "https://bridge.example",
            expectedVerifier = "synthetic-bridge-verifier")
        assertCodeExchangeDestination(model, "https://override.example",
            loginServerOverride = "https://override.example",
            expectedVerifier = "synthetic-bridge-verifier")
    }

    /**
     * Verifies migration code exchange retains the migration OAuth server
     * when the selected login server differs.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test
    fun test_givenMigrationAuthorization_whenSelectionDiffers_thenExchangeUsesMigrationServer() = runBlocking {
        val manager = mockk<SalesforceSDKManager>(relaxed = true)
        every { manager.useDPoP } returns false
        val model = LoginViewModel(bootConfig, backgroundContext = testDispatcher)
        model.selectedServer.value = "https://selection.example"
        model.generateMigrationAuthorizationPath(
            "https://migration.example", OAuthConfig(bootConfig), manager,
        )
        assertCodeExchangeDestination(model, "https://migration.example")
    }

    /**
     * Verifies code exchange without a generated authorization URL retains
     * the selected login server as its destination.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test
    fun test_givenNoPublishedAuthorization_whenCodeIsExchanged_thenSelectedServerIsUsed() = runBlocking {
        val model = LoginViewModel(bootConfig, backgroundContext = testDispatcher)
        model.selectedServer.value = "https://selection.example"
        model.codeVerifier = "synthetic-existing-verifier"
        assertCodeExchangeDestination(model, "https://selection.example")
    }

    /**
     * Verifies the HTTP token destination and OAuth form generated by
     * [model]'s code exchange. Supplies a controlled OAuth failure response.
     *
     * This is for test purposes only and not intended for production use.
     */
    private suspend fun assertCodeExchangeDestination(
        model: LoginViewModel,
        expectedServer: String,
        loginServerOverride: String? = null,
        expectedVerifier: String? = model.codeVerifier,
    ) {
        val request = slot<Request>()
        val call = mockk<Call> {
            every { execute() } answers {
                Response.Builder()
                    .request(request.captured)
                    .protocol(HTTP_1_1)
                    .code(400)
                    .message("Synthetic invalid grant")
                    .body("{\"error\":\"invalid_grant\"}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }
        val client = mockk<OkHttpClient> {
            every { newCall(capture(request)) } returns call
        }
        mockkObject(HttpAccess.DEFAULT)
        every { HttpAccess.DEFAULT.okHttpClient } returns client
        try {
            var failure: Throwable? = null
            model.doCodeExchange(
                code = "synthetic-code",
                onAuthFlowError = { _, _, error -> failure = error },
                onAuthFlowSuccess = { error("Expected the synthetic OAuth failure") },
                loginServer = loginServerOverride,
            )
            assertTrue(failure is OAuth2.OAuthFailedException)
            verify(exactly = 1) { client.newCall(any()) }
            // Preserve the token endpoint's existing device_id query.
            assertEquals(SalesforceSDKManager.getInstance().deviceId,
                request.captured.url.queryParameter("device_id"))
            assertEquals("$expectedServer/services/oauth2/token",
                request.captured.url.newBuilder().query(null).build().toString())
            val form = request.captured.body as FormBody
            val values = (0 until form.size).associate { form.name(it) to form.value(it) }
            assertEquals("synthetic-code", values["code"])
            assertEquals(model.consumerKey, values["client_id"])
            assertEquals(model.oAuthConfig.redirectUri, values["redirect_uri"])
            assertEquals(expectedVerifier, values["code_verifier"])
        } finally {
            unmockkObject(HttpAccess.DEFAULT)
        }
    }

    private fun generateExpectedAuthorizationUrl(
        server: String,
        codeChallenge: String,
        loginHint: String? = null,
    ) = OAuth2.getAuthorizationUrl(
        true,
        true,
        URI(server),
        bootConfig.remoteAccessConsumerKey,
        bootConfig.oauthRedirectURI,
        bootConfig.oauthScopes,
        loginHint,
        SalesforceSDKManager.getInstance().appContext.getString(oauth_display_type),
        codeChallenge,
        hashMapOf<String, String>()
    ).toString()

    // -------------------------------------------------------------------------
    // W-25488365: App Attestation Transaction in Browser Attempt Snapshot tests
    // -------------------------------------------------------------------------

    private fun makeAttestationSdkManagerMock(
        isBrowserLoginEnabled: Boolean,
        appAttestationEnabled: Boolean,
    ): SalesforceSDKManager {
        val mock = mockk<SalesforceSDKManager>(relaxed = true)
        every { mock.isDebugBuild } returns false
        every { mock.useHybridAuthentication } returns false
        every { mock.isBrowserLoginEnabled } returns isBrowserLoginEnabled
        every { mock.appConfigForLoginHost } returns { _ -> null }
        every { mock.debugOverrideAppConfig } returns null
        every { mock.useDPoP } returns false
        every { mock.appAttestationEnabled } returns appAttestationEnabled
        return mock
    }

    // Helper: mock exchangeCode to capture the AppAttestationTransaction from the thread-local
    // and throw to stop the exchange.
    // Returns a pair: first lambda returns the captured transaction; second returns whether
    // exchangeCode was actually invoked (guards against false-positive null assertions).
    private fun setupExchangeCodeCapture(): Pair<() -> AppAttestationTransaction?, () -> Boolean> {
        var captured: AppAttestationTransaction? = null
        var exchangeInvoked = false
        mockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        every {
            com.salesforce.androidsdk.auth.OAuth2.exchangeCode(
                any(), any(), any(), any(), any(), any(), any(), any()
            )
        } answers {
            // Thread-local is set by withAppAttestationTransaction at this point.
            captured = AppAttestationContext.takeAppAttestationTransactionForCodeExchange("authorization_code")
            exchangeInvoked = true
            throw RuntimeException("stop-after-capture")
        }
        return Pair({ captured }, { exchangeInvoked })
    }

    // VM-0a: generateAuthorizationUrl (browser-tab path) populates snapshot with enabled=true.
    @Test
    fun generateAuthorizationUrl_browserTab_populatesSnapshotWithEnabledAttestationTransaction() {
        val sdkManagerMock = makeAttestationSdkManagerMock(
            isBrowserLoginEnabled = true,
            appAttestationEnabled = true,
        )
        var deliveredSnapshot: com.salesforce.androidsdk.ui.LoginViewModel.LaunchAttemptSnapshot? = null
        viewModel.onBrowserCustomTabReady = { _, snapshot -> deliveredSnapshot = snapshot }
        runBlocking { viewModel.generateAuthorizationUrl("test.salesforce.com", sdkManagerMock) }
        assertNotNull("Snapshot must be delivered via onBrowserCustomTabReady", deliveredSnapshot)
        assertTrue(
            "Snapshot must carry the captured attestation transaction (enabled=true)",
            deliveredSnapshot!!.appAttestationTransaction.enabled,
        )
        // Live field also carries it.
        assertTrue(viewModel.appAttestationTransaction?.enabled == true)
    }

    // VM-0b: generateAuthorizationUrl (WebView path) populates pendingLaunchAttemptSnapshot with enabled=true.
    @Test
    fun generateAuthorizationUrl_webView_populatesPendingSnapshotWithEnabledAttestationTransaction() {
        val sdkManagerMock = makeAttestationSdkManagerMock(
            isBrowserLoginEnabled = false,
            appAttestationEnabled = true,
        )
        runBlocking { viewModel.generateAuthorizationUrl("test.salesforce.com", sdkManagerMock) }
        assertTrue(
            "pendingLaunchAttemptSnapshot must carry enabled=true",
            viewModel.pendingLaunchAttemptSnapshot?.appAttestationTransaction?.enabled == true,
        )
        assertTrue(viewModel.appAttestationTransaction?.enabled == true)
    }

    // VM-0c: generateAuthorizationUrl (browser-tab path) with enabled=false. Also validates
    // AppAttestationTransaction constructor: single Boolean param, `enabled` property readable.
    @Test
    fun generateAuthorizationUrl_browserTab_populatesSnapshotWithDisabledAttestationTransaction() {
        // Constructor sanity check: AppAttestationTransaction(val enabled: Boolean)
        val sanityCheck = AppAttestationTransaction(false)
        assertEquals(false, sanityCheck.enabled)

        val sdkManagerMock = makeAttestationSdkManagerMock(
            isBrowserLoginEnabled = true,
            appAttestationEnabled = false,
        )
        var deliveredSnapshot: com.salesforce.androidsdk.ui.LoginViewModel.LaunchAttemptSnapshot? = null
        viewModel.onBrowserCustomTabReady = { _, snapshot -> deliveredSnapshot = snapshot }
        runBlocking { viewModel.generateAuthorizationUrl("test.salesforce.com", sdkManagerMock) }
        assertNotNull(deliveredSnapshot)
        assertFalse(
            "Snapshot must carry enabled=false when attestation is disabled",
            deliveredSnapshot!!.appAttestationTransaction.enabled,
        )
    }

    // VM-1: Race condition. Attempt-1 override (enabled=true) is used even after live field
    // is overwritten by attempt-2 (enabled=false). Live field is NOT cleared (Race 2 fix).
    @Test
    fun doCodeExchange_withAttestationOverride_usesOverrideNotLiveField_andDoesNotClearLiveField() {
        val (getCapture, wasExchangeCalled) = setupExchangeCodeCapture()
        try {
            // Attempt-2 overwrites the live field with enabled=false.
            viewModel.appAttestationTransaction = AppAttestationTransaction(enabled = false)

            // Attempt-1 completes with its own snapshot override (enabled=true).
            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
                appAttestationTransactionOverride = AppAttestationTransaction(enabled = true),
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }
        // Race 1 fix: attempt-1 used enabled=true (snapshot), not enabled=false (live field).
        val captured = getCapture()
        assertTrue("Exchange must receive the snapshot transaction (enabled=true)", captured?.enabled == true)
        // Race 2 fix: live field NOT cleared — still holds attempt-2's enabled=false.
        assertEquals(false, viewModel.appAttestationTransaction?.enabled)
    }

    // VM-2: disabled transaction override (enabled=false) does not clear live field.
    @Test
    fun doCodeExchange_withDisabledAttestationOverride_passesDisabledTransaction_andDoesNotClearLiveField() {
        val (getCapture, _) = setupExchangeCodeCapture()
        try {
            // Live field holds a concurrent attempt's enabled=true transaction.
            viewModel.appAttestationTransaction = AppAttestationTransaction(enabled = true)

            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
                appAttestationTransactionOverride = AppAttestationTransaction(enabled = false),
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }
        // Disabled override forwarded.
        val captured = getCapture()
        assertEquals(false, captured?.enabled)
        // Live field not cleared — still holds enabled=true.
        assertEquals(true, viewModel.appAttestationTransaction?.enabled)
    }

    // VM-3: WebView / legacy path (no override) reads and clears the live field.
    @Test
    fun doCodeExchange_withoutAttestationOverride_readsAndClearsLiveField() {
        val (getCapture, _) = setupExchangeCodeCapture()
        try {
            viewModel.appAttestationTransaction = AppAttestationTransaction(enabled = true)
            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
                // no appAttestationTransactionOverride → null → WebView path
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }
        // Live field's transaction was forwarded (enabled=true).
        val captured = getCapture()
        assertTrue("Live field must be forwarded when no override is set", captured?.enabled == true)
        // Live field was cleared.
        assertNull("Live field must be cleared on the legacy path", viewModel.appAttestationTransaction)
    }

    // VM-3b: WebView path when live field is already null.
    @Test
    fun doCodeExchange_withoutAttestationOverride_whenLiveFieldNull_passesNullAndFieldRemainsNull() {
        val (getCapture, wasExchangeCalled) = setupExchangeCodeCapture()
        try {
            viewModel.appAttestationTransaction = null  // attestation was not active
            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }
        // null was forwarded — no attestation.
        // Note: takeAppAttestationTransactionForCodeExchange returns null for null transaction.
        // Explicitly verify exchange was called (assertNull alone cannot distinguish
        // "exchange ran and received null" from "exchange was never reached").
        assertTrue("Exchange must have been invoked on the WebView path", wasExchangeCalled())
        assertNull("Null live field must result in null transaction forwarded", getCapture())
        // Field stays null.
        assertNull(viewModel.appAttestationTransaction)
    }

    // VM-4: Front-door-bridge path skips attestation when no override (takeUnless path).
    @Test
    fun doCodeExchange_withFrontDoorBridge_andNoOverride_skipsAttestation() {
        val (getCapture, wasExchangeCalled) = setupExchangeCodeCapture()
        try {
            viewModel.loginWithFrontDoorBridgeUrl(
                frontdoorBridgeUrl = "https://test.salesforce.com/frontdoor",
                pkceCodeVerifier = "pkce-verifier",
            )
            viewModel.appAttestationTransaction = AppAttestationTransaction(enabled = true)
            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
                // no override → reads live field, but isUsingFrontDoorBridge → takeUnless → null
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }
        // Front-door bridge: attestation must be skipped (null forwarded), live field cleared.
        // Verify exchange was reached (null != exchange never called).
        assertTrue("Exchange must have been invoked on the front-door bridge path", wasExchangeCalled())
        assertNull("Front-door bridge must skip attestation", getCapture())
        assertNull(viewModel.appAttestationTransaction)
    }

    // VM-4b: Front-door bridge with non-null override still skips attestation (override path
    // now also applies takeUnless { isUsingFrontDoorBridge }).
    @Test
    fun doCodeExchange_withFrontDoorBridge_andNonNullOverride_stillSkipsAttestation() {
        val (getCapture, wasExchangeCalled) = setupExchangeCodeCapture()
        try {
            viewModel.loginWithFrontDoorBridgeUrl(
                frontdoorBridgeUrl = "https://test.salesforce.com/frontdoor",
                pkceCodeVerifier = "pkce-verifier",
            )
            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
                // override is non-null but isUsingFrontDoorBridge → bridge exclusion still applies
                appAttestationTransactionOverride = AppAttestationTransaction(enabled = true),
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }
        assertTrue("Exchange must have been invoked", wasExchangeCalled())
        assertNull("Bridge exclusion must override the non-null override", getCapture())
    }

    // VM-6: onWebServerFlowComplete forwards appAttestationTransactionOverride to doCodeExchange.
    @Test
    fun onWebServerFlowComplete_forwardsAttestationTransactionOverride_toDoCodeExchange() {
        val (getCapture, _) = setupExchangeCodeCapture()
        try {
            // Live field is disabled; override is enabled — forwarding is verified by the
            // exchange receiving enabled=true.
            viewModel.appAttestationTransaction = AppAttestationTransaction(enabled = false)
            val job = viewModel.onWebServerFlowComplete(
                code = "AUTH_CODE",
                onAuthFlowError = { _, _, _ -> },
                onAuthFlowSuccess = { },
                appAttestationTransactionOverride = AppAttestationTransaction(enabled = true),
            )
            runBlocking { job.join() }
        } finally {
            unmockkStatic(com.salesforce.androidsdk.auth.OAuth2::class)
        }
        // Override (enabled=true) must have been forwarded to doCodeExchange and bound in the
        // thread-local — exchange received it.
        assertTrue(
            "onWebServerFlowComplete must forward override to doCodeExchange (enabled=true expected)",
            getCapture()?.enabled == true,
        )
    }
}
