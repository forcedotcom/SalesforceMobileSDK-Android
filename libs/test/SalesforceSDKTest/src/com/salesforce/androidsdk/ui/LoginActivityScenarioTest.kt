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
package com.salesforce.androidsdk.ui

import android.app.Activity.RESULT_CANCELED
import android.content.Intent
import android.os.Bundle
import android.webkit.WebView
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.viewModels
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.app.ActivityOptionsCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle.State.CREATED
import androidx.lifecycle.Lifecycle.State.RESUMED
import androidx.lifecycle.Lifecycle.State.STARTED
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ActivityScenario.launch
import androidx.test.core.app.ApplicationProvider.getApplicationContext
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.salesforce.androidsdk.app.Features
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.config.BootConfig
import com.salesforce.androidsdk.config.LoginServerManager.PRODUCTION_LOGIN_URL
import com.salesforce.androidsdk.config.LoginServerManager.WELCOME_LOGIN_URL
import com.salesforce.androidsdk.config.OAuthConfig
import com.salesforce.androidsdk.security.BiometricAuthenticationManager
import com.salesforce.androidsdk.ui.LoginActivity.Companion.EXTRA_KEY_LOGIN_HINT
import com.salesforce.androidsdk.ui.LoginActivity.Companion.EXTRA_KEY_LOGIN_HOST
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LoginActivityScenarioTest {

    @Test
    fun test_givenNativeCompletionLocked_whenFallbackCreatedAndRecreated_thenActivityContentIsReady() {
        val field = com.salesforce.androidsdk.auth.NativeLoginManager::class.java
            .getDeclaredField("nativeCompletionMutex").apply { isAccessible = true }
        val mutex = field.get(null) as kotlinx.coroutines.sync.Mutex
        val sdk = SalesforceSDKManager.getInstance()
        val originalBio = sdk.biometricAuthenticationManager
        sdk.biometricAuthenticationManager = null
        kotlinx.coroutines.runBlocking { mutex.lock() }
        var ownsLock = true
        try {
            val intent = Intent(getApplicationContext(), CancellationObservingLoginActivity::class.java)
                .putExtra("com.salesforce.androidsdk.auth.NATIVE_FALLBACK", true)
            launch<CancellationObservingLoginActivity>(intent).use { scenario ->
                fun assertReady() = scenario.onActivity { activity ->
                    val content = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
                    assertTrue("Fallback must install content before native completion unlocks", content.childCount > 0)
                    assertNotNull("Browser callback must be installed synchronously", activity.viewModel.onBrowserCustomTabReady)
                    assertTrue("Authentication must still await native completion",
                        activity.intent.getBooleanExtra("com.salesforce.androidsdk.auth.NATIVE_FALLBACK", false))
                }
                assertReady()
                scenario.recreate()
                assertReady()
                mutex.unlock()
                ownsLock = false
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertFalse("Fallback authentication must resume after native publication",
                        activity.intent.getBooleanExtra("com.salesforce.androidsdk.auth.NATIVE_FALLBACK", false))
                }
            }
        } finally {
            if (ownsLock) mutex.unlock()
            sdk.biometricAuthenticationManager = originalBio
        }
    }

    @Test
    fun cancellationCallback_recreationAndClose_doNotNotify() = withCancellationActivity { scenario ->
        scenario.recreate()
        assertEquals(0, CancellationObservingLoginActivity.cancellations)
    }

    @Test
    fun cancellationCallback_backgroundAndResume_doNotNotify() = withCancellationActivity { scenario ->
        scenario.moveToState(CREATED)
        scenario.moveToState(RESUMED)
        assertEquals(0, CancellationObservingLoginActivity.cancellations)
    }

    @Test
    fun cancellationCallback_back_notifiesBeforeDestruction() = withCancellationActivity { scenario ->
        scenario.onActivity { activity ->
            activity.onBackPressedDispatcher.onBackPressed()
            assertEquals(1, CancellationObservingLoginActivity.cancellations)
            assertEquals(0, CancellationObservingLoginActivity.cancellationsAtDestruction)
        }
    }

    @Test
    fun cancellationCallback_oauthRedirectThenRecreation_ignoresBrowserResult() =
        withCancellationActivity { scenario ->
            scenario.onActivity { activity ->
                activity.deliverOAuthRedirect(Intent().setData("test://callback?error=access_denied".toUri()))
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                activity.CustomTabActivityResult(activity).onActivityResult(ActivityResult(RESULT_CANCELED, null))
                activity.resolvePendingCustomTabCancellation()
                assertEquals(0, CancellationObservingLoginActivity.cancellations)
            }
        }

    @Test
    fun cancellationCallback_browserDismissalThenRecreation_doesNotNotifyAgain() =
        withCancellationActivity { scenario ->
            scenario.onActivity { activity ->
                activity.CustomTabActivityResult(activity).onActivityResult(ActivityResult(RESULT_CANCELED, null))
                activity.resolvePendingCustomTabCancellation()
                assertEquals(1, CancellationObservingLoginActivity.cancellations)
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                activity.CustomTabActivityResult(activity).onActivityResult(ActivityResult(RESULT_CANCELED, null))
                activity.resolvePendingCustomTabCancellation()
                assertEquals(1, CancellationObservingLoginActivity.cancellations)
            }
        }

    @Test
    fun cancellationCallback_newBrowserAttempt_notifiesAgain() = withCancellationActivity { scenario ->
        scenario.onActivity { activity ->
            val callback = activity.CustomTabActivityResult(activity)
            callback.onActivityResult(ActivityResult(RESULT_CANCELED, null))
            activity.resolvePendingCustomTabCancellation()
            val launcher = object : ActivityResultLauncher<Intent>() {
                override fun launch(input: Intent, options: ActivityOptionsCompat?) = Unit
                override fun unregister() = Unit
                override val contract = StartActivityForResult()
            }
            activity.loadLoginPageInCustomTab("https://example.com/authorize", launcher) { true }
            callback.onActivityResult(ActivityResult(RESULT_CANCELED, null))
            activity.resolvePendingCustomTabCancellation()
            assertEquals(2, CancellationObservingLoginActivity.cancellations)
        }
    }

    @Suppress("DEPRECATION")
    private fun withCancellationActivity(block: (ActivityScenario<CancellationObservingLoginActivity>) -> Unit) {
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalBioAuthManager = sdkManager.biometricAuthenticationManager
        val originalForceAdvancedAuth = sdkManager.forceAdvancedAuthentication
        val affectedFeatures = listOf(
            Features.FEATURE_BROWSER_LOGIN,
            Features.FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID,
            Features.FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID,
            Features.FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID,
            Features.FEATURE_AUTH_TYPE_USER_AGENT_HYBRID,
            Features.FEATURE_AUTH_TYPE_NATIVE,
        )
        val originalFeatureState = affectedFeatures.associateWith(sdkManager::isGlobalFeatureRegistered)
        val biometricManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { biometricManager.locked } returns false
        sdkManager.biometricAuthenticationManager = biometricManager
        sdkManager.forceAdvancedAuthentication = false
        CancellationObservingLoginActivity.cancellations = 0
        CancellationObservingLoginActivity.cancellationsAtDestruction = 0
        try {
            launch<CancellationObservingLoginActivity>(
                Intent(getApplicationContext(), CancellationObservingLoginActivity::class.java)
            ).use(block)
            assertEquals(
                CancellationObservingLoginActivity.cancellations,
                CancellationObservingLoginActivity.cancellationsAtDestruction,
            )
        } finally {
            sdkManager.biometricAuthenticationManager = originalBioAuthManager
            sdkManager.forceAdvancedAuthentication = originalForceAdvancedAuth
            originalFeatureState.forEach { (feature, registered) ->
                if (registered) sdkManager.registerUsedAppFeature(feature)
                else sdkManager.unregisterUsedAppFeature(feature)
            }
        }
    }

    @Test
    fun viewModelLoginHint_UpdatesOn_applyWelcomeLoginHintAndHostIntentExtras() {
        val expectedLoginHint = "ietf_example_domain_reserved_for_test@example.com"
        val expectedLoginServerHostname = "welcome.salesforce.com"
        val expectedPendingServer = "https://$expectedLoginServerHostname"

        val loginServerManager = SalesforceSDKManager.getInstance().loginServerManager
        val originalSelectedServer = loginServerManager.selectedLoginServer

        // Production never receives the welcome login hint+host extras as the initial
        // launch intent: they are dispatched via [LoginActivity.startDefaultLoginWithHintAndHost]
        // (internal, FLAG_ACTIVITY_SINGLE_TOP) onto the running LoginActivity and arrive
        // through onNewIntent, which calls applySalesforceWelcomeLoginHintAndHost.  Drive
        // that function directly here since onNewIntent itself is protected.
        launch<LoginActivity>(
            Intent(getApplicationContext(), LoginActivity::class.java)
        ).use { activityScenario ->

            val intentWithExtras = Intent(getApplicationContext(), LoginActivity::class.java).apply {
                putExtra(EXTRA_KEY_LOGIN_HINT, expectedLoginHint)
                putExtra(EXTRA_KEY_LOGIN_HOST, expectedLoginServerHostname)
            }
            activityScenario.onActivity { activity ->
                activity.applySalesforceWelcomeLoginHintAndHost(intentWithExtras)
            }

            activityScenario.onActivity { activity ->
                assertEquals(expectedLoginHint, activity.viewModel.loginHint)
                assertEquals(expectedPendingServer, activity.viewModel.pendingServer.value)
                assertEquals(originalSelectedServer, loginServerManager.selectedLoginServer)
                assertNull(loginServerManager.getLoginServerFromURL(expectedPendingServer))
            }
        }
    }

    @Test
    fun viewModelIsUsingFrontDoorBridge_DefaultValue_onCreateWithoutQrCodeLoginIntent() {
        launch<LoginActivity>(
            Intent(
                getApplicationContext(),
                LoginActivity::class.java
            )
        ).use { activityScenario ->

            activityScenario.onActivity { activity ->

                assertFalse(activity.viewModel.isUsingFrontDoorBridge)
            }
        }
    }

    @Test
    fun onBrowserCustomTabReady_IsSetOnCreate() {
        // The activity wires the callback as part of onCreate so that the ViewModel can push
        // the browser-custom-tab URL back up when it's ready (replacing the deleted
        // BrowserCustomTabUrlObserver). Verifying the callback is non-null after onCreate
        // protects against someone accidentally removing the wiring. The *behavior* of the
        // lambda (routing through the regular customTabLauncher, not the admin one) is
        // exercised by the `onLoginForAdminsClick_*` tests in LoginActivityTest which verify
        // the two launchers are used by the right code paths.
        launch<LoginActivity>(
            Intent(getApplicationContext(), LoginActivity::class.java)
        ).use { activityScenario ->
            activityScenario.onActivity { activity ->
                assertNotNull(
                    "onBrowserCustomTabReady should be set in LoginActivity.onCreate",
                    activity.viewModel.onBrowserCustomTabReady,
                )
            }
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun loadLoginPageInCustomTab_usesCurrentEphemeralSettingAndConfiguredBrowser() {
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalForceAdvancedAuth = sdkManager.forceAdvancedAuthentication
        val originalCustomTabBrowser = sdkManager.customTabBrowser
        val originalUseEphemeralSession = sdkManager.useEphemeralSessionForAdvancedAuth
        val affectedFeatures = listOf(
            Features.FEATURE_BROWSER_LOGIN,
            Features.FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID,
            Features.FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID,
            Features.FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID,
            Features.FEATURE_AUTH_TYPE_USER_AGENT_HYBRID,
            Features.FEATURE_AUTH_TYPE_NATIVE,
        )
        val originalFeatureState = affectedFeatures.associateWith(sdkManager::isGlobalFeatureRegistered)
        val configuredBrowser = getApplicationContext<android.content.Context>().packageName
        val launchedIntents = mutableListOf<Intent>()
        val launcher = object : ActivityResultLauncher<Intent>() {
            override fun launch(input: Intent, options: ActivityOptionsCompat?) {
                launchedIntents += input
            }

            override fun unregister() = Unit

            override val contract: ActivityResultContract<Intent, *> = StartActivityForResult()
        }

        try {
            sdkManager.forceAdvancedAuthentication = false
            sdkManager.customTabBrowser = configuredBrowser

            launch<LoginActivity>(
                Intent(getApplicationContext(), LoginActivity::class.java)
            ).use { activityScenario ->
                activityScenario.onActivity { activity ->
                    activity.viewModel.oAuthConfig = OAuthConfig(
                        consumerKey = "test-consumer-key",
                        redirectUri = "testsfdc://success/done",
                    )
                    sdkManager.useEphemeralSessionForAdvancedAuth = true
                    activity.loadLoginPageInCustomTab(
                        "https://example.com/services/oauth2/authorize?client_id=abc",
                        launcher,
                        callbackSchemeRegistered = { true },
                    )

                    sdkManager.useEphemeralSessionForAdvancedAuth = false
                    activity.loadLoginPageInCustomTab(
                        "https://example.com/services/oauth2/authorize?client_id=abc",
                        launcher,
                        callbackSchemeRegistered = { true },
                    )
                }
            }

            assertEquals(2, launchedIntents.size)
            assertEquals(configuredBrowser, launchedIntents[0].`package`)
            assertTrue(
                launchedIntents[0].getBooleanExtra(
                    CustomTabsIntent.EXTRA_ENABLE_EPHEMERAL_BROWSING,
                    false,
                )
            )
            assertEquals(configuredBrowser, launchedIntents[1].`package`)
            assertFalse(
                launchedIntents[1].getBooleanExtra(
                    CustomTabsIntent.EXTRA_ENABLE_EPHEMERAL_BROWSING,
                    false,
                )
            )
        } finally {
            sdkManager.forceAdvancedAuthentication = originalForceAdvancedAuth
            sdkManager.customTabBrowser = originalCustomTabBrowser
            sdkManager.useEphemeralSessionForAdvancedAuth = originalUseEphemeralSession
            originalFeatureState.forEach { (feature, wasRegistered) ->
                if (wasRegistered) {
                    sdkManager.registerUsedAppFeature(feature)
                } else {
                    sdkManager.unregisterUsedAppFeature(feature)
                }
            }
        }
    }

    @Test
    fun viewModelFrontDoorBridgeCodeVerifier_UpdatesOn_onCreateWithQrCodeLoginIntent() {
        val uri = "app://android/login/qr/?bridgeJson=%7B%22pkce_code_verifier%22%3A%22__CODE_VERIFIER__%22%2C%22frontdoor_bridge_url%22%3A%22https%3A%2F%2Fmobilesdk.my.salesforce.com%2Fsecur%2Ffrontdoor.jsp%3Fotp%3D__OTP__%26startURL%3D%252Fservices%252Foauth2%252Fauthorize%253Fresponse_type%253Dcode%2526client_id%253D__CONSUMER_KEY__%2526redirect_uri%253Dtestsfdc%25253A%25252F%25252F%25252Fmobilesdk%25252Fdetect%25252Foauth%25252Fdone%2526code_challenge%253D__CODE_CHALLENGE__%26cshc%3D__CSHC__%22%7D".toUri()

        launch<LoginActivity>(
            Intent(
                getApplicationContext(),
                LoginActivity::class.java
            ).apply {
                data = uri
            }).use { activityScenario ->

            activityScenario.onActivity { activity ->

                assertTrue(activity.viewModel.isUsingFrontDoorBridge)
                assertEquals("__CODE_VERIFIER__", activity.viewModel.frontdoorBridgeCodeVerifier)
                assertEquals("https://mobilesdk.my.salesforce.com", activity.viewModel.frontdoorBridgeServer)
                assertEquals("https://mobilesdk.my.salesforce.com/secur/frontdoor.jsp?otp=__OTP__&startURL=%2Fservices%2Foauth2%2Fauthorize%3Fresponse_type%3Dcode%26client_id%3D__CONSUMER_KEY__%26redirect_uri%3Dtestsfdc%253A%252F%252F%252Fmobilesdk%252Fdetect%252Foauth%252Fdone%26code_challenge%3D__CODE_CHALLENGE__&cshc=__CSHC__", activity.viewModel.frontDoorBridgeUrl.value)
            }
        }
    }

    @Test
    fun viewModelIsUsingFrontDoorBridge_DefaultValue_onCreateWithQrCodeLoginIntentAndMismatchedConsumerKey() {
        val uri = "app://android/login/qr/?bridgeJson=%7B%22pkce_code_verifier%22%3A%22__CODE_VERIFIER__%22%2C%22frontdoor_bridge_url%22%3A%22https%3A%2F%2Fmobilesdk.my.salesforce.com%2Fsecur%2Ffrontdoor.jsp%3Fotp%3D__OTP__%26startURL%3D%252Fservices%252Foauth2%252Fauthorize%253Fresponse_type%253Dcode%2526client_id%253D__MISMATCHED_CONSUMER_KEY__%2526redirect_uri%253Dtestsfdc%25253A%25252F%25252F%25252Fmobilesdk%25252Fdetect%25252Foauth%25252Fdone%2526code_challenge%253D__CODE_CHALLENGE__%26cshc%3D__CSHC__%22%7D".toUri()

        launch<LoginActivity>(
            Intent(
                getApplicationContext(),
                LoginActivity::class.java
            ).apply {
                data = uri
            }).use { activityScenario ->

            activityScenario.onActivity { activity ->

                assertFalse(activity.viewModel.isUsingFrontDoorBridge)
            }
        }
    }

    @Test
    fun viewModelIsUsingFrontDoorBridge_UpdatesOn_onCreateWithQrCodeLoginIntentAndMissingStartUrl() {
        val uri = "app://android/login/qr/?bridgeJson=%7B%22pkce_code_verifier%22%3A%22__CODE_VERIFIER__%22%2C%22frontdoor_bridge_url%22%3A%22https%3A%2F%2Fmobilesdk.my.salesforce.com%2Fsecur%2Ffrontdoor.jsp%3Fotp%3D__OTP__%26missingStartURL%3D%252Fservices%252Foauth2%252Fauthorize%253Fresponse_type%253Dcode%2526client_id%253D__CONSUMER_KEY__%2526redirect_uri%253Dtestsfdc%25253A%25252F%25252F%25252Fmobilesdk%25252Fdetect%25252Foauth%25252Fdone%2526code_challenge%253D__CODE_CHALLENGE__%26cshc%3D__CSHC__%22%7D".toUri()

        launch<LoginActivity>(
            Intent(
                getApplicationContext(),
                LoginActivity::class.java
            ).apply {
                data = uri
            }).use { activityScenario ->

            activityScenario.onActivity { activity ->

                assertTrue(activity.viewModel.isUsingFrontDoorBridge)
            }
        }
    }

    @Test
    fun viewModelIsUsingFrontDoorBridge_UpdatesOn_onCreateWithQrCodeLoginIntentAndMissingStartUrlClientId() {
        val uri = "app://android/login/qr/?bridgeJson=%7B%22pkce_code_verifier%22%3A%22__CODE_VERIFIER__%22%2C%22frontdoor_bridge_url%22%3A%22https%3A%2F%2Fmobilesdk.my.salesforce.com%2Fsecur%2Ffrontdoor.jsp%3Fotp%3D__OTP__%26startURL%3D%252Fservices%252Foauth2%252Fauthorize%253Fresponse_type%253Dcode%2526missing_client_id%253D__CONSUMER_KEY__%2526redirect_uri%253Dtestsfdc%25253A%25252F%25252F%25252Fmobilesdk%25252Fdetect%25252Foauth%25252Fdone%2526code_challenge%253D__CODE_CHALLENGE__%26cshc%3D__CSHC__%22%7D".toUri()

        launch<LoginActivity>(
            Intent(
                getApplicationContext(),
                LoginActivity::class.java
            ).apply {
                data = uri
            }).use { activityScenario ->

            activityScenario.onActivity { activity ->

                assertTrue(activity.viewModel.isUsingFrontDoorBridge)
            }
        }
    }

    @Test
    fun testWebviewSettings() {
        launch<LoginActivity>(
            Intent(
                getApplicationContext(),
                LoginActivity::class.java
            )
        ).use { activityScenario ->

            activityScenario.onActivity { activity ->
                val defaultWebview = WebView(activity)
                val expectedUserAgent = "${SalesforceSDKManager.getInstance().userAgent} ${defaultWebview.settings.userAgentString}"

                assertEquals(activity.webViewClient, activity.webView.webViewClient)
                assertEquals(activity.webChromeClient, activity.webView.webChromeClient)

                assertTrue(activity.webView.settings.domStorageEnabled)
                assertTrue(activity.webView.settings.javaScriptEnabled)
                assertEquals(expectedUserAgent, activity.webView.settings.userAgentString)
            }
        }
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated forceAdvancedAuthentication and useWebServerAuthentication flags.
    fun loginActivity_ReloadsWebview_OnResumeWithLoginOptionChanges() {
        // This test drives the in-app WebView reload path, which only exists when advanced
        // authentication is NOT forced.  With the force flag on (the default) the login server's
        // auth-config fetch enables browser login, causing LoginActivity to launch a Chrome Custom
        // Tab over itself; the tab stops the activity so it never returns to RESUMED and the
        // moveToState() calls below fail.  Pin the flag off before launching so the WebView path is
        // exercised, and restore it afterward so we don't leak state onto the shared singleton.
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalForceAdvancedAuth = sdkManager.forceAdvancedAuthentication
        sdkManager.forceAdvancedAuthentication = false

        // Set loginDevMenuReload to false initially
        sdkManager.loginDevMenuReload = false

        try {
            launch<LoginActivity>(
                Intent(
                    getApplicationContext(),
                    LoginActivity::class.java
                )
            ).use { activityScenario ->
                // Get the initial login URL
                var initialUrl: String? = null
                activityScenario.onActivity { activity ->
                    initialUrl = activity.viewModel.loginUrl.value
                }

                // Pause the activity (simulating going to dev menu)
                activityScenario.moveToState(STARTED)

                // Simulate changing login options in dev menu
                activityScenario.onActivity { _ ->
                    SalesforceSDKManager.getInstance().loginDevMenuReload = true
                }

                // Resume the activity
                activityScenario.moveToState(RESUMED)

                // Verify the webview was reloaded (URL should be regenerated)
                activityScenario.onActivity { activity ->
                    // The reload flag should be reset to false
                    assertFalse(
                        "loginDevMenuReload should be reset to false after reload",
                        SalesforceSDKManager.getInstance().loginDevMenuReload
                    )

                    // For Web Server Flow, the URL changes each time due to code challenge
                    // Verify that reloadWebView was called by checking the URL changed
                    val newUrl = activity.viewModel.loginUrl.value
                    if (SalesforceSDKManager.getInstance().useWebServerAuthentication) {
                        // Web Server Flow generates a new code challenge each time
                        assertTrue(
                            "Login URL should have changed after reload for Web Server Flow",
                            newUrl != initialUrl
                        )
                    }
                }
            }
        } finally {
            sdkManager.forceAdvancedAuthentication = originalForceAdvancedAuth
        }
    }

    @Test
    @Suppress("DEPRECATION") // Exercises the deprecated forceAdvancedAuthentication flag.
    fun onAuthFlowFinished_enabledAutomaticNotOptedIn_showsDialogAndDefersFinish() {
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalBioAuthManager = sdkManager.biometricAuthenticationManager
        val originalForceAdvancedAuth = sdkManager.forceAdvancedAuthentication
        // Pin advanced auth off so LoginActivity stays on the in-app WebView and doesn't
        // launch a Custom Tab, which would move it past onSaveInstanceState (see the similar
        // note on loginActivity_ReloadsWebview_OnResumeWithLoginOptionChanges).
        sdkManager.forceAdvancedAuthentication = false
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.enabled } returns true
        every { bioAuthManager.automaticPresentation } returns true
        every { bioAuthManager.hasBiometricOptedIn() } returns false
        sdkManager.biometricAuthenticationManager = bioAuthManager

        try {
            var proceedCalls = 0

            launch<LoginActivity>(
                Intent(getApplicationContext(), LoginActivity::class.java)
            ).use { activityScenario ->
                activityScenario.onActivity { activity ->
                    activity.onAuthFlowFinished { proceedCalls += 1 }

                    assertTrue(
                        "Opt-in dialog should be shown when not yet opted in.",
                        activity.viewModel.showBiometricOptInDialog.value
                    )
                    assertTrue(
                        "proceed() should be deferred until the opt-in dialog is dismissed.",
                        proceedCalls == 0
                    )
                }
            }
        } finally {
            sdkManager.biometricAuthenticationManager = originalBioAuthManager
            sdkManager.forceAdvancedAuthentication = originalForceAdvancedAuth
        }
    }

    // region Salesforce Welcome Discovery

    @Test
    fun loginActivity_startsWscDiscovery_onCreateWithSelectedServer() {

        val activityScenario = launch<LoginActivity>(
            Intent(
                getApplicationContext(),
                LoginActivity::class.java
            )
        )

        activityScenario.onActivity { activity ->

            activity.viewModel.previousPendingServer = PRODUCTION_LOGIN_URL
            assertTrue(activity.switchDefaultOrSalesforceWelcomeDiscoveryLogin(WELCOME_LOGIN_URL.toUri()))

            activity.viewModel.previousPendingServer = WELCOME_LOGIN_URL
            assertTrue(activity.switchDefaultOrSalesforceWelcomeDiscoveryLogin(PRODUCTION_LOGIN_URL.toUri()))
        }
    }

    @Test
    fun userAgent_hasWelcomeDiscoveryFlag_withWelcomeDiscoveryLoginServer() {
        val uri = "https://welcome.salesforce.com/discovery?client_id=aaa&callback_url=bbb&client_version=ccc".toUri()

        launch<LoginActivity>(
            Intent(
                getApplicationContext(),
                LoginActivity::class.java
            ).apply {
                data = uri
            }).use { activityScenario ->

            activityScenario.onActivity { activity ->
                val userAgentString = activity.webView.settings.userAgentString
                val featureFlags = extractFeatureFlags(userAgentString)
                assertTrue(
                    "WD (Welcome Discovery) should be present in $userAgentString",
                    featureFlags.contains(Features.FEATURE_WELCOME_DISCOVERY_LOGIN)
                )
            }
        }
    }

    @Test
    fun userAgent_hasWelcomeDiscoveryFlag_withLoginHostHint() {
        launch<LoginActivity>(
            Intent(
                getApplicationContext(),
                LoginActivity::class.java
            ).apply {
                putExtra(EXTRA_KEY_LOGIN_HOST, "mobilesdk.my.salesforce.com")
            }).use { activityScenario ->

            activityScenario.onActivity { activity ->
                val userAgentString = activity.webView.settings.userAgentString
                val featureFlags = extractFeatureFlags(userAgentString)
                assertTrue(
                    "WD (Welcome Discovery) should be present in $userAgentString",
                    featureFlags.contains(Features.FEATURE_WELCOME_DISCOVERY_LOGIN)
                )
            }
        }
    }

    @Test
    fun userAgent_doesNotHaveWelcomeDiscoveryFlag_withMyDomainLoginServer() {
        val uri = "https://mobilesdk.my.salesforce.com".toUri()

        launch<LoginActivity>(
            Intent(
                getApplicationContext(),
                LoginActivity::class.java
            ).apply {
                data = uri
            }).use { activityScenario ->

            activityScenario.onActivity { activity ->
                val userAgentString = activity.webView.settings.userAgentString
                val featureFlags = extractFeatureFlags(userAgentString)
                assertFalse(
                    "WD (Welcome Discovery) should NOT be present in $userAgentString",
                    featureFlags.contains(Features.FEATURE_WELCOME_DISCOVERY_LOGIN)
                )
            }
        }
    }

    fun extractFeatureFlags(userAgentString: String): List<String> {
        val ftrMatch = Regex("ftr_([^\\s]*)").find(userAgentString)
        assertNotNull("User agent should contain ftr_ field: $userAgentString", ftrMatch)
        val ftrValue = ftrMatch!!.groupValues[1]
        return ftrValue.split(".")
    }
}

class CancellationObservingLoginActivity : LoginActivity() {
    override val viewModel: LoginViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                object : LoginViewModel(BootConfig.getBootConfig(applicationContext)) {
                    override val shouldShowBackButton = true
                } as T
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.onBrowserCustomTabReady = { _, _ -> }
    }

    override fun onAuthFlowCancelled() {
        cancellations += 1
    }

    override fun onAuthFlowError(error: String, errorDesc: String?, e: Throwable?) = Unit

    override fun onDestroy() {
        cancellationsAtDestruction = cancellations
        super.onDestroy()
    }

    fun deliverOAuthRedirect(intent: Intent) = onNewIntent(intent)

    companion object {
        var cancellations = 0
        var cancellationsAtDestruction = 0
    }
}
