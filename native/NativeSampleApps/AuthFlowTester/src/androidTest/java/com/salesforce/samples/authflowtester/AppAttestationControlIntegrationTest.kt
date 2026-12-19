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
package com.salesforce.samples.authflowtester

import android.Manifest.permission.POST_NOTIFICATIONS
import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION_CODES.TIRAMISU
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry.getInstrumentation
import androidx.test.rule.GrantPermissionRule
import androidx.test.rule.GrantPermissionRule.grant
import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.accounts.UserAccountManager
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.app.SalesforceSDKManager.Companion.getInstance
import com.salesforce.androidsdk.auth.HttpAccess
import com.salesforce.androidsdk.auth.OAuth2.OAuthFailedException
import com.salesforce.androidsdk.auth.OAuth2.refreshAuthToken
import com.salesforce.androidsdk.config.BootConfig.getBootConfig
import com.salesforce.androidsdk.ui.LoginActivity
import com.salesforce.androidsdk.ui.LoginViewModel
import com.salesforce.samples.authflowtester.AppAttestationControls.applyLaunch
import com.salesforce.samples.authflowtester.AppAttestationControls.install
import com.salesforce.samples.authflowtester.AppAttestationControls.installTestHttpAccess
import com.salesforce.samples.authflowtester.AppAttestationControls.report
import com.salesforce.samples.authflowtester.AppAttestationControls.reset
import com.salesforce.samples.authflowtester.BuildConfig.DEBUG
import com.salesforce.samples.authflowtester.pageObjects.AppAttestationControlsPageObject
import kotlinx.coroutines.Dispatchers.Unconfined
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol.HTTP_1_1
import okhttp3.Response.Builder
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import com.salesforce.androidsdk.accounts.UserAccountBuilder.Companion.getInstance as accountBuilder

/**
 * Controls UI integration with SDK browser capture and public token requests.
 * Lifecycle scheduling, selected accounts and HTTP responses are controlled;
 * no WebView, external browser, provider or real account is started.
 *
 * This is for test purposes only and not intended for production use.
 */
class AppAttestationControlIntegrationTest {

    /**
     * Notification permission grant before the controls activity starts.
     *
     * This is for test purposes only and not intended for production use.
     */
    @get:Rule(order = 0)
    val permission: GrantPermissionRule = if (SDK_INT >= TIRAMISU) {
        grant(POST_NOTIFICATIONS)
    } else grant()

    /**
     * The actual App Attestation controls UI.
     *
     * This is for test purposes only and not intended for production use.
     */
    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<AppAttestationControlsActivity>()

