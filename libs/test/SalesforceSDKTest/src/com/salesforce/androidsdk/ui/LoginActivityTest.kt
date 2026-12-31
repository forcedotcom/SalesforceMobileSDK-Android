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
import android.app.Activity.RESULT_OK
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.result.ActivityResult
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_IDENTITY_CHECK_NOT_ACTIVE
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED
import androidx.biometric.BiometricManager.BIOMETRIC_STATUS_UNKNOWN
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.graphics.Color
import androidx.core.net.toUri
import androidx.lifecycle.MediatorLiveData
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.auth.AppAttestationTransaction
import com.salesforce.androidsdk.auth.BrowserAuthenticationManager
import com.salesforce.androidsdk.auth.BrowserAttemptContext
import com.salesforce.androidsdk.config.OAuthConfig
import com.salesforce.androidsdk.rest.ClientManager
import com.salesforce.androidsdk.rest.RestClient
import com.salesforce.androidsdk.rest.RestClient.OAuthRefreshInterceptor
import com.salesforce.androidsdk.util.SalesforceSDKLogger
import com.salesforce.androidsdk.ui.LoginActivity.Companion.ABOUT_BLANK
import com.salesforce.androidsdk.ui.LoginActivity.Companion.AUTH_TRIGGER_FORCE_ADVANCED_AUTH
import com.salesforce.androidsdk.ui.LoginActivity.Companion.AUTH_TRIGGER_LOGIN_FOR_ADMIN
import com.salesforce.androidsdk.ui.LoginActivity.Companion.AUTH_TRIGGER_ORG_CONFIG
import com.salesforce.androidsdk.ui.LoginActivity.Companion.EXTRA_KEY_LOGIN_HINT
import com.salesforce.androidsdk.ui.LoginActivity.Companion.EXTRA_KEY_LOGIN_HOST
import com.salesforce.androidsdk.ui.LoginActivity.Companion.SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CALLBACK_URL
import com.salesforce.androidsdk.ui.LoginActivity.Companion.SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID
import com.salesforce.androidsdk.ui.LoginActivity.Companion.SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_VERSION
import com.salesforce.androidsdk.ui.LoginActivity.Companion.SALESFORCE_WELCOME_DISCOVERY_URL_PATH
import com.salesforce.androidsdk.ui.LoginActivity.Companion.isSalesforceWelcomeDiscoveryMobileUrl
import com.salesforce.androidsdk.ui.LoginActivity.Companion.SimulatedDiscoveryResult
import com.salesforce.androidsdk.ui.LoginActivity.Companion.startDefaultLoginWithHintAndHost
import com.salesforce.androidsdk.accounts.UserAccountManager
import com.salesforce.androidsdk.security.BiometricAuthenticationManager
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LoginActivityTest {

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun doTokenRefresh_whenClientCannotBeBuilt_finishesActivity() {
        mockkObject(SalesforceSDKManager)
        val clientManager = mockk<ClientManager>()
        every { clientManager.peekRestClient() } returns null
        val sdkManager = mockk<SalesforceSDKManager>()
        every { sdkManager.clientManager } returns clientManager
        every { sdkManager.appContext } returns
                InstrumentationRegistry.getInstrumentation().targetContext
        every { SalesforceSDKManager.getInstance() } returns sdkManager
        var finishCalls = 0

        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val activity = object : LoginActivity() {
                    override fun finish() {
                        finishCalls += 1
                    }
                }
                invokeDoTokenRefresh(activity)
            }

            assertTrue(finishCalls == 1)
        } finally {
            unmockkObject(SalesforceSDKManager)
        }
    }

    @Test
    fun doTokenRefresh_whenRefreshFails_stillFinishesActivity() {
        mockkObject(SalesforceSDKManager)
        val interceptor = mockk<OAuthRefreshInterceptor>()
        every { interceptor.refreshAccessToken() } throws RuntimeException("Refresh failed")
        val client = mockk<RestClient>()
        every { client.oAuthRefreshInterceptor } returns interceptor
        val clientManager = mockk<ClientManager>()
        every { clientManager.peekRestClient() } returns client
        val sdkManager = mockk<SalesforceSDKManager>()
        every { sdkManager.clientManager } returns clientManager
        every { sdkManager.appContext } returns
                InstrumentationRegistry.getInstrumentation().targetContext
        every { SalesforceSDKManager.getInstance() } returns sdkManager
        var finishCalls = 0

        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val activity = object : LoginActivity() {
                    override fun finish() {
                        finishCalls += 1
                    }
                }
                invokeDoTokenRefresh(activity)
            }

            assertTrue(finishCalls == 1)
        } finally {
            unmockkObject(SalesforceSDKManager)
        }
    }

    @Test
    fun loginActivityCustomTabLauncher_withSingleServerCustomTabActivity_delegatesToManager() {
        // Verifies delegation wiring: RESULT_CANCELED calls manager.handleActivityResult.
        val manager = mockk<com.salesforce.androidsdk.auth.BrowserAuthenticationManager>(relaxed = true)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val activity = object : LoginActivity() {}
            LoginActivity::class.java.getDeclaredField("browserAuthManager")
                .apply { isAccessible = true }.set(activity, manager)
            activity.CustomTabActivityResult(activity)
                .onActivityResult(ActivityResult(RESULT_CANCELED, Intent()))
        }
        verify(exactly = 1) { manager.handleActivityResult(RESULT_CANCELED) }
    }

    private fun invokeDoTokenRefresh(activity: LoginActivity) =
        LoginActivity::class.java
            .getDeclaredMethod("doTokenRefresh", LoginActivity::class.java)
            .apply { isAccessible = true }
            .invoke(activity, activity)

    // Same-class field reads inside handleBrowserCustomTabReady/onBiometricPromptDismissedWithoutSuccess
    // compile to direct GETFIELD, bypassing mockk's getter stub (see the note on the region below) --
    // so these set the real backing field on the mock instance directly instead.
    private fun setSuppressInitialCustomTabLaunch(activity: LoginActivity, value: Boolean) =
        LoginActivity::class.java
            .getDeclaredField("suppressInitialCustomTabLaunch")
            .apply { isAccessible = true }
            .set(activity, value)

    private fun setSuppressedCustomTabUrl(activity: LoginActivity, value: String?) =
        LoginActivity::class.java
            .getDeclaredField("suppressedCustomTabUrl")
            .apply { isAccessible = true }
            .set(activity, value)

    @Test
    fun loginActivityCustomTabLauncher_unexpectedResult_doesNotDelegateToManager() {
        // RESULT_OK (and other non-CANCELED codes) must NOT be forwarded to the manager.
        val manager = mockk<com.salesforce.androidsdk.auth.BrowserAuthenticationManager>(relaxed = true)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val activity = object : LoginActivity() {}
            LoginActivity::class.java.getDeclaredField("browserAuthManager")
                .apply { isAccessible = true }.set(activity, manager)
            activity.CustomTabActivityResult(activity)
                .onActivityResult(ActivityResult(RESULT_OK, Intent()))
        }
        verify(exactly = 0) { manager.handleActivityResult(any()) }
    }

    // region Login for Admin

    @Test
    fun adminLoginCustomTabLauncher_onCancel_delegatesToManagerAsNoOp() {
        // Admin cancel delegates to manager.handleActivityResult(isAdmin=true), which is a no-op.
        val manager = mockk<com.salesforce.androidsdk.auth.BrowserAuthenticationManager>(relaxed = true)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val activity = object : LoginActivity() {}
            LoginActivity::class.java.getDeclaredField("browserAuthManager")
                .apply { isAccessible = true }.set(activity, manager)
            activity.AdminCustomTabActivityResult(activity)
                .onActivityResult(ActivityResult(RESULT_CANCELED, Intent()))
        }
        verify(exactly = 1) { manager.handleActivityResult(RESULT_CANCELED, isAdmin = true) }
    }

    @Test
    fun onLoginForAdminsClick_withNullBrowserCustomTabUrl_doesNotLaunchCustomTab() {
        val browserCustomTabUrl = mockk<MediatorLiveData<String>>()
        every { browserCustomTabUrl.value } returns null
        val selectedServer = mockk<MediatorLiveData<String>>()
        every { selectedServer.value } returns "https://example.com"
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { viewModel.browserCustomTabUrl } returns browserCustomTabUrl
        every { viewModel.selectedServer } returns selectedServer

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.launchLoginForAdminsAction() } answers { callOriginal() }

        activity.launchLoginForAdminsAction()

        verify(exactly = 0) { activity.launchBrowserCustomTab(any(), any(), any(), any()) }
    }

    @Test
    fun onLoginForAdminsClick_withBrowserCustomTabUrl_launchesCustomTab() {
        val testUrl = "https://example.com/services/oauth2/authorize"
        val browserCustomTabUrl = mockk<MediatorLiveData<String>>()
        every { browserCustomTabUrl.value } returns testUrl
        val selectedServer = mockk<MediatorLiveData<String>>()
        every { selectedServer.value } returns "https://example.com"
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { viewModel.browserCustomTabUrl } returns browserCustomTabUrl
        every { viewModel.selectedServer } returns selectedServer

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.launchLoginForAdminsAction() } answers { callOriginal() }

        activity.launchLoginForAdminsAction()

        // launchBrowserCustomTab is invoked as admin (isAdminLogin = true).
        verify(exactly = 1) { activity.launchBrowserCustomTab(eq(testUrl), any(), eq(true), any()) }
    }

    /**
     * The admin tab must launch with the snapshot stored beside the already-built URL, so its
     * server/config/verifier/client ID are those that produced the URL (not live ViewModel reads).
     */
    @Test
    fun launchLoginForAdminsAction_usesPendingLaunchAttemptSnapshot() {
        val testUrl = "https://example.com/services/oauth2/authorize"
        val snapshot = LoginViewModel.LaunchAttemptSnapshot(
            loginServerUrl = "https://example.com",
            oAuthConfig = com.salesforce.androidsdk.config.OAuthConfig("snap-key", "snap://cb"),
            codeVerifier = "snap-verifier",
            pendingCredentialsId = "snap-cred",
            resolvedConsumerKey = "snap-key",
            appAttestationTransaction = AppAttestationTransaction(enabled = false),
        )
        val browserCustomTabUrl = mockk<MediatorLiveData<String>>()
        every { browserCustomTabUrl.value } returns testUrl
        val selectedServer = mockk<MediatorLiveData<String>>()
        every { selectedServer.value } returns "https://example.com"
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { viewModel.browserCustomTabUrl } returns browserCustomTabUrl
        every { viewModel.selectedServer } returns selectedServer
        every { viewModel.pendingLaunchAttemptSnapshot } returns snapshot

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.launchLoginForAdminsAction() } answers { callOriginal() }

        activity.launchLoginForAdminsAction()

        verify(exactly = 1) {
            activity.launchBrowserCustomTab(eq(testUrl), any(), eq(true), eq(snapshot))
        }
    }

    /**
     * Phase 2 of Welcome Discovery: viewModel.selectedServer is the discovered My Domain (even
     * though LoginServerManager still has the Welcome URL selected).  Login for Admin is valid
     * here and MUST launch the Custom Tab.  Regression guard: keying the no-op off
     * LoginServerManager.selectedLoginServer instead of viewModel.selectedServer broke this.
     */
    @Test
    fun onLoginForAdminsClick_inWelcomeDiscoveryPhase2_launchesCustomTabAgainstMyDomain() {
        val testUrl = "https://acme.my.salesforce.com/services/oauth2/authorize"
        val browserCustomTabUrl = mockk<MediatorLiveData<String>>()
        every { browserCustomTabUrl.value } returns testUrl
        val selectedServer = mockk<MediatorLiveData<String>>()
        // Phase 2: selectedServer is the discovered My Domain, NOT the Welcome URL.
        every { selectedServer.value } returns "https://acme.my.salesforce.com"
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { viewModel.browserCustomTabUrl } returns browserCustomTabUrl
        every { viewModel.selectedServer } returns selectedServer

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.launchLoginForAdminsAction() } answers { callOriginal() }

        activity.launchLoginForAdminsAction()

        verify(exactly = 1) { activity.launchBrowserCustomTab(eq(testUrl), any(), eq(true), any()) }
    }

    /**
     * Phase 1 of Welcome Discovery: viewModel.selectedServer is the Welcome Discovery URL, whose
     * callback (sfdc://discocallback) is not app-unique.  Login for Admin MUST be a no-op here.
     */
    @Test
    fun onLoginForAdminsClick_inWelcomeDiscoveryPhase1_doesNotLaunchCustomTab() {
        val browserCustomTabUrl = mockk<MediatorLiveData<String>>()
        every { browserCustomTabUrl.value } returns "https://welcome.salesforce.com/discovery"
        val selectedServer = mockk<MediatorLiveData<String>>()
        every { selectedServer.value } returns "https://welcome.salesforce.com/discovery"
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { viewModel.browserCustomTabUrl } returns browserCustomTabUrl
        every { viewModel.selectedServer } returns selectedServer

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.launchLoginForAdminsAction() } answers { callOriginal() }

        activity.launchLoginForAdminsAction()

        verify(exactly = 0) { activity.launchBrowserCustomTab(any(), any(), any(), any()) }
    }

    /**
     * launchLoginForAdminsAction() launches the Custom Tab directly and never consults biometric
     * lock state, so once the user is at the picker, selecting a server via Login for Admins
     * launches Advanced Auth normally -- lock state is irrelevant to this path.
     */
    @Test
    fun test_launchLoginForAdmins_launchesCustomTab_regardlessOfLockState() {
        val testUrl = "https://example.com/services/oauth2/authorize"
        val browserCustomTabUrl = mockk<MediatorLiveData<String>>()
        every { browserCustomTabUrl.value } returns testUrl
        val selectedServer = mockk<MediatorLiveData<String>>()
        every { selectedServer.value } returns "https://example.com"
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { viewModel.browserCustomTabUrl } returns browserCustomTabUrl
        every { viewModel.selectedServer } returns selectedServer

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.launchLoginForAdminsAction() } answers { callOriginal() }

        activity.launchLoginForAdminsAction()

        verify(exactly = 1) { activity.launchBrowserCustomTab(testUrl, any(), eq(true), any()) }
        verify(exactly = 0) { activity.onBioAuthClick() }
    }

    // endregion

    // region Custom Tab toolbar color

    // Ephemeral browsing, buildCustomTabAuthorizeUrl, and isCallbackSchemeRegistered tests
    // are in BrowserAuthenticationManagerTest (methods moved to BrowserAuthenticationManager).

    // region Custom Tab toolbar color

    @Test
    fun customTabToolbarColor_withoutTopBarColor_usesLoginBackgroundColor() {
        assertEquals(
            LoginActivity.LOGIN_BACKGROUND_COLOR,
            LoginActivity.customTabToolbarColor(topBarColor = null),
        )
    }

    @Test
    fun customTabToolbarColor_withTopBarColor_usesAppProvidedColor() {
        val appColor = Color(red = 10, green = 20, blue = 30)
        assertEquals(appColor, LoginActivity.customTabToolbarColor(topBarColor = appColor))
    }


    // endregion (Custom Tab toolbar color)

    @Test
    fun testIsWelcomeDiscoveryUri() {
        val validUrl = "https://welcome.salesforce.com$SALESFORCE_WELCOME_DISCOVERY_URL_PATH?$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID=X&$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_VERSION=Y&$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CALLBACK_URL=Z"

        val nonHierarchicalUri = "mailto:test@example.com"

        val incorrectPathUrl = "https://welcome.salesforce.com/other/path?$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID=X&$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_VERSION=Y&$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CALLBACK_URL=Z"
        val emptyPathUrl = "https://welcome.salesforce.com?/$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID=X&$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_VERSION=Y&$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CALLBACK_URL=Z"
        val missingPathUrl = "https://welcome.salesforce.com?$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID=X&$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_VERSION=Y&$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CALLBACK_URL=Z"

        val missingClientIdUrl = "https://welcome.salesforce.com$SALESFORCE_WELCOME_DISCOVERY_URL_PATH?$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_VERSION=Y&$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CALLBACK_URL=Z"
        val missingClientVersionUrl = "https://welcome.salesforce.com$SALESFORCE_WELCOME_DISCOVERY_URL_PATH?$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID=X&$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CALLBACK_URL=Z"
        val missingCallbackUrl = "https://welcome.salesforce.com$SALESFORCE_WELCOME_DISCOVERY_URL_PATH?$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID=X&$SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_VERSION=Y"

        val otherUrl = "https://login.salesforce.com"

        assertTrue("Valid URI should return true", isSalesforceWelcomeDiscoveryMobileUrl(validUrl.toUri()))

        assertFalse("Non-hierarchical URI should return false", isSalesforceWelcomeDiscoveryMobileUrl(nonHierarchicalUri.toUri()))

        assertFalse("Incorrect path URI should return false", isSalesforceWelcomeDiscoveryMobileUrl(incorrectPathUrl.toUri()))
        assertFalse("Empty path URI should return false", isSalesforceWelcomeDiscoveryMobileUrl(emptyPathUrl.toUri()))
        assertFalse("Missing path URI should return false", isSalesforceWelcomeDiscoveryMobileUrl(missingPathUrl.toUri()))

        assertFalse("Missing client id parameter should return false", isSalesforceWelcomeDiscoveryMobileUrl(missingClientIdUrl.toUri()))

        assertFalse("Missing client version parameter should return false", isSalesforceWelcomeDiscoveryMobileUrl(missingClientVersionUrl.toUri()))

        assertFalse("Missing callback URL parameter should return false", isSalesforceWelcomeDiscoveryMobileUrl(missingCallbackUrl.toUri()))

        assertFalse("Non-welcome URL should return false", isSalesforceWelcomeDiscoveryMobileUrl(otherUrl.toUri()))
    }

    // region Salesforce Welcome Discovery

    @Test
    fun loginActivityPendingServerObserver_appliesPendingServer_onChange() {

        val pendingServer = "https://welcome.example.com/discovery"
        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.intent.data } returns null
        val observer = activity.PendingServerObserver(activity)
        observer.onChanged(pendingServer)
        verify(exactly = 1) { activity.viewModel.applyPendingServer(pendingLoginServer = pendingServer) }
    }

    @Test
    fun loginActivityPendingServerObserver_returns_onChangeMatchingIntentData() {

        val pendingServer = "https://www.example.com" // IETF-Reserved Test Domain
        val activity = mockk<LoginActivity>(relaxed = true)
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.intent.data } returns pendingServer.toUri()
        val observer = activity.PendingServerObserver(activity)
        observer.onChanged(pendingServer)
        verify(exactly = 0) { viewModel.applyPendingServer(pendingLoginServer = any()) }
    }

    @Test
    fun loginActivityPendingServerObserver_switchesDefaultOrSalesforceWelcomeDiscoveryLogin_onChangeIntentDataTogglesWelcomeDiscoveryUrlPath() {

        val pendingServerWelcomeDiscoveryUrlPath = "https://welcome.example.com/discovery"
        val activity = mockk<LoginActivity>(relaxed = true)
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.switchDefaultOrSalesforceWelcomeDiscoveryLogin(any()) } returns true
        val observer = activity.PendingServerObserver(activity)
        observer.onChanged(pendingServerWelcomeDiscoveryUrlPath)
        verify(exactly = 0) { viewModel.applyPendingServer(pendingLoginServer = any()) }
    }

    @Test
    fun loginActivityPendingServerObserver_switchesDefaultOrSalesforceWelcomeDiscoveryLogin_onChangeIntentDataPathOnlyTogglesWelcomeDiscoveryUrlPath() {

        val pendingServerWelcomeDiscoveryUrlPath = "https://welcome.example.com/discovery"
        val intent = mockk<Intent>(relaxed = true)
        every { intent.data } returns "https://welcome.example.com/other".toUri()
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.intent } returns intent
        every { activity.viewModel } returns viewModel
        every { activity.switchDefaultOrSalesforceWelcomeDiscoveryLogin(any()) } returns true
        val observer = activity.PendingServerObserver(activity)
        observer.onChanged(pendingServerWelcomeDiscoveryUrlPath)
        verify(exactly = 0) { viewModel.applyPendingServer(pendingLoginServer = any()) }
    }

    @Test
    fun loginActivityPendingServerObserver_switchesDefaultOrSalesforceWelcomeDiscoveryLogin_onChangeIntentDataHostOnlyTogglesWelcomeDiscoveryUrlPath() {

        val pendingServerWelcomeDiscoveryUrlPath = "https://welcome.example.com/discovery"
        val intent = mockk<Intent>(relaxed = true)
        every { intent.data } returns "https://other.example.com/discovery".toUri()
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.intent } returns intent
        every { activity.viewModel } returns viewModel
        every { activity.switchDefaultOrSalesforceWelcomeDiscoveryLogin(any()) } returns true
        val observer = activity.PendingServerObserver(activity)
        observer.onChanged(pendingServerWelcomeDiscoveryUrlPath)
        verify(exactly = 0) { viewModel.applyPendingServer(pendingLoginServer = any()) }
    }

    @Test
    fun loginActivityPendingServerObserver_switchesDefaultOrSalesforceWelcomeDiscoveryLogin_onChangeIntentDataHostPlusLoginHintExtras() {

        val pendingServerWelcomeDiscoveryUrlPath = "https://welcome.example.com/discovery"
        val intent = mockk<Intent>(relaxed = true)
        every { intent.getStringExtra(EXTRA_KEY_LOGIN_HINT) } returns "example_user@example.com"
        every { intent.getStringExtra(EXTRA_KEY_LOGIN_HOST) } returns "welcome.example.com"
        every { intent.data } returns "https://welcome.example.com/discovery".toUri()
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.intent } returns intent
        every { activity.viewModel } returns viewModel
        every { activity.switchDefaultOrSalesforceWelcomeDiscoveryLogin(any()) } returns true
        val observer = activity.PendingServerObserver(activity)
        observer.onChanged(pendingServerWelcomeDiscoveryUrlPath)
        verify(exactly = 0) { viewModel.applyPendingServer(pendingLoginServer = any()) }
    }

    @Test
    fun loginActivity_startsCorrectActivity_onStartDefaultLoginWithHintAndHost() {

        val loginHint = "ExampleUser@Example.com"
        val loginHost = "https://login.example.com"

        val context = mockk<Context>(relaxed = true)

        startDefaultLoginWithHintAndHost(
            context = context,
            loginHint = loginHint, // IETF-Reserved Test Domain
            loginHost = loginHost // IETF-Reserved Test Domain
        )

        verify(exactly = 1) {
            context.startActivity(
                match {
                    it.component?.className == LoginActivity::class.java.name
                    it.getStringExtra(EXTRA_KEY_LOGIN_HINT) == loginHint
                    it.getStringExtra(EXTRA_KEY_LOGIN_HOST) == loginHost
                    it.flags == FLAG_ACTIVITY_SINGLE_TOP
                }
            )
        }
    }

    @Test
    fun applySimulatedDiscoveryResult_noArmedResult_returnsFalse() {
        SalesforceSDKManager.getInstance().simulatedDiscoveryResult = null
        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.applySimulatedDiscoveryResultIfApplicable() } answers { callOriginal() }

        assertFalse(activity.applySimulatedDiscoveryResultIfApplicable())
    }

    @Test
    fun applySimulatedDiscoveryResult_armedResult_consumesAndReturnsTrue() {
        val sdkManager = SalesforceSDKManager.getInstance()
        sdkManager.simulatedDiscoveryResult = SimulatedDiscoveryResult(
            loginHint = "user@example.com",
            loginHost = "test.my.example.com",
        )
        try {
            val loginUrl = mockk<MediatorLiveData<String>>(relaxed = true)
            val viewModel = mockk<LoginViewModel>(relaxed = true)
            every { viewModel.loginUrl } returns loginUrl
            val activity = mockk<LoginActivity>(relaxed = true)
            every { activity.viewModel } returns viewModel
            every { activity.applySimulatedDiscoveryResultIfApplicable() } answers { callOriginal() }

            assertTrue(activity.applySimulatedDiscoveryResultIfApplicable())
            // Armed result is consumed (cleared) on apply.
            org.junit.Assert.assertNull(sdkManager.simulatedDiscoveryResult)
            // WebView is reset so the next reload isn't suppressed by same-host short-circuit.
            verify(exactly = 1) { loginUrl.value = ABOUT_BLANK }
        } finally {
            sdkManager.simulatedDiscoveryResult = null
        }
    }

    @Test
    fun switchDefaultOrSalesforceWelcomeDiscoveryLogin_consumesArmedSimulationInsteadOfLoadingDiscoveryWebView() {
        val sdkManager = SalesforceSDKManager.getInstance()
        sdkManager.simulatedDiscoveryResult = SimulatedDiscoveryResult(
            loginHint = "user@example.com",
            loginHost = "test.my.example.com",
        )
        try {
            val loginUrl = mockk<MediatorLiveData<String>>(relaxed = true)
            val viewModel = mockk<LoginViewModel>(relaxed = true)
            every { viewModel.loginUrl } returns loginUrl
            val activity = mockk<LoginActivity>(relaxed = true)
            every { activity.viewModel } returns viewModel
            every { activity.applySimulatedDiscoveryResultIfApplicable() } answers { callOriginal() }
            every { activity.switchDefaultOrSalesforceWelcomeDiscoveryLogin(any()) } answers { callOriginal() }

            assertTrue(
                activity.switchDefaultOrSalesforceWelcomeDiscoveryLogin(
                    "https://welcome.example.com/discovery".toUri()
                )
            )
            // Discovery WebView intent should NOT be dispatched - the simulation hook handled it.
            verify(exactly = 0) {
                activity.startActivity(match { it.data?.path?.contains("/discovery") == true })
            }
            org.junit.Assert.assertNull(sdkManager.simulatedDiscoveryResult)
        } finally {
            sdkManager.simulatedDiscoveryResult = null
        }
    }

    @Test
    fun applySalesforceWelcomeLoginHintAndHost_setsPendingServer_andDoesNotPersistToLoginServerManager() {
        val loginHost = "acme.my.salesforce.com"
        val loginHint = "user@acme.com"
        val expectedLoginUrl = "https://$loginHost"

        val intent = mockk<Intent>(relaxed = true)
        every { intent.getStringExtra(EXTRA_KEY_LOGIN_HINT) } returns loginHint
        every { intent.getStringExtra(EXTRA_KEY_LOGIN_HOST) } returns loginHost

        val pendingServer = mockk<MediatorLiveData<String>>(relaxed = true)
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { viewModel.pendingServer } returns pendingServer
        every { viewModel.loginHint = any() } just Runs

        val sdkManager = SalesforceSDKManager.getInstance()
        val originalSelectedServer = sdkManager.loginServerManager.selectedLoginServer
        val originalServersCount = sdkManager.loginServerManager.loginServers.size

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.applySalesforceWelcomeLoginHintAndHost(intent) } answers { callOriginal() }

        activity.applySalesforceWelcomeLoginHintAndHost(intent)

        verify(exactly = 1) { viewModel.loginHint = loginHint }
        verify(exactly = 1) { pendingServer.value = expectedLoginUrl }
        org.junit.Assert.assertEquals(
            originalSelectedServer,
            sdkManager.loginServerManager.selectedLoginServer
        )
        org.junit.Assert.assertEquals(
            originalServersCount,
            sdkManager.loginServerManager.loginServers.size
        )
        org.junit.Assert.assertNull(
            sdkManager.loginServerManager.getLoginServerFromURL(expectedLoginUrl)
        )
    }

    @Test
    fun applySalesforceWelcomeLoginHintAndHost_withoutLoginHostExtra_doesNotTouchPendingServer() {
        val loginHint = "user@acme.com"

        val intent = mockk<Intent>(relaxed = true)
        every { intent.getStringExtra(EXTRA_KEY_LOGIN_HINT) } returns loginHint
        every { intent.getStringExtra(EXTRA_KEY_LOGIN_HOST) } returns null

        val pendingServer = mockk<MediatorLiveData<String>>(relaxed = true)
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { viewModel.pendingServer } returns pendingServer
        every { viewModel.loginHint = any() } just Runs

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.applySalesforceWelcomeLoginHintAndHost(intent) } answers { callOriginal() }

        activity.applySalesforceWelcomeLoginHintAndHost(intent)

        verify(exactly = 1) { viewModel.loginHint = loginHint }
        verify(exactly = 0) { pendingServer.value = any() }
    }

    // endregion

    // region handleBackBehavior (W-23731759 — non-dismissable login picker)

    @Test
    fun test_handleBackBehavior_fromPicker_noAccounts_movesTaskToBack() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        mockkObject(SalesforceSDKManager)
        mockkObject(SalesforceSDKManager.Companion)
        every { SalesforceSDKManager.getInstance() } returns sdkManager
        every { sdkManager.nativeLoginActivity } returns null
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.locked } returns false
        every { sdkManager.biometricAuthenticationManager } returns bioAuthManager
        val userAccountManager = mockk<UserAccountManager>(relaxed = true)
        every { sdkManager.userAccountManager } returns userAccountManager
        every { userAccountManager.authenticatedUsers } returns null

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.handleBackBehavior() } answers { callOriginal() }

        activity.handleBackBehavior()

        verify(exactly = 1) { activity.moveTaskToBack(true) }
        verify(exactly = 0) { activity.finish() }
    }

    @Test
    fun test_handleBackBehavior_fromPicker_hasAccount_finishes() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        mockkObject(SalesforceSDKManager)
        mockkObject(SalesforceSDKManager.Companion)
        every { SalesforceSDKManager.getInstance() } returns sdkManager
        every { sdkManager.nativeLoginActivity } returns null
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.locked } returns false
        every { sdkManager.biometricAuthenticationManager } returns bioAuthManager
        val userAccountManager = mockk<UserAccountManager>(relaxed = true)
        every { sdkManager.userAccountManager } returns userAccountManager
        every { userAccountManager.authenticatedUsers } returns listOf(mockk(relaxed = true))

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.handleBackBehavior() } answers { callOriginal() }

        activity.handleBackBehavior()

        verify(exactly = 1) { activity.setResult(RESULT_CANCELED) }
        verify(exactly = 1) { activity.finish() }
        verify(exactly = 0) { activity.moveTaskToBack(any()) }
    }

    @Test
    fun test_handleBackBehavior_fromPicker_biometricLocked_doesNothing() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        mockkObject(SalesforceSDKManager)
        mockkObject(SalesforceSDKManager.Companion)
        every { SalesforceSDKManager.getInstance() } returns sdkManager
        every { sdkManager.nativeLoginActivity } returns null
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.locked } returns true
        every { sdkManager.biometricAuthenticationManager } returns bioAuthManager

        val viewModel = mockk<LoginViewModel>(relaxed = true)
        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.handleBackBehavior() } answers { callOriginal() }

        activity.handleBackBehavior()

        verify(exactly = 0) { activity.finish() }
        verify(exactly = 0) { activity.moveTaskToBack(any()) }
    }

    @Test
    fun test_handleBackBehavior_fromPicker_nativeLogin_earlyReturns() {
        val sdkManager = mockk<SalesforceSDKManager>(relaxed = true)
        mockkObject(SalesforceSDKManager)
        mockkObject(SalesforceSDKManager.Companion)
        every { SalesforceSDKManager.getInstance() } returns sdkManager
        every { sdkManager.nativeLoginActivity } returns LoginActivity::class.java

        val viewModel = mockk<LoginViewModel>(relaxed = true)
        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.handleBackBehavior() } answers { callOriginal() }

        activity.handleBackBehavior()

        verify(exactly = 1) { activity.setResult(RESULT_CANCELED) }
        verify(exactly = 1) { activity.finish() }
        // The early return must prevent moveTaskToBack from also running.
        verify(exactly = 0) { activity.moveTaskToBack(any()) }
    }

    // endregion

    // region clearWebView (W-23731759 — non-dismissable login picker)

    @Test
    fun test_clearWebView_showServerPickerTrue_showsPicker() {
        val loginUrl = mockk<MediatorLiveData<String>>(relaxed = true)
        val showServerPicker = mockk<androidx.compose.runtime.MutableState<Boolean>>(relaxed = true)
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { viewModel.loginUrl } returns loginUrl
        every { viewModel.showServerPicker } returns showServerPicker
        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.runOnUiThread(any()) } answers { firstArg<Runnable>().run() }
        every { activity.clearWebView(any()) } answers { callOriginal() }

        activity.clearWebView(showServerPicker = true)

        verify(exactly = 1) { loginUrl.value = ABOUT_BLANK }
        verify(exactly = 1) { showServerPicker.value = true }
    }

    @Test
    fun test_clearWebView_showServerPickerFalse_doesNotShowPicker() {
        val loginUrl = mockk<MediatorLiveData<String>>(relaxed = true)
        val showServerPicker = mockk<androidx.compose.runtime.MutableState<Boolean>>(relaxed = true)
        val viewModel = mockk<LoginViewModel>(relaxed = true)
        every { viewModel.loginUrl } returns loginUrl
        every { viewModel.showServerPicker } returns showServerPicker
        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.runOnUiThread(any()) } answers { firstArg<Runnable>().run() }
        every { activity.clearWebView(any()) } answers { callOriginal() }

        activity.clearWebView(showServerPicker = false)

        verify(exactly = 1) { loginUrl.value = ABOUT_BLANK }
        verify(exactly = 0) { showServerPicker.value = any() }
    }

    // endregion

    // region shouldAutoPresentBiometricOnCreate / onAuthFlowFinished (W-22831383 — automaticPresentation)

    @Test
    fun shouldAutoPresentBiometricOnCreate_lockedOptedInAutomatic_showBiometricExtraAbsent_returnsTrue() {
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.locked } returns true
        every { bioAuthManager.hasBiometricOptedIn() } returns true
        every { bioAuthManager.automaticPresentation } returns true

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.intent } returns Intent()
        every { activity.shouldAutoPresentBiometricOnCreate(any()) } answers { callOriginal() }

        assertTrue(activity.shouldAutoPresentBiometricOnCreate(bioAuthManager))
    }

    @Test
    fun shouldAutoPresentBiometricOnCreate_automaticPresentationFalse_returnsFalse() {
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.locked } returns true
        every { bioAuthManager.hasBiometricOptedIn() } returns true
        every { bioAuthManager.automaticPresentation } returns false

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.intent } returns Intent()
        every { activity.shouldAutoPresentBiometricOnCreate(any()) } answers { callOriginal() }

        assertFalse(activity.shouldAutoPresentBiometricOnCreate(bioAuthManager))
    }

    @Test
    fun shouldAutoPresentBiometricOnCreate_notLocked_returnsFalse() {
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.locked } returns false
        every { bioAuthManager.hasBiometricOptedIn() } returns true
        every { bioAuthManager.automaticPresentation } returns true

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.intent } returns Intent()
        every { activity.shouldAutoPresentBiometricOnCreate(any()) } answers { callOriginal() }

        assertFalse(activity.shouldAutoPresentBiometricOnCreate(bioAuthManager))
    }

    @Test
    fun shouldAutoPresentBiometricOnCreate_notOptedIn_returnsFalse() {
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.locked } returns true
        every { bioAuthManager.hasBiometricOptedIn() } returns false
        every { bioAuthManager.automaticPresentation } returns true

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.intent } returns Intent()
        every { activity.shouldAutoPresentBiometricOnCreate(any()) } answers { callOriginal() }

        assertFalse(activity.shouldAutoPresentBiometricOnCreate(bioAuthManager))
    }

    @Test
    fun shouldAutoPresentBiometricOnCreate_showBiometricExtraFalse_returnsFalse() {
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.locked } returns true
        every { bioAuthManager.hasBiometricOptedIn() } returns true
        every { bioAuthManager.automaticPresentation } returns true

        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.intent } returns Intent().apply {
            putExtra(BiometricAuthenticationManager.SHOW_BIOMETRIC, false)
        }
        every { activity.shouldAutoPresentBiometricOnCreate(any()) } answers { callOriginal() }

        assertFalse(activity.shouldAutoPresentBiometricOnCreate(bioAuthManager))
    }

    @Test
    fun shouldAutoPresentBiometricOnCreate_nullManager_returnsFalse() {
        val activity = mockk<LoginActivity>(relaxed = true)
        every { activity.intent } returns Intent()
        every { activity.shouldAutoPresentBiometricOnCreate(any()) } answers { callOriginal() }

        assertFalse(activity.shouldAutoPresentBiometricOnCreate(null))
    }

    @Test
    fun onAuthFlowFinished_automaticPresentationFalse_finishesImmediately() {
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalBioAuthManager = sdkManager.biometricAuthenticationManager
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.enabled } returns true
        every { bioAuthManager.automaticPresentation } returns false
        every { bioAuthManager.hasBiometricOptedIn() } returns false
        sdkManager.biometricAuthenticationManager = bioAuthManager

        try {
            var finishCalls = 0
            var proceedCalls = 0

            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val activity = object : LoginActivity() {
                    override fun finish() {
                        finishCalls += 1
                    }
                }
                activity.onAuthFlowFinished { proceedCalls += 1 }
            }

            assertTrue("Should proceed immediately when automaticPresentation is false.", proceedCalls == 1)
            assertTrue("Should finish immediately when automaticPresentation is false.", finishCalls == 1)
        } finally {
            sdkManager.biometricAuthenticationManager = originalBioAuthManager
        }
    }

    @Test
    fun onAuthFlowFinished_alreadyOptedIn_finishesImmediately() {
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalBioAuthManager = sdkManager.biometricAuthenticationManager
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.enabled } returns true
        every { bioAuthManager.automaticPresentation } returns true
        every { bioAuthManager.hasBiometricOptedIn() } returns true
        every { bioAuthManager.hasBiometricOptInDecision() } returns true
        sdkManager.biometricAuthenticationManager = bioAuthManager

        try {
            var finishCalls = 0
            var proceedCalls = 0

            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val activity = object : LoginActivity() {
                    override fun finish() {
                        finishCalls += 1
                    }
                }
                activity.onAuthFlowFinished { proceedCalls += 1 }
            }

            assertTrue("Should proceed immediately when already opted in.", proceedCalls == 1)
            assertTrue("Should finish immediately when already opted in.", finishCalls == 1)
        } finally {
            sdkManager.biometricAuthenticationManager = originalBioAuthManager
        }
    }

    @Test
    fun onAuthFlowFinished_previouslyDeclined_finishesImmediatelyWithoutReprompting() {
        // Regression test: a user who chose "Use Password" (declined) must not be re-prompted
        // on every subsequent login. hasBiometricOptedIn() is false in this case (the user did
        // not opt in), but hasBiometricOptInDecision() is true (the user already responded).
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalBioAuthManager = sdkManager.biometricAuthenticationManager
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.enabled } returns true
        every { bioAuthManager.automaticPresentation } returns true
        every { bioAuthManager.hasBiometricOptedIn() } returns false
        every { bioAuthManager.hasBiometricOptInDecision() } returns true
        sdkManager.biometricAuthenticationManager = bioAuthManager

        try {
            var finishCalls = 0
            var proceedCalls = 0

            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val activity = object : LoginActivity() {
                    override fun finish() {
                        finishCalls += 1
                    }
                }
                activity.onAuthFlowFinished { proceedCalls += 1 }
            }

            assertTrue("Should proceed immediately when the user already declined.", proceedCalls == 1)
            assertTrue("Should finish immediately when the user already declined.", finishCalls == 1)
        } finally {
            sdkManager.biometricAuthenticationManager = originalBioAuthManager
        }
    }

    @Test
    fun onAuthFlowFinished_notEnabled_finishesImmediately() {
        val sdkManager = SalesforceSDKManager.getInstance()
        val originalBioAuthManager = sdkManager.biometricAuthenticationManager
        val bioAuthManager = mockk<BiometricAuthenticationManager>(relaxed = true)
        every { bioAuthManager.enabled } returns false
        every { bioAuthManager.automaticPresentation } returns true
        every { bioAuthManager.hasBiometricOptedIn() } returns false
        every { bioAuthManager.hasBiometricOptInDecision() } returns false
        sdkManager.biometricAuthenticationManager = bioAuthManager

        try {
            var finishCalls = 0
            var proceedCalls = 0

            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val activity = object : LoginActivity() {
                    override fun finish() {
                        finishCalls += 1
                    }
                }
                activity.onAuthFlowFinished { proceedCalls += 1 }
            }

            assertTrue("Should proceed immediately when biometric auth is not enabled.", proceedCalls == 1)
            assertTrue("Should finish immediately when biometric auth is not enabled.", finishCalls == 1)
        } finally {
            sdkManager.biometricAuthenticationManager = originalBioAuthManager
        }
    }

    // endregion

    private fun emptyAttemptSnapshot() = LoginViewModel.LaunchAttemptSnapshot(
        loginServerUrl = "",
        oAuthConfig = com.salesforce.androidsdk.config.OAuthConfig("", ""),
        codeVerifier = "",
        pendingCredentialsId = null,
        resolvedConsumerKey = "",
        appAttestationTransaction = AppAttestationTransaction(enabled = false),
    )

    // region handleBrowserCustomTabReady / onBiometricPromptDismissedWithoutSuccess
    // (one-shot suppression of the lock-time Custom Tab launch race)
    //
    // Note: handleBrowserCustomTabReady and onBiometricPromptDismissedWithoutSuccess read/write
    // suppressInitialCustomTabLaunch/suppressedCustomTabUrl as same-class field accesses (Kotlin
    // emits direct GETFIELD/PUTFIELD for these, not accessor calls), which bypasses mockk's
    // every {...} getter stubbing under callOriginal() the same way it bypasses verify on same-class
    // setter calls (see the note on adminLoginCustomTabLauncher above). So preconditions here are
    // set directly on the mock's real backing field via reflection instead of mockk stubs.

    /**
     * The very first Custom Tab launch attempt after auto-presenting the lock-time biometric
     * prompt must be deferred rather than launched, so it doesn't race the prompt.
     */
    @Test
    fun handleBrowserCustomTabReady_whenSuppressionArmed_doesNotLaunch() {
        val testUrl = "https://example.com/services/oauth2/authorize"
        val activity = mockk<LoginActivity>(relaxed = true)
        setSuppressInitialCustomTabLaunch(activity, true)
        every { activity.handleBrowserCustomTabReady(any(), any()) } answers { callOriginal() }

        activity.handleBrowserCustomTabReady(testUrl, emptyAttemptSnapshot())

        verify(exactly = 0) { activity.launchBrowserCustomTab(any(), any(), any(), any()) }
    }

    /**
     * Once the one-shot suppression has already been consumed (or was never armed -- e.g. a
     * server picked from the picker), every later Custom Tab launch must go through immediately.
     */
    @Test
    fun handleBrowserCustomTabReady_whenSuppressionNotArmed_launchesImmediately() {
        val testUrl = "https://example.com/services/oauth2/authorize"
        val activity = mockk<LoginActivity>(relaxed = true)
        setSuppressInitialCustomTabLaunch(activity, false)
        every { activity.handleBrowserCustomTabReady(any(), any()) } answers { callOriginal() }

        activity.handleBrowserCustomTabReady(testUrl, emptyAttemptSnapshot())

        verify(exactly = 1) { activity.launchBrowserCustomTab(testUrl, any(), eq(false), any()) }
    }

    /**
     * Regression guard: if the lock-time biometric prompt is cancelled/fails before the
     * authorization URL request completes, dismissing the prompt must not spuriously launch a
     * Custom Tab -- there is nothing to launch yet.
     */
    @Test
    fun onBiometricPromptDismissedWithoutSuccess_beforeUrlReady_doesNotLaunch() {
        val activity = mockk<LoginActivity>(relaxed = true)
        setSuppressedCustomTabUrl(activity, null)
        every { activity.onBiometricPromptDismissedWithoutSuccess() } answers { callOriginal() }

        activity.onBiometricPromptDismissedWithoutSuccess()

        verify(exactly = 0) { activity.launchBrowserCustomTab(any(), any(), any(), any()) }
    }

    /**
     * Regression guard: if the authorization URL was already deferred by
     * [handleBrowserCustomTabReady] before the prompt was dismissed, dismissing the prompt (e.g.
     * via cancel) must launch that deferred URL immediately -- this is the auto-fallback to
     * Advanced Auth on biometric cancel.
     */
    @Test
    fun onBiometricPromptDismissedWithoutSuccess_afterUrlReady_launchesDeferredUrl() {
        val testUrl = "https://example.com/services/oauth2/authorize"
        val activity = mockk<LoginActivity>(relaxed = true)
        setSuppressedCustomTabUrl(activity, testUrl)
        every { activity.onBiometricPromptDismissedWithoutSuccess() } answers { callOriginal() }

        activity.onBiometricPromptDismissedWithoutSuccess()

        verify(exactly = 1) { activity.launchBrowserCustomTab(testUrl, any(), eq(false), any()) }
    }

    // endregion

    // region handleBiometricCanAuthenticateResult (every non-success branch falls back to Advanced
    // Auth so a biometrically-locked device that can't present the prompt isn't stranded behind the
    // suppressed lock-time Custom Tab launch)
    //
    // Note: the BIOMETRIC_SUCCESS branch is not unit tested here -- it reads the private
    // biometricPrompt/promptInfo getters, which construct real androidx.biometric objects from the
    // activity (mockk can't stub private members, so callOriginal runs them for real and they crash
    // on a mock activity). That branch is unchanged by this fix and shows the prompt as before.

    /**
     * The "this should never happen" error codes can't present a prompt and offer no setup button,
     * so they must immediately fall back to Advanced Auth.
     */
    @Test
    fun handleBiometricCanAuthenticateResult_whenUnrecoverableError_fallsBackToAdvancedAuth() {
        val unrecoverableCodes = listOf(
            BIOMETRIC_ERROR_NO_HARDWARE,
            BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED,
            BIOMETRIC_ERROR_UNSUPPORTED,
            BIOMETRIC_STATUS_UNKNOWN,
            BIOMETRIC_ERROR_IDENTITY_CHECK_NOT_ACTIVE,
        )

        unrecoverableCodes.forEach { code ->
            val viewModel = mockk<LoginViewModel>(relaxed = true)
            val activity = mockk<LoginActivity>(relaxed = true)
            every { activity.viewModel } returns viewModel
            every { activity.handleBiometricCanAuthenticateResult(any()) } answers { callOriginal() }

            activity.handleBiometricCanAuthenticateResult(code)

            verify(exactly = 1) { activity.onBiometricPromptDismissedWithoutSuccess() }
            // The prompt is never shown for these codes.
            verify(exactly = 0) { viewModel.biometricPromptShowing.value = true }
        }
    }

    /**
     * The hardware-unavailable / none-enrolled codes still configure the OS-enrollment setup button
     * (so the user can enroll and return), AND immediately fall back to Advanced Auth so login can
     * proceed even if they never tap that button.
     */
    @Test
    fun handleBiometricCanAuthenticateResult_whenSetupNeeded_configuresButtonAndFallsBackToAdvancedAuth() {
        val setupCodes = listOf(
            BIOMETRIC_ERROR_HW_UNAVAILABLE,
            BIOMETRIC_ERROR_NONE_ENROLLED,
        )

        setupCodes.forEach { code ->
            val viewModel = mockk<LoginViewModel>(relaxed = true)
            val activity = mockk<LoginActivity>(relaxed = true)
            every { activity.viewModel } returns viewModel
            every { activity.handleBiometricCanAuthenticateResult(any()) } answers { callOriginal() }

            activity.handleBiometricCanAuthenticateResult(code)

            // Setup button is still configured for this branch.
            verify(exactly = 1) { viewModel.biometricAuthenticationButtonAction.value = any() }
            verify { viewModel.biometricAuthenticationButtonText.intValue = any() }
            // And Advanced Auth is shown immediately.
            verify(exactly = 1) { activity.onBiometricPromptDismissedWithoutSuccess() }
        }
    }

    // endregion

    // region Biometric deferral — attempt context captured at URL-generation time (finding 3)

    /**
     * Regression guard: the biometric deferral path stores [suppressedCustomTabUrl] but
     * previously read the attempt context (oAuthConfig, codeVerifier, server, DPoP ID) from
     * the ViewModel at launch time, which may be AFTER a concurrent server selection change.
     * [handleBrowserCustomTabReady] must snapshot the ViewModel NOW and pass those values
     * to [launchBrowserCustomTab] when the prompt is eventually dismissed.
     */
    @Test
    fun handleBrowserCustomTabReady_suppressed_capturesAttemptContextAtDeferralTime() {
        val configA = com.salesforce.androidsdk.config.OAuthConfig("keyA", "testsfdc://callback")
        val verifierA = "verifierA"
        val serverA = "https://serverA.salesforce.com"
        val credIdA = "credA"

        val snapshot = LoginViewModel.LaunchAttemptSnapshot(
            loginServerUrl = serverA,
            oAuthConfig = configA,
            codeVerifier = verifierA,
            pendingCredentialsId = credIdA,
            resolvedConsumerKey = "keyA",
            appAttestationTransaction = AppAttestationTransaction(enabled = false),
        )

        // handleBrowserCustomTabReady now takes a snapshot directly — no ViewModel reads needed.
        val activity = mockk<LoginActivity>(relaxed = true)
        setSuppressInitialCustomTabLaunch(activity, true)
        every { activity.handleBrowserCustomTabReady(any(), any()) } answers { callOriginal() }

        activity.handleBrowserCustomTabReady("https://serverA.salesforce.com/authorize", snapshot)

        // Verify the snapshot was stored verbatim — no ViewModel re-read, no field-by-field copy.
        val stored = LoginActivity::class.java
            .getDeclaredField("suppressedAttemptContext")
            .apply { isAccessible = true }
            .get(activity) as? LoginViewModel.LaunchAttemptSnapshot
        assertEquals("suppressedAttemptContext should equal the passed snapshot", snapshot, stored)
        // launchBrowserCustomTab must NOT have been called yet.
        verify(exactly = 0) { activity.launchBrowserCustomTab(any(), any(), any(), any()) }
    }

    @Test
    fun onBiometricPromptDismissedWithoutSuccess_launchesWithDeferredContext() {
        val configA = com.salesforce.androidsdk.config.OAuthConfig("keyA", "testsfdc://callback")
        val verifierA = "verifierA"
        val serverA = "https://serverA.salesforce.com"
        val credIdA = "credA"
        val testUrl = "https://serverA.salesforce.com/authorize"

        val activity = mockk<LoginActivity>(relaxed = true)
        // Pre-arm the deferred state as if handleBrowserCustomTabReady captured server A context.
        setSuppressedCustomTabUrl(activity, testUrl)
        val deferredCtx = LoginViewModel.LaunchAttemptSnapshot(
            loginServerUrl = serverA,
            oAuthConfig = configA,
            codeVerifier = verifierA,
            pendingCredentialsId = credIdA,
            resolvedConsumerKey = "cb-key",
            appAttestationTransaction = AppAttestationTransaction(enabled = false),
        )
        LoginActivity::class.java.getDeclaredField("suppressedAttemptContext")
            .apply { isAccessible = true }
            .set(activity, deferredCtx)
        every { activity.onBiometricPromptDismissedWithoutSuccess() } answers { callOriginal() }

        activity.onBiometricPromptDismissedWithoutSuccess()

        // launchBrowserCustomTab must be called with the deferred snapshot, not a live ViewModel read.
        // resolvedConsumerKey "cb-key" must be in the deferredContext, not read fresh from the ViewModel.
        verify(exactly = 1) {
            activity.launchBrowserCustomTab(
                url = testUrl,
                launcher = any(),
                isAdminLogin = eq(false),
                deferredContext = eq(deferredCtx),
            )
        }
    }

    // endregion

    // isCallbackSchemeRegistered tests moved to BrowserAuthenticationManagerTest

    // region onCompleted — consumerKeyOverride delegation

    /**
     * Verifies that [LoginActivity.buildBrowserOnCompleted] forwards
     * [com.salesforce.androidsdk.auth.BrowserAttemptContext.resolvedConsumerKey] as
     * `consumerKeyOverride` when it calls [LoginViewModel.onWebServerFlowComplete], ensuring the
     * launch-time consumer key (which may differ from the live `clientId` override) reaches both
     * token exchange and account creation.
     */
    @Test
    fun loginActivity_onCompleted_passesAttemptContextDirectlyToExchange() {
        val snappedConfig = com.salesforce.androidsdk.config.OAuthConfig(
            "snap-config-key",  // intentionally different from consumerKeyOverride so the test
                               // proves the override wins, not the config fallback
            "snap://cb",
        )
        val mockVm = mockk<LoginViewModel>(relaxed = true)

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val activity = object : LoginActivity() {
                override val viewModel = mockVm
            }
            val attempt = com.salesforce.androidsdk.auth.BrowserAttemptContext(
                oAuthConfig = snappedConfig,
                codeVerifier = "snap",
                isAdminLogin = false,
                loginServerUrl = "https://acme.my.salesforce.com",
                pendingCredentialsId = "cred-id-123",
                resolvedConsumerKey = "snap-key",
                appAttestationEnabled = false,
            )
            // Fire the production buildBrowserOnCompleted callback (success path)
            activity.browserAuthManager.onCompleted?.invoke("AUTH_CODE", null, null, attempt)
        }

        // Assert the callback forwards all override params including consumerKeyOverride.
        verify {
            mockVm.onWebServerFlowComplete(
                any(),
                any(), any(),
                loginServer = eq("https://acme.my.salesforce.com"),
                codeVerifierOverride = eq("snap"),
                oAuthConfigOverride = eq(snappedConfig),
                pendingCredentialsIdOverride = eq("cred-id-123"),
                pendingCredentialsIdOverrideSet = eq(true),
                consumerKeyOverride = eq("snap-key"),
                tokenMigration = any(),
                appAttestationTransactionOverride = any(),
                onAuthFlowFinished = any(),
            )
        }
    }

    /**
     * Regression guard: [handleBrowserCustomTabReady] must forward the [LoginViewModel.LaunchAttemptSnapshot]
     * it receives verbatim to [launchBrowserCustomTab] as [deferredContext]. The snapshot carries
     * every input that was used to build the authorization URL — including the consumer key captured
     * at URL-build time — so no live ViewModel field is re-read between URL generation and launch.
     */
    @Test
    fun handleBrowserCustomTabReady_passesSnapshotFromGenerationNotFromViewModel() {
        val testUrl = "https://example.com/services/oauth2/authorize"
        val config = com.salesforce.androidsdk.config.OAuthConfig("consumer-key-at-url-build-time", "testsfdc://cb")

        val snapshot = LoginViewModel.LaunchAttemptSnapshot(
            loginServerUrl = "https://example.com",
            oAuthConfig = config,
            codeVerifier = "verifier-at-url-build-time",
            pendingCredentialsId = null,
            resolvedConsumerKey = "consumer-key-at-url-build-time",
            appAttestationTransaction = AppAttestationTransaction(enabled = false),
        )

        val activity = mockk<LoginActivity>(relaxed = true)
        setSuppressInitialCustomTabLaunch(activity, false)
        every { activity.handleBrowserCustomTabReady(any(), any()) } answers { callOriginal() }

        activity.handleBrowserCustomTabReady(testUrl, snapshot)

        // launchBrowserCustomTab must receive the snapshot verbatim as deferredContext —
        // the Activity must not re-read any ViewModel field or drop the snapshot.
        verify(exactly = 1) {
            activity.launchBrowserCustomTab(
                url = testUrl,
                launcher = any(),
                isAdminLogin = eq(false),
                deferredContext = eq(snapshot),
            )
        }
    }

    // endregion

    // region W-25488365: App Attestation Transaction in Browser Attempt Snapshot

    // Helper: build a LaunchAttemptSnapshot for Activity wiring tests.
    private fun makeAttemptSnapshot(
        appAttestationEnabled: Boolean,
    ) = LoginViewModel.LaunchAttemptSnapshot(
        loginServerUrl = "https://test.salesforce.com",
        oAuthConfig = OAuthConfig("consumer-key", "testsfdc://callback"),
        codeVerifier = "test-verifier",
        pendingCredentialsId = null,
        resolvedConsumerKey = "consumer-key",
        appAttestationTransaction = AppAttestationTransaction(enabled = appAttestationEnabled),
    )

    // LA-1: appAttestationEnabledFromContext extracts .enabled from the snapshot correctly.
    //
    // The extraction `deferredContext?.appAttestationTransaction?.enabled ?: false` is extracted
    // into appAttestationEnabledFromContext so it can be tested in isolation without running the
    // full launchBrowserCustomTab body. Running launchBrowserCustomTab via callOriginal() calls
    // SalesforceSDKManager and creates enough live objects to OOM the test runner across the
    // full class run. Calling callOriginal() on the small extraction helper is cheap and direct.
    @Test
    fun appAttestationEnabledFromContext_withEnabledSnapshot_returnsTrue() {
        val snapshot = makeAttemptSnapshot(appAttestationEnabled = true)
        val activity = mockk<LoginActivity>()
        every { activity.appAttestationEnabledFromContext(any()) } answers { callOriginal() }
        assertTrue(activity.appAttestationEnabledFromContext(snapshot))
    }

    @Test
    fun appAttestationEnabledFromContext_withDisabledSnapshot_returnsFalse() {
        val snapshot = makeAttemptSnapshot(appAttestationEnabled = false)
        val activity = mockk<LoginActivity>()
        every { activity.appAttestationEnabledFromContext(any()) } answers { callOriginal() }
        assertFalse(activity.appAttestationEnabledFromContext(snapshot))
    }

    @Test
    fun appAttestationEnabledFromContext_withNullContext_returnsFalse() {
        val activity = mockk<LoginActivity>()
        every { activity.appAttestationEnabledFromContext(any()) } answers { callOriginal() }
        assertFalse(activity.appAttestationEnabledFromContext(null))
    }

    // LA-1b (deferred/biometric path): when biometric suppression defers a browser launch,
    // the deferred snapshot’s appAttestationTransaction.enabled=true is forwarded to
    // launchBrowserCustomTab. Follows the existing onBiometricPromptDismissedWithoutSuccess
    // test pattern (relaxed mock, callOriginal only on the method under test).
    @Test
    fun onBiometricPromptDismissedWithoutSuccess_deferredAttemptWithEnabledAttestation_launchesBrowserWithEnabledSnapshot() {
        val snapshot = makeAttemptSnapshot(appAttestationEnabled = true)
        val testUrl = "https://test.salesforce.com/authorize"

        val activity = mockk<LoginActivity>(relaxed = true)
        setSuppressedCustomTabUrl(activity, testUrl)
        LoginActivity::class.java
            .getDeclaredField("suppressedAttemptContext")
            .apply { isAccessible = true }
            .set(activity, snapshot)
        every { activity.onBiometricPromptDismissedWithoutSuccess() } answers { callOriginal() }

        activity.onBiometricPromptDismissedWithoutSuccess()

        // launchBrowserCustomTab must be called with the deferred snapshot carrying enabled=true.
        // Combined with LA-1 (appAttestationEnabledFromContext), this covers the full deferred
        // biometric path end-to-end.
        verify(exactly = 1) {
            activity.launchBrowserCustomTab(
                url = testUrl, launcher = any(), isAdminLogin = eq(false),
                deferredContext = match { it?.appAttestationTransaction?.enabled == true },
            )
        }
    }

    // LA-2: buildBrowserOnCompleted constructs AppAttestationTransaction(enabled) correctly.
    // Verifies that enabled=true is forwarded to onWebServerFlowComplete, not inverted or dropped.
    //
    // Uses mockk<LoginActivity>() (a pure proxy) rather than object : LoginActivity().
    // A live Activity runs the real class initializer: browserAuthManager, Compose states, and
    // LiveData all hold strong references to the MockK mock through the captured closures in
    // buildBrowserOnCompleted. After unmockkAll() MockK clears its own registry, but the live
    // Activity's real fields still hold the mock — the graph never gets collected across the
    // full test suite and exhausts the heap. A pure proxy has no initializer chain; MockK can
    // fully release both objects on unmockkAll().
    @Test
    fun buildBrowserOnCompleted_constructsCorrectTransactionOverride() {
        val mockViewModel = mockk<LoginViewModel>(relaxed = true)

        // Pure proxy — no real Activity initializer runs.
        val activity = mockk<LoginActivity>()
        every { activity.viewModel } returns mockViewModel
        every { activity.buildBrowserOnCompleted() } answers { callOriginal() }

        val attemptContext = BrowserAttemptContext(
            oAuthConfig = OAuthConfig("key", "testsfdc://callback"),
            codeVerifier = "test-verifier",
            isAdminLogin = false,
            loginServerUrl = "https://test.salesforce.com",
            pendingCredentialsId = null,
            resolvedConsumerKey = "key",
            appAttestationEnabled = true,
        )

        // buildBrowserOnCompleted is @VisibleForTesting internal per spec.
        val callback = activity.buildBrowserOnCompleted()
        callback.invoke("auth-code", null, null, attemptContext)

        // Verify: AppAttestationTransaction was constructed with enabled=true (from
        // attemptContext.appAttestationEnabled), not with enabled=false (inverted) or null.
        verify {
            mockViewModel.onWebServerFlowComplete(
                any(), any(), any(),
                loginServer = any(), codeVerifierOverride = any(),
                oAuthConfigOverride = any(), pendingCredentialsIdOverride = any(),
                pendingCredentialsIdOverrideSet = any(), consumerKeyOverride = any(),
                tokenMigration = any(),
                appAttestationTransactionOverride = match { it?.enabled == true },
                onAuthFlowFinished = any(),
            )
        }
    }

    // endregion
}