    /**
     * Verifies browser UI arming survives reload, SDK capture and code
     * exchange.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenBrowserFaultUi_whenLoginResumes_thenCapturedFaultReachesSdkExchange() {
        withControlledAccounts { manager, _ ->
            compose.activityRule.scenario.onActivity {
                it.intent.putExtra(AppAttestationControls.FROM_LOGIN, true)
            }
            lateinit var callbacks: Application.ActivityLifecycleCallbacks
            val application = object : Application() {

                /**
                 * Retains the production controls lifecycle callbacks.
                 *
                 * This is for test purposes only and not intended for
                 * production use.
                 */
                override fun registerActivityLifecycleCallbacks(value: ActivityLifecycleCallbacks) {
                    callbacks = value
                }
            }
            install(application)
            compose.onNodeWithContentDescription("aa_code_app_attest_failed")
                .performScrollTo().performClick()
            compose.onNodeWithContentDescription("aa_arm_code_exchange")
                .performScrollTo().performClick()
            assertEquals(1, JSONObject(report()).getJSONArray("armed").length())

            lateinit var model: LoginViewModel
            var host: LoginActivity? = null
            try {
                compose.runOnIdle {
                    model = object : LoginViewModel(getBootConfig(compose.activity), Unconfined) {

                        /**
                         * Generates the SDK URL without scheduling an external
                         * browser.
                         *
                         * This is for test purposes only and not intended for
                         * production use.
                         */
                        override fun reloadWebView() { generateBrowserUrl(this) }
                    }
                    manager.loginViewModelFactory = object : ViewModelProvider.Factory {

                        /**
                         * Returns the controlled [LoginViewModel].
                         *
                         * This is for test purposes only and not intended for
                         * production use.
                         */
                        override fun <T : ViewModel> create(modelClass: Class<T>) =
                            requireNotNull(modelClass.cast(model))
                    }
                    val attachedHost = createLoginHost()
                    host = attachedHost
                    callbacks.onActivityResumed(attachedHost)
                }
                val reservation = JSONObject(report()).getJSONObject("lastBrowserReservation")
                assertEquals("reserved", reservation.getString("state"))
                assertEquals("app_attest_failed", reservation.getString("choice"))
                assertFalse(reservation.getBoolean("enabled"))
                assertEquals(0, JSONObject(report()).getJSONArray("armed").length())

                val failure = AtomicReference<Throwable?>()
                val job = exchangeBrowserCode(model, failure)
                runBlocking { job.join() }
                val error = failure.get()
                assertTrue(error is OAuthFailedException)
                assertEquals("app_attest_failed", (error as OAuthFailedException).tokenErrorResponse.error)
                val result = latestOperation()
                assertEquals("code_exchange", result.getString("phase"))
                assertEquals("APP_ATTESTATION_FAILED", result.getString("tokenResult"))
                assertEquals("injected_oauth_response", result.getString("resultOrigin"))
                assertEquals(0, result.getInt("physicalTokenRequests"))
                assertEquals("consumed", JSONObject(report())
                    .getJSONObject("lastBrowserReservation").getString("state"))
            } finally {
                compose.runOnIdle { host?.viewModelStore?.clear() }
            }
        }
    }

    /**
     * Verifies UI-selected refresh faults stay bound across account switching
     * for both public SDK refresh grant modes.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenRefreshFaultUi_whenAccountsChange_thenBothRefreshModesKeepOwnership() {
        withControlledAccounts { manager, accounts ->
            for (hybrid in listOf(false, true)) {
                reset()
                manager.useHybridAuthentication = hybrid
                accounts.selected = accounts.users.first()
                compose.onNodeWithContentDescription("aa_phase_refresh")
                    .performScrollTo().performClick()
                compose.onNodeWithContentDescription("aa_refresh_app_attest_failed_retry")
                    .performScrollTo().performClick()
                compose.onNodeWithContentDescription("aa_arm_refresh")
                    .performScrollTo().performClick()
                val owner = JSONObject(report()).getJSONArray("armed").getJSONObject(0).getString("owner")
                accounts.selected = accounts.users.last()
                val selected = accounts.selected
                val other = requestRefresh(accounts.users.last())
                assertEquals("invalid_grant", other.tokenErrorResponse.error)
                assertEquals(if (hybrid) "hybrid_refresh" else "refresh_token",
                    other.tokenErrorResponse.errorDescription)
                assertEquals("refresh", latestOperation().getString("phase"))
                assertEquals("sdk_transport", latestOperation().getString("resultOrigin"))
                assertEquals(1, JSONObject(report()).getJSONArray("armed").length())

                val targeted = requestRefresh(accounts.users.first())
                assertEquals("app_attest_failed_retry", targeted.tokenErrorResponse.error)
                val result = latestOperation()
                assertEquals("refresh", result.getString("phase"))
                assertEquals(owner, result.getString("owner"))
                assertEquals("injected_oauth_response", result.getString("resultOrigin"))
                assertEquals(0, result.getInt("physicalTokenRequests"))
                assertEquals(0, JSONObject(report()).getJSONArray("armed").length())
                assertSame(selected, accounts.currentUser)
                assertEquals("invalid_grant", requestRefresh(accounts.users.first()).tokenErrorResponse.error)
                assertEquals("sdk_transport", latestOperation().getString("resultOrigin"))
            }
        }
    }

    /**
     * Verifies phase switches retain independent armed faults, reset
     * preserves the selected account, and refresh still requires an account.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenSharedList_whenBothPhasesAreArmed_thenResetPreservesAccountOwnership() {
        withControlledAccounts { _, accounts ->
            val selected = accounts.selected
            val credential = selected?.credentialsIdentifier
            val controls = AppAttestationControlsPageObject()
            controls.selectCodeExchange("omit_parameter")
            controls.armCodeExchange()
            controls.selectRefresh("skip_challenge_acquisition")
            controls.armRefresh()
            compose.waitForIdle()
            val armed = JSONObject(report()).getJSONArray("armed")
            assertEquals(setOf("code_exchange", "refresh"),
                (0 until armed.length()).map { armed.getJSONObject(it).getString("phase") }.toSet())
            assertEquals(JSONObject(report()).getString("selectedAccountAlias"),
                (0 until armed.length()).map(armed::getJSONObject)
                    .single { it.getString("phase") == "refresh" }.getString("owner"))
            compose.onNodeWithContentDescription("aa_phase_code_exchange")
                .performScrollTo().performClick()
            compose.onNodeWithContentDescription("aa_code_omit_parameter").assertIsSelected()
            assertEquals(2, JSONObject(report()).getJSONArray("armed").length())
            compose.onNodeWithContentDescription("aa_reset").performScrollTo().performClick()
            assertEquals(0, JSONObject(report()).getJSONArray("armed").length())
            assertSame(selected, accounts.currentUser)
            assertEquals(credential, accounts.currentUser?.credentialsIdentifier)
            compose.runOnIdle { accounts.selected = null }
            compose.onNodeWithContentDescription("aa_phase_refresh")
                .performScrollTo().performClick()
            compose.onNodeWithContentDescription("aa_refresh_normal").assertIsSelected()
            compose.onNodeWithContentDescription("aa_arm_refresh").performScrollTo().assertIsNotEnabled()
        }
    }

    /**
     * Verifies launch extras arm independent phases and reset disarms both
     * without replacing the selected account or its credentials.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenLaunchFaults_whenResetExtraApplied_thenBothPhasesAreDisarmed() {
        withControlledAccounts { _, accounts ->
            val selected = accounts.selected
            val credential = selected?.credentialsIdentifier
            applyLaunch(Intent().putExtra(AppAttestationControls.EXTRA_RESET, true)
                .putExtra(AppAttestationControls.EXTRA_CODE, "app_attest_failed")
                .putExtra(AppAttestationControls.EXTRA_REFRESH, "app_attest_failed_retry"))
            val armed = JSONObject(report()).getJSONArray("armed")
            if (DEBUG) assertEquals(2, armed.length())
            else assertEquals(0, armed.length())
            applyLaunch(Intent().putExtra(AppAttestationControls.EXTRA_RESET, true))
            val result = JSONObject(report())
            assertEquals(0, result.getJSONArray("armed").length())
            assertEquals(0, result.getJSONArray("operations").length())
            assertSame(selected, accounts.currentUser)
            assertEquals(credential, accounts.currentUser?.credentialsIdentifier)
        }
    }

    /**
     * Verifies unknown launch choices are ignored without arming a fault.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenUnknownLaunchChoice_whenApplied_thenNoFaultIsArmed() {
        withControlledAccounts { _, _ ->
            applyLaunch(Intent().putExtra(AppAttestationControls.EXTRA_CODE, "unknown-choice"))
            assertEquals(0, JSONObject(report()).getJSONArray("armed").length())
        }
    }

    /**
     * Verifies missing refresh accounts do not prevent a valid code-exchange
     * launch choice from being applied.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenLaunchRefreshWithoutAccount_whenApplied_thenOnlyCodeFaultIsArmed() {
        withControlledAccounts { _, accounts ->
            accounts.selected = null
            applyLaunch(Intent().putExtra(AppAttestationControls.EXTRA_CODE, "app_attest_failed")
                .putExtra(AppAttestationControls.EXTRA_REFRESH, "app_attest_failed_retry"))
            val armed = JSONObject(report()).getJSONArray("armed")
            if (DEBUG) {
                assertEquals(1, armed.length())
                assertEquals("code_exchange", armed.getJSONObject(0).getString("phase"))
            } else assertEquals(0, armed.length())
            assertEquals(null, accounts.currentUser)
        }
    }

    /**
     * Verifies ordinary launches do not apply App Attestation test extras.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenOrdinaryLaunch_whenFaultExtrasPresent_thenExtrasAreIgnored() {
        withControlledAccounts { manager, _ ->
            manager.isUiTesting = false
            assertFalse(manager.isUiTesting)
            applyLaunch(Intent().putExtra(AppAttestationControls.EXTRA_CODE, "app_attest_failed"))
            assertEquals(0, JSONObject(report()).getJSONArray("armed").length())
        }
    }

    /**
     * Runs controls with in-memory accounts and socket-free HTTP responses.
     * Restores SDK settings, singleton references and HTTP access on exit.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun withControlledAccounts(block: (SalesforceSDKManager, SelectedAccounts) -> Unit) {
        val manager = getInstance()
        val previousGate = manager.appAttestationEnabled
        val previousUiTesting = manager.isUiTesting
        val previousBrowser = manager.isBrowserLoginEnabled
        val previousDpop = manager.useDPoP
        val previousHybrid = manager.useHybridAuthentication
        val previousFactory = manager.loginViewModelFactory
        val previousHttp = HttpAccess.DEFAULT
        val field = UserAccountManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }
        val previousAccounts = field.get(null)
        val users = listOf("a", "b").map {
            accountBuilder().orgId("synthetic-org").userId("synthetic-user-$it")
                .credentialsIdentifier("synthetic-owner-$it").refreshToken("synthetic-refresh-$it").build()
        }
        val accounts = SelectedAccounts(users)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val form = chain.request().body as FormBody
            val grant = (0 until form.size).first { form.name(it) == "grant_type" }
                .let(form::value)
            Builder().request(chain.request()).protocol(HTTP_1_1).code(400)
                .message("Controlled OAuth response")
                .body("""{"error":"invalid_grant","error_description":"$grant"}""".toResponseBody())
                .build()
        }.build()
        try {
            reset()
            manager.appAttestationEnabled = false
            manager.isUiTesting = true
            assertEquals("Installed app debuggability must match its build",
                DEBUG, getInstrumentation().targetContext.applicationInfo.flags and FLAG_DEBUGGABLE != 0)
            assertEquals("UI-test mode must match the app's debug capability",
                DEBUG, manager.isUiTesting)
            manager.isBrowserLoginEnabled = false
            manager.useDPoP = false
            field.set(null, accounts)
            HttpAccess.DEFAULT = object : HttpAccess(null, null) {

                /**
                 * HTTP client that returns without opening a socket.
                 *
                 * This is for test purposes only and not intended for
                 * production use.
                 */
                override fun getOkHttpClient() = client
            }
            installTestHttpAccess()
            block(manager, accounts)
        } finally {
            reset()
            HttpAccess.DEFAULT = previousHttp
            field.set(null, previousAccounts)
            manager.loginViewModelFactory = previousFactory
            manager.useHybridAuthentication = previousHybrid
            manager.useDPoP = previousDpop
            manager.isBrowserLoginEnabled = previousBrowser
            manager.appAttestationEnabled = previousGate
            manager.isUiTesting = previousUiTesting
        }
    }

    /**
     * Executes the public refresh API with the supplied account identity.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun requestRefresh(user: UserAccount): OAuthFailedException =
        assertThrows(OAuthFailedException::class.java) {
            refreshAuthToken(HttpAccess.DEFAULT, URI("https://token.example"), "synthetic-client",
                user.refreshToken, null, user.credentialsIdentifier, "Bearer")
        }

    /**
     * Returns the latest actual SDK operation observation.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun latestOperation(): JSONObject {
        val operations = JSONObject(report()).getJSONArray("operations")
        return operations.getJSONObject(operations.length() - 1)
    }

    /**
     * Starts SDK browser code exchange across the Kotlin-internal boundary.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun exchangeBrowserCode(model: LoginViewModel, failure: AtomicReference<Throwable?>): Job {
        val onError: (String, String?, Throwable?) -> Unit = { _, _, error -> failure.set(error) }
        val onSuccess: (UserAccount) -> Unit = { error("Synthetic rejection must not create an account") }
        val onFinished: (() -> Unit) -> Unit = { it() }
        val method = LoginViewModel::class.java.methods.single {
            it.name.startsWith("onWebServerFlowComplete$") && it.parameterTypes.size == 6
        }
        return method.invoke(model, "synthetic-code", onError, onSuccess,
            "https://token.example", false, onFinished) as Job
    }

    /**
     * Invokes the SDK URL generator while preserving its suspend contract.
     * Reflection crosses the SDK's Kotlin-internal testing boundary.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun generateBrowserUrl(model: LoginViewModel) = runBlocking {
        val method = LoginViewModel::class.java.methods.single {
            it.name.startsWith("generateAuthorizationUrl$") && it.parameterTypes.size == 4
        }
        suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
            method.invoke(model, "https://token.example", getInstance(), Unconfined, continuation)
        }
    }

    /**
     * Creates an attached login host without calling onCreate or starting its
     * WebView. The host supplies a real ViewModelStore for lifecycle callbacks.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Suppress("DEPRECATION") // Framework attachment API used only by this fixture.
    private fun createLoginHost(): LoginActivity {
        val context = getInstrumentation().targetContext
        return getInstrumentation().newActivity(LoginActivity::class.java, context, null,
            context.applicationContext as Application, Intent(context, LoginActivity::class.java),
            ActivityInfo(), "Synthetic login", null, null, null) as LoginActivity
    }

    /**
     * In-memory selected-account boundary without persistent account writes.
     *
     * This is for test purposes only and not intended for production use.
     */
    private class SelectedAccounts(
        /**
         * Synthetic account fixtures.
         *
         * This is for test purposes only and not intended for production use.
         */
        val users: List<UserAccount>,
    ) : UserAccountManager() {

        /**
         * Selected synthetic account, or null.
         *
         * This is for test purposes only and not intended for production use.
         */
        var selected = users.firstOrNull()

        /**
         * Returns the selected account fixture.
         *
         * This is for test purposes only and not intended for production use.
         */
        override fun getCurrentUser(): UserAccount? = selected

        /**
         * Returns synthetic accounts without reading platform accounts.
         *
         * This is for test purposes only and not intended for production use.
         */
        override fun getAuthenticatedUsers() = users
    }
}
