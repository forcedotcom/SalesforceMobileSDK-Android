/*
 * Copyright (c) 2011-present, salesforce.com, inc.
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

import android.R.anim.slide_in_left
import android.R.anim.slide_out_right
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager.ERROR_CODE_CANCELED
import android.accounts.AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_ACTIVITY_FORWARD_RESULT
import android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
import android.app.AlertDialog
import android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
import android.content.pm.PackageManager.FEATURE_FACE
import android.content.pm.PackageManager.FEATURE_IRIS
import android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
import android.graphics.Bitmap
import android.graphics.BitmapFactory.decodeResource
import android.net.Uri
import android.net.http.SslError
import android.net.http.SslError.SSL_EXPIRED
import android.net.http.SslError.SSL_IDMISMATCH
import android.net.http.SslError.SSL_NOTYETVALID
import android.net.http.SslError.SSL_UNTRUSTED
import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION_CODES.TIRAMISU
import android.os.Bundle
import android.provider.Settings.ACTION_BIOMETRIC_ENROLL
import android.provider.Settings.EXTRA_BIOMETRIC_AUTHENTICATORS_ALLOWED
import android.security.KeyChain.choosePrivateKeyAlias
import android.security.KeyChain.getCertificateChain
import android.security.KeyChain.getPrivateKey
import android.view.KeyEvent
import android.view.KeyEvent.KEYCODE_BACK
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.webkit.ClientCertRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast.LENGTH_LONG
import android.widget.Toast.LENGTH_SHORT
import android.widget.Toast.makeText
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineStart
import com.salesforce.androidsdk.auth.NativeLoginManager
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.annotation.VisibleForTesting.Companion.PROTECTED
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_IDENTITY_CHECK_NOT_ACTIVE
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED
import androidx.biometric.BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED
import androidx.biometric.BiometricManager.BIOMETRIC_STATUS_UNKNOWN
import androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS
import androidx.biometric.BiometricPrompt
import androidx.biometric.BiometricPrompt.AuthenticationCallback
import androidx.biometric.BiometricPrompt.AuthenticationResult
import androidx.biometric.BiometricPrompt.PromptInfo
import androidx.browser.customtabs.CustomTabsClient
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.content.ContextCompat.getMainExecutor
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Observer
import com.salesforce.androidsdk.R.color.sf__background
import com.salesforce.androidsdk.R.color.sf__background_dark
import com.salesforce.androidsdk.R.string.cannot_use_another_apps_login_qr_code
import com.salesforce.androidsdk.auth.AppAttestationTransaction
import com.salesforce.androidsdk.auth.BrowserAttemptContext
import com.salesforce.androidsdk.auth.BrowserAuthenticationManager
import com.salesforce.androidsdk.R.string.sf__app_blocked_error
import com.salesforce.androidsdk.R.string.sf__biometric_opt_in_title
import com.salesforce.androidsdk.R.string.sf__lightning_url_code_exchange_error
import com.salesforce.androidsdk.R.string.sf__login_with_biometric
import com.salesforce.androidsdk.R.string.sf__screen_lock_error
import com.salesforce.androidsdk.R.string.sf__setup_biometric_unlock
import com.salesforce.androidsdk.R.string.sf__ssl_error
import com.salesforce.androidsdk.R.string.sf__ssl_expired
import com.salesforce.androidsdk.R.string.sf__ssl_id_mismatch
import com.salesforce.androidsdk.R.string.sf__ssl_not_yet_valid
import com.salesforce.androidsdk.R.string.sf__ssl_unknown_error
import com.salesforce.androidsdk.R.string.sf__ssl_untrusted
import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.app.Features.FEATURE_APP_ATTESTATION
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_NATIVE
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_USER_AGENT_HYBRID
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID
import com.salesforce.androidsdk.app.Features.FEATURE_BEACON
import com.salesforce.androidsdk.app.Features.FEATURE_BROWSER_LOGIN
import com.salesforce.androidsdk.app.Features.FEATURE_BROWSER_LOGIN_FORCE_FLAG
import com.salesforce.androidsdk.app.Features.FEATURE_BROWSER_LOGIN_FOR_ADMIN
import com.salesforce.androidsdk.app.Features.FEATURE_BROWSER_LOGIN_MDM
import com.salesforce.androidsdk.app.Features.FEATURE_BROWSER_LOGIN_SERVER_AUTH_CONFIG
import com.salesforce.androidsdk.app.Features.FEATURE_DPOP
import com.salesforce.androidsdk.app.Features.FEATURE_LOGIN_SERVER_MY_DOMAIN
import com.salesforce.androidsdk.app.Features.FEATURE_LOGIN_SERVER_OTHER
import com.salesforce.androidsdk.app.Features.FEATURE_LOGIN_SERVER_PRODUCTION
import com.salesforce.androidsdk.app.Features.FEATURE_LOGIN_SERVER_SANDBOX
import com.salesforce.androidsdk.app.Features.FEATURE_LOGIN_SERVER_WELCOME_DISCOVERY
import com.salesforce.androidsdk.app.Features.FEATURE_QR_CODE_LOGIN
import com.salesforce.androidsdk.app.Features.FEATURE_TOKEN_FORMAT_JWT
import com.salesforce.androidsdk.app.Features.FEATURE_TOKEN_FORMAT_OPAQUE
import com.salesforce.androidsdk.app.Features.FEATURE_TOKEN_MIGRATION
import com.salesforce.androidsdk.app.Features.FEATURE_WELCOME_DISCOVERY_LOGIN
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.app.SalesforceSDKManager.Theme.DARK
import com.salesforce.androidsdk.auth.OAuth2.OAuthFailedException
import com.salesforce.androidsdk.auth.OAuth2.TokenEndpointResponse
import com.salesforce.androidsdk.auth.OAuthErrorCode
import com.salesforce.androidsdk.config.LoginServerManager
import com.salesforce.androidsdk.config.RuntimeConfig.ConfigKey.ManagedAppCertAlias
import com.salesforce.androidsdk.config.RuntimeConfig.ConfigKey.RequireCertAuth
import com.salesforce.androidsdk.config.RuntimeConfig.getRuntimeConfig
import com.salesforce.androidsdk.security.BiometricAuthenticationManager
import com.salesforce.androidsdk.ui.LoginActivity.Companion.LOGIN_BACKGROUND_COLOR
import com.salesforce.androidsdk.ui.LoginActivity.Companion.selectBMarker
import com.salesforce.androidsdk.ui.components.LoginView
import com.salesforce.androidsdk.util.EventsObservable
import com.salesforce.androidsdk.util.EventsObservable.EventType.AuthWebViewPageFinished
import com.salesforce.androidsdk.util.EventsObservable.EventType.LoginActivityCreateComplete
import com.salesforce.androidsdk.util.SalesforceSDKLogger.d
import com.salesforce.androidsdk.util.SalesforceSDKLogger.e
import com.salesforce.androidsdk.util.SalesforceSDKLogger.w
import com.salesforce.androidsdk.util.UriFragmentParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers.Default
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.lang.String.format
import java.net.URLDecoder
import java.security.PrivateKey
import java.security.cert.X509Certificate

/**
 * Login activity authenticates a user. Authorization happens inside a web view.
 *
 * Support for Salesforce Welcome (WSC) Discovery is provided.  If the activity
 * is started with a valid WSC Discovery URL in the intent data, the web view
 * will display WSC Discovery.  The activity will return the user to default
 * log in with the selected login hint and My Domain login server after
 * completing the WSC Discovery flow.  In addition to WSC Discovery, the
 * activity may be started using intent extras for login hint and My Domain
 * login server.  See the extra key constants provided by the activity.
 *
 * Once an authorization code is obtained, it is exchanged for access and
 * refresh tokens to create an account via the account manager which stores
 * them.
 */
open class LoginActivity : FragmentActivity() {

    /**
     * The activity result launcher used when browser-based authentication loads
     * the OAuth authorization URL in the external browser custom tab activity
     * */
    @VisibleForTesting
    internal val customTabLauncher = registerForActivityResult(
        /* contract = */ StartActivityForResult(),
        /* callback = */ CustomTabActivityResult(),
    )

    /**
     * The activity result launcher used by the "Login for Admin" flow.
     *
     * Unlike [customTabLauncher], cancelling here leaves the existing WebView
     * login page intact and does not reveal the server picker.
     */
    @VisibleForTesting
    internal val adminLoginCustomTabLauncher = registerForActivityResult(
        /* contract = */ StartActivityForResult(),
        /* callback = */ AdminCustomTabActivityResult(),
    )

    // View Model
    @VisibleForTesting(otherwise = PROTECTED)
    open val viewModel: LoginViewModel
            by viewModels { SalesforceSDKManager.getInstance().loginViewModelFactory }

    // Webview and Clients
    @VisibleForTesting(otherwise = PROTECTED)
    open val webViewClient = AuthWebViewClient()

    @VisibleForTesting(otherwise = PROTECTED)
    open val webChromeClient = WebChromeClient()
    open val webView: WebView by lazy {
        WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            webViewClient = this@LoginActivity.webViewClient
            webChromeClient = this@LoginActivity.webChromeClient
            setBackgroundColor(Color.Transparent.toArgb())
            this@LoginActivity.baseUserAgentString = settings.userAgentString ?: ""
            settings.apply {
                domStorageEnabled = true /* Salesforce Welcome Discovery requires this */
                @SuppressLint("SetJavaScriptEnabled")
                javaScriptEnabled = true
                userAgentString = format(
                    "%s %s",
                    SalesforceSDKManager.getInstance().userAgent,
                    this@LoginActivity.baseUserAgentString
                )
            }
        }
    }

    /**
     * Manages the Custom Tab (Advanced Authentication / browser login) lifecycle.
     * Callbacks are armed eagerly so the manager works even when [onCreate] is
     * never called (e.g. direct instantiation in tests).
     * [VisibleForTesting] is intentionally omitted: this field is accessed from production
     * code throughout the class; `internal` provides test accessibility.
     */
    internal var browserAuthManager = BrowserAuthenticationManager(this).also {
        it.onCompleted = buildBrowserOnCompleted()
        it.onCancelled = buildBrowserOnCancelled()
    }

    // Private variables
    private var baseUserAgentString = ""
    private var wasBackgrounded = false
    private var accountAuthenticatorResponse: AccountAuthenticatorResponse? = null
    private var accountAuthenticatorResult: Bundle? = null
    private var newUserIntent = false

    /**
     * True only for the very first Custom Tab launch attempt when biometrically locked (see
     * [shouldAutoPresentBiometricOnCreate]).  Being locked must never block a server selection
     * from launching Advanced Auth (see [LoginViewModel.generateAuthorizationUrl]), so rather than
     * gating that call, this flag defers it until bio auth is canceled.  Consumed the first time
     * [handleBrowserCustomTabReady] fires; any later firing (e.g. a server picked from the picker)
     * always launches normally.
     */
    @VisibleForTesting
    internal var suppressInitialCustomTabLaunch = false

    /**
     * The Custom Tab URL deferred by [suppressInitialCustomTabLaunch], if any, so that cancelling
     * or otherwise failing the lock-time biometric prompt can launch it immediately instead of
     * leaving the user stranded.
     */
    @VisibleForTesting
    internal var suppressedCustomTabUrl: String? = null

    /**
     * Attempt context captured at the moment [handleBrowserCustomTabReady] defers the launch.
     * Always set/cleared in lockstep with [suppressedCustomTabUrl].
     * Stored separately from the manager's attempt context because the manager isn't armed until
     * [launchBrowserCustomTab] is called, which may happen later (after biometric dismissal) by
     * which time the ViewModel may have advanced to a different server or verifier.
     */
    @VisibleForTesting
    internal var suppressedAttemptContext: LoginViewModel.LaunchAttemptSnapshot? = null



    @VisibleForTesting
    internal val sharedBrowserSession: Boolean
        get() = SalesforceSDKManager.getInstance().isShareBrowserSessionEnabled && !newUserIntent

    // KeychainAliasCallback variables
    private var key: PrivateKey? = null
    private var certChain: Array<X509Certificate>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initializeLogin(savedInstanceState)
    }

    private fun initializeLogin(savedInstanceState: Bundle?) {
        // Restore browser-auth state; re-arm callbacks so an in-flight attempt can complete.
        browserAuthManager.restoreState(savedInstanceState)
        browserAuthManager.onCompleted = buildBrowserOnCompleted()
        browserAuthManager.onCancelled = buildBrowserOnCancelled()
        enableEdgeToEdge()
        if (viewModel.dynamicBackgroundTheme.value == DARK) {
            SalesforceSDKManager.getInstance().setViewNavigationVisibility(this)
        }

        // Don't let sharedBrowserSession org setting stop a new user from logging in.
        if (intent.extras?.getBoolean(NEW_USER) == true) {
            newUserIntent = true
        }

        // TODO: Move to non-deprecated getParcelableExtra when min API >= 33
        accountAuthenticatorResponse = intent.getParcelableExtra<AccountAuthenticatorResponse?>(
            KEY_ACCOUNT_AUTHENTICATOR_RESPONSE
        )?.apply {
            onRequestContinued()
        }

        // Protect against screenshots
        if (!SalesforceSDKManager.getInstance().isDebugBuild) {
            window.setFlags(FLAG_SECURE, FLAG_SECURE)
        }

        // Set content
        setContent {
            MaterialTheme(colorScheme = SalesforceSDKManager.getInstance().colorScheme()) {
                LoginView()
            }
        }

        // Observe front door bridge URL to load in the WebView when present.
        viewModel.frontDoorBridgeUrl.observe(this) { url ->
            if (url != null) {
                viewModel.loading.value = true
            }
        }

        // On API 33+ the predictive back gesture (enableOnBackInvokedCallback) bypasses
        // onKeyDown, so route Back through the dispatcher. handleBackBehavior() no-ops while locked.
        // TODO:  Remove SDK_INT check when min API > 33
        if (SDK_INT >= TIRAMISU) {
            onBackPressedDispatcher.addCallback(this) { handleBackBehavior() }
        }

        // Refresh authentication telemetry before a WebView URL is observed.
        viewModel.onWebViewUrlReady = ::registerAuthTypeFeatureGlobal

        // Set callback for when browser custom tab URL is ready to launch.
        viewModel.onBrowserCustomTabReady = ::handleBrowserCustomTabReady

        // Only authentication startup waits for native publication. Content, state,
        // callbacks and back handling are ready before onCreate returns, even if
        // native account persistence currently holds the completion mutex.
        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            NativeLoginManager.onFallbackActivityStarted(intent)
            if (!isFinishing) startLoginAuthentication()
        }

        // Preserve notification ordering when authentication can start immediately.
        EventsObservable.get().notifyEvent(LoginActivityCreateComplete, this)
    }

    private fun startLoginAuthentication() {
        applyIntent()

        // Present Biometric Prompt if necessary.
        val biometricAuthenticationManager =
            SalesforceSDKManager.getInstance().biometricAuthenticationManager as? BiometricAuthenticationManager
        if (shouldAutoPresentBiometricOnCreate(biometricAuthenticationManager)) {
            // Defer this activity's first Custom Tab launch by one attempt so it doesn't race the
            // biometric prompt shown below. See suppressInitialCustomTabLaunch.
            suppressInitialCustomTabLaunch = true
            presentBiometric()
        }

        // Prompt user with the default login page when not using a Salesforce Identity API UI Bridge front door URL.
        if (!viewModel.isUsingFrontDoorBridge) {
            certAuthOrLogin()
        }

        viewModel.pendingServer.observe(this, PendingServerObserver())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        browserAuthManager.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        wasBackgrounded = false
        browserAuthManager.resolvePendingCancellation(isFinishing, isDestroyed)
        if (isFinishing) return

        // If debug LoginOptions were changed reload the webview.
        //
        // Note:  The dev menu cannot be access when a Custom Tab is displayed so
        // we can safely ignore that scenario.
        with(SalesforceSDKManager.getInstance()) {
            if (isDebugBuild && loginDevMenuReload) {
                // Login Options selected Native Login: hand this login attempt to the debug form,
                // unless this activity is that form's browser fallback.
                if (isDebugNativeLoginActive && !intent.getBooleanExtra(DebugNativeLoginActivity.EXTRA_BROWSER_FALLBACK, false)) {
                    loginDevMenuReload = false
                    startActivity(
                        Intent(intent)
                            .setClass(this@LoginActivity, DebugNativeLoginActivity::class.java)
                            .addFlags(FLAG_ACTIVITY_FORWARD_RESULT)
                    )
                    finish()
                    return
                }
                // Login Options may have changed the auth surface (e.g. disabled Web Server Flow).
                // Reset completion flags so a subsequent in-app WebView login does not inherit the
                // browser-tab path.  If reloadWebView() re-launches a Custom Tab, manager.launch()
                // will set them back to true before login completes.
                browserAuthManager.resetCompletionFlags()
                // Re-register the A-marker global so it reflects the updated flow type (e.g.
                // user agent vs web server) chosen in Login Options. loadLoginPageInCustomTab()
                // will call this again if a Custom Tab is ultimately launched.
                registerAuthTypeFeatureGlobal()
                viewModel.reloadWebView()
                loginDevMenuReload = false
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent) =
        // This allows sub classes to override the behavior by returning false
        when {
            fixBackButtonBehavior(keyCode) -> true
            else -> super.onKeyDown(keyCode, event)
        }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        // If the intent is a callback from Chrome and not another recognized intent URL, process it and do nothing else.
        if (isCustomTabAuthFinishedCallback(intent) && intent.data?.let { (isQrCodeLoginUrlIntent(intent) || isSalesforceWelcomeDiscoveryMobileUrl(it)) } != true) {
            // Prefer the manager's redirect handler (uses snapshotted attempt context including
            // codeVerifier). Fall back to completeAdvAuthFlow ONLY when there is no active attempt
            // context (pendingAttemptContext == null), e.g. Activity recreated without a new browser
            // launch, or test-driven delivery. When the manager rejects due to URI mismatch
            // (attempt is active but URI doesn't match), do NOT fall back — the redirect is not
            // for this attempt and must be ignored.
            if (!browserAuthManager.handleRedirectIntent(intent) && browserAuthManager.pendingAttemptContext == null) {
                completeAdvAuthFlow(intent)
            }
            return
        }

        // Store the new intent and apply it to the activity.
        setIntent(intent)
        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            NativeLoginManager.onFallbackActivityStarted(intent)
            applyIntent()
            viewModel.applyPendingServer(pendingLoginServer = viewModel.pendingServer.value)
        }
    }

    @VisibleForTesting
    internal fun clearWebView(showServerPicker: Boolean = true) {
        runOnUiThread {
            viewModel.loginUrl.value = ABOUT_BLANK
            if (showServerPicker) {
                viewModel.showServerPicker.value = true
            }
        }
    }

    // The code in this block was taken from the deprecated
    // AccountAuthenticatorActivity class to replicate its functionality per the
    // deprecation message
    override fun finish() {
        accountAuthenticatorResponse?.let { accountAuthenticatorResponse ->
            // Send the result bundle back if set, otherwise send an error
            accountAuthenticatorResult?.let { accountAuthenticatorResult ->
                accountAuthenticatorResponse.onResult(accountAuthenticatorResult)
            } ?: accountAuthenticatorResponse.onError(
                ERROR_CODE_CANCELED,
                "canceled"
            )
            this.accountAuthenticatorResponse = null
        }

        viewModel.authFinished.value = false
        super.finish()
    }


    @Deprecated("Deprecated in Java")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        /*
         * Present authentication again after the user has come back from
         * security settings to ensure they actually set up a secure lock screen
         * (pin/pattern/password/etc) instead of swipe or none.
         */
        if (requestCode == SETUP_REQUEST_CODE) {
            viewModel.biometricAuthenticationButtonText.intValue = sf__login_with_biometric
            presentBiometric()
        }
    }

    // region Log In Via Salesforce Identity API UI Bridge Front Door URL Public Implementation

    /**
     * Automatically log in with a UI Bridge API front door bridge URL and PKCE
     * code verifier.
     *
     * This method is the intended entry point to Salesforce Mobile SDK when
     * using the Salesforce Identity API UI Bridge front door URL.  Usable,
     * default implementations of methods are provided for parsing the UI Bridge
     * parameters from the reference JSON and log in URLs used by the reference
     * QR Code Log In implementation.  However, the URL and JSON structure in
     * the reference implementation is not required.  An app may use a custom
     * structure so long as this entry point is used to log in with the front
     * door URL and optional PKCE code verifier.
     *
     * @param frontdoorBridgeUrl The UI Bridge API front door bridge URL
     * @param pkceCodeVerifier The optional PKCE code verifier, which is not
     * required for User Agent
     * Authorization Flow but is required for Web Server Authorization Flow
     */
    @Suppress("MemberVisibilityCanBePrivate")
    fun loginWithFrontdoorBridgeUrl(
        frontdoorBridgeUrl: String,
        pkceCodeVerifier: String?,
    ) = viewModel.loginWithFrontDoorBridgeUrl(frontdoorBridgeUrl, pkceCodeVerifier)

    /**
     * Automatically log in using a QR code login URL and Salesforce Identity
     * API UI Bridge.
     *
     * This method is the intended entry point for login using the reference
     * QR Code Login URL and JSON format.  It will parse the UI Bridge
     * parameters from the login QR code URL and call
     * [LoginActivity.loginWithFrontdoorBridgeUrl].  However, the URL and JSON
     * structure in the reference implementation is not required.  An app may
     * use a custom structure so long as UI Bridge front door URL and optional
     * PKCE code verifier are provided to
     * [LoginActivity.loginWithFrontdoorBridgeUrl].
     *
     * @param qrCodeLoginUrl The QR code login URL
     * @return Boolean true if a log in attempt is possible using the provided
     * QR code login URL, false otherwise
     */
    @Suppress("unused")
    fun loginWithFrontdoorBridgeUrlFromQrCode(qrCodeLoginUrl: String?): Boolean {
        SalesforceSDKManager.getInstance().registerUsedAppFeature(FEATURE_QR_CODE_LOGIN)
        return uiBridgeApiParametersFromQrCodeLoginUrl(
            qrCodeLoginUrl
        )?.let { uiBridgeApiParameters ->
            loginWithFrontdoorBridgeUrl(
                uiBridgeApiParameters.frontdoorBridgeUrl,
                uiBridgeApiParameters.pkceCodeVerifier
            )
            true
        } ?: false
    }

    // endregion
    // region End Of Public Methods

    protected open fun certAuthOrLogin() {
        when {
            shouldUseCertBasedAuth() -> {
                val managedAppAlias = getRuntimeConfig(this).getString(ManagedAppCertAlias)
                d(TAG, "Cert based login flow being triggered with alias: $managedAppAlias")
                choosePrivateKeyAlias(
                    this,
                    { alias ->
                        runCatching {
                            d(TAG, "Keychain alias callback received")
                            alias?.let { alias ->
                                certChain = getCertificateChain(this, alias)
                                key = getPrivateKey(this, alias)
                            }

                            viewModel.reloadWebView()
                        }.onFailure { throwable ->
                            e(TAG, "Exception thrown while retrieving X.509 certificate", throwable)
                        }
                    },
                    null,
                    null,
                    null,
                    -1,
                    managedAppAlias,
                )
            }

            else -> {
                d(TAG, "Web server or user agent login flow triggered")
                registerAuthTypeFeatureGlobal()
            }
        }
    }

    /**
     * Indicates if the certificate based authentication flow should be used.
     *
     * @return True if certificate based authentication flow should be used and
     * false otherwise
     */
    protected open fun shouldUseCertBasedAuth(): Boolean =
        getRuntimeConfig(this).getBoolean(RequireCertAuth)

    /**
     * A fix for the back button's behavior.
     *
     * @return true if the fix was applied and false if the key code was not
     * handled
     */
    protected open fun fixBackButtonBehavior(keyCode: Int) =
        when (keyCode) {
            KEYCODE_BACK -> {
                handleBackBehavior()

                //  Do not execute back button behavior
                true
            }

            else -> false
        }

    /**
     * A callback when the user facing part of the authentication flow completed successfully.
     *
     * @param userAccount The newly created user account.
     */
    protected open fun onAuthFlowSuccess(userAccount: UserAccount) {
        val sdkManager = SalesforceSDKManager.getInstance()

        // WD: write per-user and clear transient global
        val usedWelcomeDiscovery = sdkManager.isGlobalFeatureRegistered(FEATURE_WELCOME_DISCOVERY_LOGIN)

        // L-markers: register exactly one "which login server" marker per-user.
        // Must be computed before WD global is cleared below.
        val allLMarkers = listOf(
            FEATURE_LOGIN_SERVER_PRODUCTION,
            FEATURE_LOGIN_SERVER_SANDBOX,
            FEATURE_LOGIN_SERVER_MY_DOMAIN,
            FEATURE_LOGIN_SERVER_WELCOME_DISCOVERY,
            FEATURE_LOGIN_SERVER_OTHER,
        )
        val loginServerUrl = sdkManager.loginServerManager.selectedLoginServer.url.trim()
        val lMarker = selectLMarker(usedWelcomeDiscovery, loginServerUrl)
        for (marker in allLMarkers) {
            if (marker == lMarker) {
                sdkManager.registerUsedAppFeature(marker, userAccount)
            } else {
                sdkManager.unregisterUsedAppFeature(marker, userAccount)
            }
        }

        sdkManager.unregisterUsedAppFeature(FEATURE_WELCOME_DISCOVERY_LOGIN)
        if (usedWelcomeDiscovery) {
            sdkManager.registerUsedAppFeature(FEATURE_WELCOME_DISCOVERY_LOGIN, userAccount)
        }

        // BW: promote transient global to per-user, then clear global.
        // isCompletedViaBrowserTab is true for both regular and Login for Admin Custom Tab paths.
        // The global was set in launchBrowserCustomTab() so it appears in UA during login.
        sdkManager.unregisterUsedAppFeature(FEATURE_BROWSER_LOGIN)
        if (browserAuthManager.isCompletedViaBrowserTab) {
            sdkManager.registerUsedAppFeature(FEATURE_BROWSER_LOGIN, userAccount)
        } else {
            sdkManager.unregisterUsedAppFeature(FEATURE_BROWSER_LOGIN, userAccount)
        }

        // B-markers: register exactly one "why browser was used" marker per-user alongside BW.
        val allBMarkers = listOf(
            FEATURE_BROWSER_LOGIN_SERVER_AUTH_CONFIG,
            FEATURE_BROWSER_LOGIN_MDM,
            FEATURE_BROWSER_LOGIN_FOR_ADMIN,
            FEATURE_BROWSER_LOGIN_FORCE_FLAG,
        )
        @Suppress("DEPRECATION")
        val bMarker = selectBMarker(
            browserAuthManager.isCompletedViaBrowserTab,
            browserAuthManager.isCompletedViaAdminTab,
            isMdmForcedBrowserLogin(),
            sdkManager.forceAdvancedAuthentication,
        )
        for (marker in allBMarkers) {
            if (marker == bMarker) {
                sdkManager.registerUsedAppFeature(marker, userAccount)
            } else {
                sdkManager.unregisterUsedAppFeature(marker, userAccount)
            }
        }
        // Reset browser completion flags after telemetry is recorded.
        browserAuthManager.resetCompletionFlags()

        // QR: write per-user and clear transient global
        val usedQrLogin = sdkManager.isGlobalFeatureRegistered(FEATURE_QR_CODE_LOGIN)
        sdkManager.unregisterUsedAppFeature(FEATURE_QR_CODE_LOGIN)
        if (usedQrLogin) {
            sdkManager.registerUsedAppFeature(FEATURE_QR_CODE_LOGIN, userAccount)
        }

        // AA: promote transient global to per-user, then clear global
        val usedAppAttestation = sdkManager.isGlobalFeatureRegistered(FEATURE_APP_ATTESTATION)
        sdkManager.unregisterUsedAppFeature(FEATURE_APP_ATTESTATION)
        if (usedAppAttestation) {
            sdkManager.registerUsedAppFeature(FEATURE_APP_ATTESTATION, userAccount)
        } else {
            sdkManager.unregisterUsedAppFeature(FEATURE_APP_ATTESTATION, userAccount)
        }

        if ("DPoP" == userAccount.tokenType) {
            sdkManager.registerUsedAppFeature(FEATURE_DPOP, userAccount)
        } else {
            sdkManager.unregisterUsedAppFeature(FEATURE_DPOP, userAccount)
        }

        // A-markers: promote per-user and clear globals
        val allAMarkers = listOf(
            FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID,
            FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID,
            FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID,
            FEATURE_AUTH_TYPE_USER_AGENT_HYBRID,
            FEATURE_AUTH_TYPE_NATIVE,
        )
        val activeAMarker = allAMarkers.firstOrNull { sdkManager.isGlobalFeatureRegistered(it) }
        for (marker in allAMarkers) {
            sdkManager.unregisterUsedAppFeature(marker)
            if (marker == activeAMarker) {
                sdkManager.registerUsedAppFeature(marker, userAccount)
            } else {
                sdkManager.unregisterUsedAppFeature(marker, userAccount)
            }
        }

        // TM: clear on full login (migration path sets it via AuthenticationUtilities).
        // Also clear global residue — TM is per-user only and must never bleed into other users.
        sdkManager.unregisterUsedAppFeature(FEATURE_TOKEN_MIGRATION, userAccount)
        sdkManager.unregisterUsedAppFeature(FEATURE_TOKEN_MIGRATION)

        // JT/OT: token format
        if (userAccount.tokenFormat == "jwt") {
            sdkManager.registerUsedAppFeature(FEATURE_TOKEN_FORMAT_JWT, userAccount)
            sdkManager.unregisterUsedAppFeature(FEATURE_TOKEN_FORMAT_OPAQUE, userAccount)
        } else {
            sdkManager.registerUsedAppFeature(FEATURE_TOKEN_FORMAT_OPAQUE, userAccount)
            sdkManager.unregisterUsedAppFeature(FEATURE_TOKEN_FORMAT_JWT, userAccount)
        }

        // BN: beacon child app
        if (userAccount.beaconChildConsumerKey != null) {
            sdkManager.registerUsedAppFeature(FEATURE_BEACON, userAccount)
        } else {
            sdkManager.unregisterUsedAppFeature(FEATURE_BEACON, userAccount)
        }

        // Create account and save result before switching to new user
        accountAuthenticatorResult = SalesforceSDKManager.getInstance().userAccountManager.createAccount(userAccount)
    }

    /**
     * Called once mobile policy has been stored for a fresh login, whether completed via the
     * in-app WebView or an Advanced Authentication browser Custom Tab, but before [proceed]
     * starts the main activity and applies screen lock policy.  If biometric
     * authentication is enabled for the user, the user hasn't yet responded to the opt-in
     * dialog (by either enabling or declining it), and
     * [BiometricAuthenticationManager.automaticPresentation] is true, presents the opt-in
     * dialog here (while this activity is still in front) and defers [proceed] until it is
     * dismissed.  Otherwise calls [proceed] immediately.
     */
    @VisibleForTesting
    internal fun onAuthFlowFinished(proceed: () -> Unit) {
        val biometricAuthenticationManager =
            SalesforceSDKManager.getInstance().biometricAuthenticationManager as? BiometricAuthenticationManager
        val proceedAndFinish = { proceed(); finishLoginFlow() }
        if (biometricAuthenticationManager?.enabled == true
            && biometricAuthenticationManager.automaticPresentation
            && !biometricAuthenticationManager.hasBiometricOptInDecision()
        ) {
            viewModel.onBiometricOptInResultAction = { optedIn ->
                biometricAuthenticationManager.biometricOptIn(optedIn)
                proceedAndFinish()
            }
            viewModel.showBiometricOptInDialog.value = true
        } else {
            proceedAndFinish()
        }
    }

    private fun finishLoginFlow() {
        setResult(RESULT_OK)
        finish()
    }

    /**
     * Whether [presentBiometric] should be automatically triggered from [onCreate] because the
     * app is locked and the user has previously opted into biometric authentication.  Gated on
     * [BiometricAuthenticationManager.automaticPresentation] and the [BiometricAuthenticationManager.SHOW_BIOMETRIC]
     * intent extra (set to false by callers, e.g. [doTokenRefresh]'s failure path, that
     * explicitly don't want the prompt re-shown).
     */
    @VisibleForTesting
    internal fun shouldAutoPresentBiometricOnCreate(
        biometricAuthenticationManager: BiometricAuthenticationManager?,
    ) = biometricAuthenticationManager?.locked == true
            && biometricAuthenticationManager.hasBiometricOptedIn()
            && biometricAuthenticationManager.automaticPresentation
            && intent.extras?.getBoolean(BiometricAuthenticationManager.SHOW_BIOMETRIC) != false

    /**
     * Reserved for future use — currently unused on Android.
     *
     * On Android, MDM forces cert-auth (a different code path that never sets
     * [completedViaBrowserTab]), so [Features.FEATURE_BROWSER_LOGIN_MDM] (B2) is never
     * selected. This helper is retained so the call site in [onAuthFlowSuccess] remains
     * forward-compatible once a real Android MDM-browser-login signal is identified.
     */
    private fun isMdmForcedBrowserLogin(): Boolean =
        SalesforceSDKManager.getInstance().isGlobalFeatureRegistered(
            com.salesforce.androidsdk.app.Features.FEATURE_MDM
        )

    /**
     * Called when the user dismisses login or its browser Custom Tab. Returning
     * to the server picker cancels the browser attempt. Lifecycle teardown and
     * Login for Admin dismissal do not notify.
     *
     * Runs on the UI thread before dismissal handling. Overrides should return
     * quickly and dispatch expensive work to a background thread or coroutine.
     */
    protected open fun onAuthFlowCancelled() = Unit

    /**
     * A callback when the user facing part of the authentication flow completed
     * with an error.
     *
     * Show the user an error and end the activity.
     *
     * @param error The error
     * @param errorDesc The error description
     * @param e The exception
     */
    protected open fun onAuthFlowError(
        error: String,
        errorDesc: String?,
        e: Throwable? = null,
    ) {
        // Reset state from previous log in attempt.
        // - Reset the auth-finished property which keeps the progress spinner displayed even when the web view finishing would normally hide it.
        viewModel.authFinished.value = false
        // - Salesforce Identity UI Bridge API log in, such as QR code login.
        viewModel.resetFrontDoorBridgeUrl()
        e(TAG, "$error: $errorDesc", e)

        // Broadcast a notification that the authentication flow failed
        SalesforceSDKManager.getInstance().appContext.sendBroadcast(
            Intent(AUTHENTICATION_FAILED_INTENT).apply {
                if (e is OAuthFailedException) {
                    putExtra(
                        HTTP_ERROR_RESPONSE_CODE_INTENT,
                        e.httpStatusCode
                    )
                    putExtra(
                        RESPONSE_ERROR_INTENT,
                        e.tokenErrorResponse.error
                    )
                    putExtra(
                        RESPONSE_ERROR_DESCRIPTION_INTENT,
                        e.tokenErrorResponse.errorDescription
                    )
                }
            }
        )

        viewModel.clearCookies()
        val isClientBlocked = e is OAuthFailedException
            && (e.tokenErrorResponse.errorCode == OAuthErrorCode.APP_ATTESTATION_FAILED
                || e.tokenErrorResponse.errorCode == OAuthErrorCode.APP_ATTESTATION_FAILED_RETRY)
        val isLightningTokenEndpointFailure = e is OAuthFailedException
            && e.tokenErrorResponse.errorCode == OAuthErrorCode.UNSUPPORTED_GRANT_TYPE
            && viewModel.selectedServer.value?.contains(".lightning.") == true
        if (isLightningTokenEndpointFailure) {
            w(TAG, "Code exchange failed with unsupported_grant_type against Lightning URL: ${viewModel.selectedServer.value}. Lightning URLs do not support authorization_code grant type. Use a My Domain login server URL instead.")
        }
        // Displays the error in a toast, clears cookies and reloads the login page
        runOnUiThread {
            val message = when {
                isClientBlocked -> getString(sf__app_blocked_error)
                isLightningTokenEndpointFailure -> getString(sf__lightning_url_code_exchange_error)
                else -> "$error : $errorDesc"
            }
            makeText(this, message, LENGTH_LONG).show()
            viewModel.reloadWebView()
        }
    }

    // endregion
    // region End Of Public API (protected)

    private fun isCustomTabAuthFinishedCallback(intent: Intent): Boolean {
        return intent.data != null
    }

    /**
     * Backward-compatibility wrapper retained for tests in [LoginActivityCancellationTest] and
     * [LoginActivityScenarioTest] that drive the redirect/cancel race directly.
     * Equivalent to [BrowserAuthenticationManager.handleRedirectIntent] but bypasses the URI
     * match check so test intents with synthetic schemes always fire the state machine.
     * Private (not internal) to avoid Kotlin internal-name mangling, since tests access this
     * via reflection by the unmangled name.
     */
    @VisibleForTesting
    private fun completeAdvAuthFlow(intent: Intent) {
        browserAuthManager.resultHandled = true
        browserAuthManager.pendingCancellation = false
        val params = UriFragmentParser.parse(intent.data)
        val error = params["error"]
        when {
            error != null -> onAuthFlowError(error, params["error_description"])
            else -> {
                viewModel.showServerPicker.value = false
                viewModel.loading.value = true
                viewModel.onWebServerFlowComplete(
                    params["code"],
                    ::onAuthFlowError,
                    ::onAuthFlowSuccess,
                    onAuthFlowFinished = ::onAuthFlowFinished,
                )
            }
        }
    }

    /**
     * Backward-compatibility wrapper retained for [LoginActivityCancellationTest] and
     * [LoginActivityScenarioTest] that call this method directly (not via the Activity lifecycle).
     *
     * Replicates the original state machine logic directly on [this] (not through the manager's
     * [onCancelled] callback, which captures [this] from construction time and therefore does NOT
     * dispatch through a mockk spy). The real [onResume] path uses
     * [BrowserAuthenticationManager.resolvePendingCancellation] which fires the callback correctly
     * for production code.
     */
    @VisibleForTesting
    internal fun resolvePendingCustomTabCancellation() {
        if (!browserAuthManager.pendingCancellation) return
        browserAuthManager.pendingCancellation = false
        if (browserAuthManager.resultHandled || isFinishing || isDestroyed) return
        browserAuthManager.resultHandled = true
        notifyAuthFlowCancelled()
        if (viewModel.singleServerCustomTabActivity) {
            viewModel.loginUrl.value = ABOUT_BLANK
            finish()
        } else {
            clearWebView(showServerPicker = !sharedBrowserSession)
        }
    }

    /**
     * Backward-compatibility wrapper retained for [LoginActivityScenarioTest].
     * Delegates to [BrowserAuthenticationManager.launch] with the caller-supplied
     * [callbackSchemeRegistered] override (used in tests to bypass manifest checks).
     */
    @VisibleForTesting
    internal fun loadLoginPageInCustomTab(
        loginUrl: String,
        launcher: androidx.activity.result.ActivityResultLauncher<Intent>,
        callbackSchemeRegistered: (String) -> Boolean = browserAuthManager::isCallbackSchemeRegistered,
    ) {
        @Suppress("DEPRECATION") val snapConsumerKey = viewModel.consumerKey
        browserAuthManager.launch(
            url = loginUrl,
            launcher = launcher,
            oAuthConfig = viewModel.oAuthConfig,
            codeVerifier = viewModel.codeVerifier ?: "",
            isAdminLogin = false,
            sharedBrowserSession = sharedBrowserSession,
            onCompleted = buildBrowserOnCompleted(),
            onCancelled = buildBrowserOnCancelled(),
            pendingCredentialsId = viewModel.pendingCredentialsIdentifier,
            loginServerUrl = viewModel.selectedServer.value ?: "",
            resolvedConsumerKey = snapConsumerKey,
            topBarColor = viewModel.topBarColor,
            callbackSchemeRegistered = callbackSchemeRegistered,
        )
        registerAuthTypeFeatureGlobal()
        SalesforceSDKManager.getInstance().registerUsedAppFeature(FEATURE_BROWSER_LOGIN)
    }

    private fun notifyAuthFlowCancelled() {
        if (!isFinishing && !isDestroyed && !viewModel.authFinished.value) {
            onAuthFlowCancelled()
        }
    }

    internal fun handleBackBehavior() {
        with(SalesforceSDKManager.getInstance()) {
            // If app is using Native Login this activity is a fallback and can be dismissed.
            if (nativeLoginActivity != null || isDebugNativeLoginActive) {
                setResult(RESULT_CANCELED)
                notifyAuthFlowCancelled()
                finish()
                return // If we don't call return here moveTaskToBack can also be called below.
            }

            // Do nothing if locked
            if (biometricAuthenticationManager?.locked == false) {
                /*
                 * If there are no accounts signed in, the login screen needs to go
                 * away and go back to the home screen. However, if the login screen
                 * has been brought up from the switcher screen, the back button
                 * should take the user back to the previous screen.
                 *
                 * shouldShowBackButton normally checks for authenticated users,
                 * but trust the app if it has been overridden.
                 */
                wasBackgrounded = true
                if (userAccountManager.authenticatedUsers != null || viewModel.shouldShowBackButton) {
                    setResult(RESULT_CANCELED)
                    notifyAuthFlowCancelled()
                    finish()
                } else {
                    moveTaskToBack(true)
                }
            }
        }
    }

    @Suppress("DEPRECATION") // Implements the deprecated StatusUpdateCallback/Status types until they are removed in 15.0.
    internal inner class SPStatusCallback : com.salesforce.androidsdk.auth.idp.interfaces.SPManager.StatusUpdateCallback {
        override fun onStatusUpdate(status: com.salesforce.androidsdk.auth.idp.interfaces.SPManager.Status) {
            runOnUiThread {
                makeText(
                    applicationContext,
                    getString(status.resIdForDescription),
                    LENGTH_SHORT
                ).show()
            }
        }
    }

    /**
     * Launches the Custom Tab for [url] -- unless this is the very first attempt made by this
     * [LoginActivity] instance since it auto-presented the lock-time biometric prompt (see
     * [suppressInitialCustomTabLaunch]), in which case the launch is deferred until the prompt is
     * dismissed (see [onBiometricPromptDismissedWithoutSuccess]) so the two don't race each other.
     */
    /**
     * @param consumerKey The consumer key used to build the authorization URL, passed from
     *   [LoginViewModel.generateAuthorizationUrl] so this method does not re-read the mutable
     *   `clientId` override and risk using a different value from what was in the URL.
     */
    @VisibleForTesting
    /**
     * @param snapshot The full attempt snapshot built by [LoginViewModel.generateAuthorizationUrl]
     *   alongside the URL. Contains every input that was used to build the authorization URL;
     *   the Activity passes it directly to the launch path so no live ViewModel field is re-read.
     */
    internal fun handleBrowserCustomTabReady(url: String, snapshot: LoginViewModel.LaunchAttemptSnapshot) {
        if (suppressInitialCustomTabLaunch) {
            suppressInitialCustomTabLaunch = false
            suppressedCustomTabUrl = url
            suppressedAttemptContext = snapshot  // store the URL-generation snapshot for deferred launch
        } else {
            launchBrowserCustomTab(url, customTabLauncher, isAdminLogin = false,
                deferredContext = snapshot)
        }
    }

    /**
     * Launches a browser Custom Tab by delegating to [browserAuthManager], then
     * registers the auth-type and browser-login feature markers.
     * Not annotated @VisibleForTesting: called from production code and also verifiable from tests.
     */
    internal fun launchBrowserCustomTab(
        url: String,
        launcher: androidx.activity.result.ActivityResultLauncher<Intent>,
        isAdminLogin: Boolean,
        /**
         * When non-null, all four attempt-context values come from this snapshot.
         * null = normal path: each value is read from the ViewModel at call time.
         *
         * Using a single nullable struct (rather than four separate nullable overrides)
         * keeps `deferredContext == null` distinct from `deferredContext.pendingCredentialsId
         * == null` — the latter means the deferred launch was for a non-DPoP login and
         * must NOT fall back to the ViewModel's current pendingCredentialsIdentifier, which
         * could belong to a concurrent DPoP attempt.
         */
        deferredContext: LoginViewModel.LaunchAttemptSnapshot? = null,
    ) {
        val oAuthConfig = deferredContext?.oAuthConfig ?: viewModel.oAuthConfig
        val codeVerifier = deferredContext?.codeVerifier ?: viewModel.codeVerifier ?: ""
        val loginServerUrl = deferredContext?.loginServerUrl ?: viewModel.selectedServer.value ?: ""
        // Intentionally NOT using `?: viewModel.pendingCredentialsIdentifier` when deferredContext
        // is non-null: a non-DPoP deferred launch has credentialsId == null and must stay null.
        val pendingCredentialsId: String? =
            if (deferredContext != null) deferredContext.pendingCredentialsId
            else viewModel.pendingCredentialsIdentifier
        @Suppress("DEPRECATION")
        val resolvedConsumerKey: String =
            deferredContext?.resolvedConsumerKey ?: viewModel.consumerKey
        // A-marker and BW global must be registered BEFORE manager.launch() builds the
        // authorization URL, because getUserAgent() (called inside buildAuthorizeUrl) reads
        // registered features into the sdkInfo URL parameter.  Pass isAdminLogin directly
        // rather than pre-setting the manager flags: a failed scheme validation inside
        // manager.launch() must not leave the manager's completion flags contaminated with
        // this attempt's admin/non-admin classification.
        registerAuthTypeFeatureGlobal(isAdminLaunch = isAdminLogin)
        SalesforceSDKManager.getInstance().registerUsedAppFeature(FEATURE_BROWSER_LOGIN)

        browserAuthManager.launch(
            url = url,
            launcher = launcher,
            oAuthConfig = oAuthConfig,
            codeVerifier = codeVerifier,
            isAdminLogin = isAdminLogin,
            sharedBrowserSession = sharedBrowserSession,
            onCompleted = buildBrowserOnCompleted(),
            onCancelled = buildBrowserOnCancelled(),
            // Distinct from onCancelled: a failed launch restores the picker without
            // calling onAuthFlowCancelled, matching the original loadLoginPageInCustomTab behavior.
            onLaunchFailed = { clearWebView() },
            loginServerUrl = loginServerUrl,
            pendingCredentialsId = pendingCredentialsId,
            resolvedConsumerKey = resolvedConsumerKey,
            appAttestationEnabled = appAttestationEnabledFromContext(deferredContext),
            topBarColor = viewModel.topBarColor,
        )
    }

    /**
     * Extracts whether App Attestation was enabled from a [LoginViewModel.LaunchAttemptSnapshot].
     * Returns [LoginViewModel.LaunchAttemptSnapshot.appAttestationTransaction.enabled] when
     * [context] is non-null, or `false` for the backward-compat path where no snapshot exists.
     * Extracted into a named method so the extraction logic is directly unit-testable.
     */
    @VisibleForTesting
    internal fun appAttestationEnabledFromContext(
        context: LoginViewModel.LaunchAttemptSnapshot?,
    ) = context?.appAttestationTransaction?.enabled ?: false

    /**
     * Builds the onCompleted callback for [browserAuthManager]. Also used to re-arm the
     * callback after Activity recreation ([initializeLogin]).
     */
    @VisibleForTesting
    internal fun buildBrowserOnCompleted(): (String?, String?, String?, BrowserAttemptContext) -> Unit =
        { code, error, errorDesc, attempt ->
            when {
                error != null ->
                    // Do NOT overwrite viewModel context on error — a stale tab returning an
                    // OAuth error must not replace the verifier/config for the current login.
                    onAuthFlowError(error, errorDesc)
                else -> {
                    viewModel.showServerPicker.value = false
                    viewModel.loading.value = true
                    // Pass all attempt-context values directly through the exchange chain so
                    // a concurrent generateAuthorizationUrl cannot overwrite ViewModel fields
                    // between this callback and when the IO coroutine reads them.
                    viewModel.onWebServerFlowComplete(
                        code,
                        ::onAuthFlowError,
                        ::onAuthFlowSuccess,
                        loginServer = attempt.loginServerUrl.ifEmpty { null },
                        codeVerifierOverride = attempt.codeVerifier,
                        oAuthConfigOverride = attempt.oAuthConfig,
                        pendingCredentialsIdOverride = attempt.pendingCredentialsId,
                        pendingCredentialsIdOverrideSet = true, // browser attempt: even null means non-DPoP, don't steal a live ID
                        consumerKeyOverride = attempt.resolvedConsumerKey.ifEmpty { null },
                        appAttestationTransactionOverride = AppAttestationTransaction(attempt.appAttestationEnabled),
                        onAuthFlowFinished = ::onAuthFlowFinished,
                    )
                }
            }
        }

    /**
     * Builds the onCancelled callback for [browserAuthManager]. Also used to re-arm the
     * callback after Activity recreation ([initializeLogin]).
     */
    private fun buildBrowserOnCancelled(): () -> Unit = {
        notifyAuthFlowCancelled()
        if (viewModel.singleServerCustomTabActivity) {
            viewModel.loginUrl.value = ABOUT_BLANK
            finish()
        } else {
            clearWebView(showServerPicker = !sharedBrowserSession)
        }
    }

    // endregion
    // region Biometric Authentication Code

    private fun presentBiometric() =
        handleBiometricCanAuthenticateResult(BiometricManager.from(this).canAuthenticate(authenticators))

    /**
     * Acts on a [BiometricManager.canAuthenticate] result.  On [BIOMETRIC_SUCCESS] the biometric
     * prompt is shown; on the error/setup branches the user-facing button is configured as before.
     *
     * Every non-success branch also falls back to Advanced Authentication via
     * [onBiometricPromptDismissedWithoutSuccess].  When this activity is biometrically locked it
     * suppresses its first Custom Tab launch (see [suppressInitialCustomTabLaunch]) expecting a
     * biometric prompt to appear; if the prompt can't be shown, that fallback is what launches the
     * deferred browser login so the user isn't stranded with no way to authenticate.
     *
     * Split out from [presentBiometric] so the branch behavior can be exercised without a real
     * [BiometricManager].
     *
     * @param canAuthenticate A [BiometricManager.canAuthenticate] result code
     */
    @VisibleForTesting
    internal fun handleBiometricCanAuthenticateResult(canAuthenticate: Int) {
        when (canAuthenticate) {
            BIOMETRIC_ERROR_NO_HARDWARE, BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED,
            BIOMETRIC_ERROR_UNSUPPORTED, BIOMETRIC_STATUS_UNKNOWN,
            BIOMETRIC_ERROR_IDENTITY_CHECK_NOT_ACTIVE -> {
                // This should never happen
                val error = getString(sf__screen_lock_error)
                e(TAG, "Biometric manager cannot authenticate. $error")
                // No prompt will be shown, so fall back to Advanced Authentication immediately.
                onBiometricPromptDismissedWithoutSuccess()
            }

            BIOMETRIC_ERROR_HW_UNAVAILABLE, BIOMETRIC_ERROR_NONE_ENROLLED -> {
                // Prompts the user to setup OS screen lock and biometric
                viewModel.biometricAuthenticationButtonAction.value = {
                    startActivityForResult(
                        Intent(ACTION_BIOMETRIC_ENROLL).apply {
                            putExtra(
                                EXTRA_BIOMETRIC_AUTHENTICATORS_ALLOWED,
                                authenticators
                            )
                        },
                        SETUP_REQUEST_CODE
                    )
                }
                viewModel.biometricAuthenticationButtonText.intValue = sf__setup_biometric_unlock
                // No prompt will be shown, so fall back to Advanced Authentication immediately. The
                // setup button remains available for the user to enroll and return via
                // onActivityResult.
                onBiometricPromptDismissedWithoutSuccess()
            }

            BIOMETRIC_SUCCESS -> {
                // Suppress the login loading indicator while the prompt is on screen. Cleared in the
                // prompt callbacks below (success and dismissal).
                viewModel.biometricPromptShowing.value = true
                biometricPrompt.authenticate(promptInfo)
            }
        }
    }

    private val biometricPrompt: BiometricPrompt
        get() = BiometricPrompt(
            this,
            getMainExecutor(this),
            object : AuthenticationCallback() {

                override fun onAuthenticationSucceeded(result: AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    (SalesforceSDKManager.getInstance().biometricAuthenticationManager
                            as? BiometricAuthenticationManager?)?.run {
                        onUnlock()
                    }

                    // Prompt is gone; allow the loading indicator to show again for the token refresh.
                    viewModel.biometricPromptShowing.value = false
                    viewModel.showServerPicker.value = false
                    viewModel.loading.value = true
                    CoroutineScope(IO).launch {
                        doTokenRefresh(this@LoginActivity)
                    }
                }

                // User cancellation.
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    onBiometricPromptDismissedWithoutSuccess()
                }
            }
        )

    /**
     * Falls back to Advanced Auth when the biometric prompt is dismissed without the user
     * successfully unlocking. If this was the very first, lock-triggered prompt (see
     * [suppressInitialCustomTabLaunch]), launches the Custom Tab URL that was deferred for it, if
     * one is already available; otherwise clears the one-shot suppression so the still in-flight
     * authorization URL request launches the Custom Tab as soon as it completes.
     */
    @VisibleForTesting
    internal fun onBiometricPromptDismissedWithoutSuccess() {
        viewModel.biometricPromptShowing.value = false
        suppressInitialCustomTabLaunch = false
        suppressedCustomTabUrl?.let { url ->
            val ctx = suppressedAttemptContext
            suppressedCustomTabUrl = null
            suppressedAttemptContext = null
            launchBrowserCustomTab(
                url = url,
                launcher = customTabLauncher,
                isAdminLogin = false,
                deferredContext = ctx,
            )
        }
    }

    private fun doTokenRefresh(activity: LoginActivity) {
        val client = SalesforceSDKManager.getInstance().clientManager?.peekRestClient()
        if (client == null) {
            e(TAG, "Unable to obtain the authenticated client while unlocking.")
            activity.finish()
            return
        }
        runCatching {
            client.oAuthRefreshInterceptor.refreshAccessToken()
        }.onFailure { e ->
            e(TAG, "Error encountered while unlocking.", e)
        }
        activity.finish()
    }

    private val authenticators
        get() = BIOMETRIC_STRONG or DEVICE_CREDENTIAL

    private val promptInfo: PromptInfo
        get() {
            val hasFaceUnlock = packageManager.hasSystemFeature(
                FEATURE_FACE
            ) || packageManager.hasSystemFeature(
                FEATURE_IRIS
            )
            val subtitle = SalesforceSDKManager.getInstance().userAccountManager.currentUser?.username ?: ""

            return PromptInfo.Builder()
                .setTitle(resources.getString(sf__biometric_opt_in_title))
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(authenticators)
                .setConfirmationRequired(hasFaceUnlock)
                .build()
        }

    open fun onBioAuthClick() = presentBiometric()

    /**
     * Called when the IDP login button is clicked.
     */
    @Deprecated("The IDP (Identity Provider) login flow is deprecated and will be removed in " +
            "Salesforce Mobile SDK 15.0. Apps should use advanced (browser-based) authentication.")
    @Suppress("DEPRECATION") // Reads the deprecated spManager flag until it is removed in 15.0.
    open fun onIDPLoginClick() {
        SalesforceSDKManager.getInstance().spManager?.kickOffSPInitiatedLoginFlow(
            this,
            SPStatusCallback()
        )
    }

    /**
     *  Launches the current login server in a Custom Tab. This allows Admins
     *  to authenticate with a Passkey or by other methods that require
     *  Advanced/Browser Authentication.
     *
     *  This function is a no-op for Welcome Discovery.
     */
    @Deprecated(message = "This function will be replaced by a permanent solution in 14.0.")
    fun launchLoginForAdminsAction() {
        // Guard against launching a Custom Tab on the Welcome Discovery Phase 1 page, whose
        // callback (sfdc://discocallback) is not app-unique.  This MUST use the same signal as the
        // menu-item visibility gating in LoginView (viewModel.selectedServer), NOT
        // LoginServerManager.selectedLoginServer: the latter stays welcome.salesforce.com through
        // BOTH phases, while selectedServer is the discovered My Domain in Phase 2 — where LFA is
        // valid and the menu item is shown.  Keying off LoginServerManager here would no-op the
        // action in Phase 2 even though the menu offers it.
        val selectedServer = viewModel.selectedServer.value?.toUri()
        if (selectedServer?.let { isSalesforceWelcomeDiscoveryUrlPath(it) } == true) {
            w(TAG, "launchLoginForAdminsAction is a no-op for Welcome Discovery; " +
                    "LFA requires an app-unique OAuth callback")
            return
        }
        val loginUrl = viewModel.browserCustomTabUrl.value ?: return
        // Use the snapshot stored at URL-generation time so the admin tab uses the same
        // server, config, verifier, and client ID as the already-built authorization URL.
        val snapshot = viewModel.pendingLaunchAttemptSnapshot
        launchBrowserCustomTab(loginUrl, adminLoginCustomTabLauncher, isAdminLogin = true,
            deferredContext = snapshot)
    }

    /**
     * @param isAdminLaunch When supplied by the caller (e.g. [launchBrowserCustomTab]) the value
     *   comes directly from the new launch parameters rather than from the manager's stored flags,
     *   so a failed scheme validation cannot contaminate the flags of a live in-flight attempt.
     *   Callers that do not supply this (e.g. from the debug-reload path) continue to read the
     *   manager's current state.
     */
    internal fun registerAuthTypeFeatureGlobal(
        isAdminLaunch: Boolean = browserAuthManager.isCompletedViaAdminTab,
    ) {
        val sdkManager = SalesforceSDKManager.getInstance()
        val allAMarkers = listOf(
            FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID,
            FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID,
            FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID,
            FEATURE_AUTH_TYPE_USER_AGENT_HYBRID,
            FEATURE_AUTH_TYPE_NATIVE,
        )
        allAMarkers.forEach { sdkManager.unregisterUsedAppFeature(it) }

        val hybrid = sdkManager.useHybridAuthentication
        val webServer = viewModel.useWebServerFlow() || isAdminLaunch
        when {
            webServer && !hybrid -> sdkManager.registerUsedAppFeature(FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID)
            webServer && hybrid  -> sdkManager.registerUsedAppFeature(FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID)
            !webServer && !hybrid -> sdkManager.registerUsedAppFeature(FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID)
            else                  -> sdkManager.registerUsedAppFeature(FEATURE_AUTH_TYPE_USER_AGENT_HYBRID)
        }
    }

    // endregion
    // region Log In Via Salesforce Identity API UI Bridge Front Door URL Private Implementation


    /**
     * If the intent is for log in via Salesforce Identity API UI Bridge API
     * front door URL, apply it to the activity.
     * @param intent The intent
     */
    private fun applyUiBridgeApiFrontDoorUrl(intent: Intent) {

        /*
         * For Salesforce Identity API UI Bridge support, the overriding
         * frontdoor bridge URL to use in place of the default initial login URL
         * plus the optional web server flow code verifier accompanying the
         * frontdoor bridge URL.
         */
        val uiBridgeApiParameters = if (isQrCodeLoginUrlIntent(intent)) {
            uiBridgeApiParametersFromQrCodeLoginUrl(intent.data?.toString())
        } else intent.getStringExtra(EXTRA_KEY_FRONTDOOR_BRIDGE_URL)?.let { frontdoorBridgeUrl ->
            UiBridgeApiParameters(
                frontdoorBridgeUrl,
                intent.getStringExtra(EXTRA_KEY_PKCE_CODE_VERIFIER)
            )
        }

        /*
         *  The Salesforce Connected App or External Client App consumer key
         *  from the Salesforce Identity API UI Bridge front door URL.  This
         *  is sometimes known as "client id" or "remote access consumer
         *  key".
         */
        val uiBridgeApiParametersConsumerKey = uiBridgeApiParameters?.frontdoorBridgeUrl?.toUri()?.getQueryParameter("startURL")?.toUri()?.getQueryParameter("client_id")

        // Choose front door bridge use by verifying intent data and such that only front door bridge URLs with matching consumer keys are used.
        val uiBridgeApiParametersFrontDoorBridgeUrlMismatchedConsumerKey = uiBridgeApiParametersConsumerKey != null && uiBridgeApiParametersConsumerKey != viewModel.bootConfig.remoteAccessConsumerKey
        val shouldUseFrontDoorBridge = (isFrontdoorBridgeUrlIntent(intent) || isQrCodeLoginUrlIntent(intent)) && !uiBridgeApiParametersFrontDoorBridgeUrlMismatchedConsumerKey

        // Alert the user if the front door bridge URL is not for this app and was discarded.
        if (uiBridgeApiParametersFrontDoorBridgeUrlMismatchedConsumerKey) {
            runOnUiThread {
                makeText(
                    this,
                    getString(cannot_use_another_apps_login_qr_code),
                    LENGTH_LONG
                ).show()
            }
        }

        // Use the front door URL as the login page if applicable.
        if (shouldUseFrontDoorBridge && uiBridgeApiParameters?.frontdoorBridgeUrl != null) {
            loginWithFrontdoorBridgeUrl(
                uiBridgeApiParameters.frontdoorBridgeUrl,
                uiBridgeApiParameters.pkceCodeVerifier
            )
        }
    }

    // endregion
    // region Salesforce Welcome Login Private Implementation

    /**
     * If the intent is for Salesforce Welcome Discovery, apply it to the activity.
     * @param intent The intent
     */
    private fun applySalesforceWelcomeDiscoveryIntent(intent: Intent) {

        // Set welcome discovery feature flag if applicable
        if (isLoginWithWelcomeDiscovery(intent)) {
            SalesforceSDKManager.getInstance()
                .registerUsedAppFeature(FEATURE_WELCOME_DISCOVERY_LOGIN)
        }
        else {
            SalesforceSDKManager.getInstance().unregisterUsedAppFeature(
                FEATURE_WELCOME_DISCOVERY_LOGIN
            )
        }

        // Re-apply user agent to WebView
        webView.settings.userAgentString = format(
            "%s %s",
            SalesforceSDKManager.getInstance().userAgent,
            baseUserAgentString
        )

        // Apply the intent extras' Salesforce Welcome Login hint and host for use in the OAuth authorize URL, if applicable.
        applySalesforceWelcomeLoginHintAndHost(intent)

        // Apply the URL as the initial login URL if it's a valid Salesforce Welcome Discovery URL.
        intent.data?.let { uri ->
            useSalesforceWelcomeDiscoveryMobileUrl(uri)
        }
    }

    /**
     * If [SalesforceSDKManager.simulatedDiscoveryResult] has been armed by the Login Options
     * Discovery Result Editor, consume it and dispatch the same hint+host intent the real
     * `sfdc://discocallback` callback URL handler would dispatch.  This is the test seam
     * mirroring iOS' `simulatedDomainDiscoveryResult` hook.
     *
     * The WebView's current URL is set to ABOUT_BLANK before dispatching so that the
     * subsequent OAuth-URL reload triggered by [applySalesforceWelcomeLoginHintAndHost]
     * setting [LoginViewModel.pendingServer] is not suppressed by
     * [LoginViewModel.LoginUrlSource]'s same-host short-circuit when the simulated host
     * happens to equal the previously selected server.
     *
     * @return Boolean true when the simulated result was applied and the welcome.salesforce.com
     * discovery WebView load should be skipped, false otherwise.
     */
    @VisibleForTesting
    internal fun applySimulatedDiscoveryResultIfApplicable(): Boolean {
        val sdkManager = SalesforceSDKManager.getInstance()
        // Defense-in-depth: refuse to consume a simulated result outside debug builds, mirroring
        // iOS' `#if DEBUG` wrap on the same hook.
        if (!sdkManager.isDebugBuild) return false
        val simulated = sdkManager.simulatedDiscoveryResult ?: return false

        // Consume the simulated result so subsequent welcome-discovery selections run the real flow
        // unless re-armed via Login Options.
        sdkManager.simulatedDiscoveryResult = null

        // Reset the WebView so the post-intent reload isn't dropped by the same-host short-circuit.
        viewModel.loginUrl.value = ABOUT_BLANK

        startDefaultLoginWithHintAndHost(
            context = this,
            loginHint = simulated.loginHint,
            loginHost = simulated.loginHost,
        )
        return true
    }

    /**
     * If the intent has the Salesforce Welcome login hint and host, applies
     * those for use in the generation of the OAuth URL.  This is used by
     * Salesforce Welcome for external linking to default login with a specific
     * login username hint and My Domain log in server.  It is also used in the
     * Salesforce Welcome Discovery flow.
     *
     * The My Domain drives [LoginViewModel.pendingServer] for this login
     * attempt only and is intentionally not persisted to
     * [com.salesforce.androidsdk.config.LoginServerManager].
     *
     * @param intent The activity's intent
     */
    @VisibleForTesting
    internal fun applySalesforceWelcomeLoginHintAndHost(intent: Intent) {
        viewModel.loginHint = intent.getStringExtra(EXTRA_KEY_LOGIN_HINT)

        intent.getStringExtra(EXTRA_KEY_LOGIN_HOST)?.let { loginHost ->
            val loginUrl = "https://$loginHost"
            viewModel.pendingServer.value = loginUrl
        }
    }

    /**
     * Returns true if intent is for a login with Welcome discovery
     * - either because the the login url is Welcome discovery (part 1 of the flow)
     * - there is a login hint (part 2 of the flow)
     *
     * @return true when the intent is for a login with Welcome discovery
     */
    private fun isLoginWithWelcomeDiscovery(intent: Intent): Boolean {
        val isWelcomeDiscoveryUrl = intent.data?.let { isSalesforceWelcomeDiscoveryMobileUrl(it) } == true
        val hasLoginHint = intent.getStringExtra(EXTRA_KEY_LOGIN_HOST) != null
        return isWelcomeDiscoveryUrl || hasLoginHint
    }

    /**
     * Switches between default or Salesforce Welcome Discovery log in as needed
     * using the provided pending login server URL.
     * @param pendingLoginServerUri The pending login server URL
     * @return Boolean true if a switch between default or Salesforce Welcome
     * Discovery log is made, false otherwise.
     */
    @VisibleForTesting
    internal fun switchDefaultOrSalesforceWelcomeDiscoveryLogin(pendingLoginServerUri: Uri) =

        // If the pending login server is a change to a new Salesforce Welcome Discovery URL and host.
        if (isSalesforceWelcomeDiscoveryUrlPath(pendingLoginServerUri)) {

            // If a simulated discovery result has been armed via Login Options, bypass the real
            // welcome.salesforce.com discovery WebView and route directly to default login with
            // the injected hint and host.  Mirrors iOS' simulatedDomainDiscoveryResult hook.
            if (applySimulatedDiscoveryResultIfApplicable()) {
                true
            } else {
                // Navigate to Salesforce Welcome Discovery.
                startActivity(
                    Intent(
                        this,
                        SalesforceSDKManager.getInstance().webViewLoginActivityClass
                    ).apply {
                        data = viewModel.generateSalesforceWelcomeDiscoveryMobileUrl(pendingLoginServerUri)
                        flags = FLAG_ACTIVITY_SINGLE_TOP
                    })
                true
            }
        }

        // If the pending login server isn't a Salesforce Welcome Discovery URL but the previous was...
        else if (viewModel.isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin(pendingLoginServerUri)) {

            // Navigate to default login.
            startActivity(
                Intent(
                    this,
                    SalesforceSDKManager.getInstance().webViewLoginActivityClass
                ).apply {
                    flags = FLAG_ACTIVITY_SINGLE_TOP
                })
            true
        } else {

            false
        }

    /**
     * Uses the provided Salesforce Welcome Discovery mobile callback URL to
     * start default login, if the URL is applicable. This URL is loaded by the
     * web view at the conclusion of the discovery flow.
     * @param uri The Salesforce Welcome Discovery mobile callback URL
     * @return Boolean true if default login was started with the provided
     * Salesforce Welcome Discovery URL, otherwise false.
     */
    private fun useSalesforceWelcomeDiscoveryMobileCallbackUrlForDefaultLogin(uri: Uri): Boolean {
        return if (isSalesforceWelcomeDiscoveryMobileCallbackUrl(uri)) {
            startDefaultLoginWithHintAndHost(
                context = this,
                loginHint = uri.getQueryParameter(SALESFORCE_WELCOME_DISCOVERY_MOBILE_CALLBACK_URL_QUERY_PARAMETER_KEY_LOGIN_HINT) ?: return false,
                loginHost = uri.getQueryParameter(SALESFORCE_WELCOME_DISCOVERY_MOBILE_CALLBACK_URL_QUERY_PARAMETER_KEY_MY_DOMAIN)?.toUri()?.host ?: return false
            )
            true
        } else false
    }

    /**
     * If the provided URL is a Salesforce Welcome Discovery mobile URL, applies
     * that as the initial URL.
     * @param uri The URL to apply as the initial URL if it is a valid
     * Salesforce Welcome Discovery mobile URL
     */
    private fun useSalesforceWelcomeDiscoveryMobileUrl(uri: Uri) {
        if (isSalesforceWelcomeDiscoveryMobileUrl(uri)) {
            viewModel.loginUrl.postValue(uri.toString())
        }
    }

    // endregion

    /**
     * (Re-)applies the intent to the activity, for instance when the activity
     * is created or receives a new intent.
     */
    private fun applyIntent() {

        // If the intent is for Salesforce Welcome Discovery, apply it to the activity.
        applySalesforceWelcomeDiscoveryIntent(intent)

        // If the intent is for log in using a UI Bridge API front door URL, apply it to the activity.
        applyUiBridgeApiFrontDoorUrl(intent)
    }

    /**
     * A web view client which intercepts the redirect to the OAuth callback URL.  That redirect marks the end of
     * the user facing portion of the authentication flow.
     *
     * AuthWebViewClient is an inner class of LoginActivity because it makes extensive use of the LoginViewModel,
     * which is only available to Activity classes (and composable functions).
     */
    open inner class AuthWebViewClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {

            // Use the request's Salesforce Welcome Discovery mobile callback URL, if applicable.
            if (useSalesforceWelcomeDiscoveryMobileCallbackUrlForDefaultLogin(request.url)) {
                return true
            }

            // Check if user entered a custom domain
            val customDomainPatternMatch = SalesforceSDKManager.getInstance()
                .customDomainInferencePattern?.matcher(request.url.toString())?.find() ?: false
            val loginContainsHost = request.url.host?.let { viewModel.selectedServer.value?.contains(it) } ?: false
            if (customDomainPatternMatch && !loginContainsHost) {
                runCatching {
                    val baseUrl = "https://${request.url.host}"
                    val serverManager = SalesforceSDKManager.getInstance().loginServerManager

                    // Check if the URL is already in the server list
                    when (val loginServer = serverManager.getLoginServerFromURL(baseUrl)) {
                        null ->
                            // Add also sets as selected
                            serverManager.addCustomLoginServer("Custom Domain", baseUrl)

                        else ->
                            serverManager.selectedLoginServer = loginServer
                    }
                }.onFailure { throwable ->
                    e(TAG, "Unable to retrieve auth config.", throwable)
                }
            }

            val formattedUrl = request.url.toString().replace("///", "/").lowercase()
            val callbackUrl = viewModel.oAuthConfig.redirectUri.replace("///", "/").lowercase()
            val authFlowFinished = formattedUrl.startsWith(callbackUrl)

            if (authFlowFinished) {
                browserAuthManager.resetCompletionFlags()
                SalesforceSDKManager.getInstance()
                    .unregisterUsedAppFeature(FEATURE_BROWSER_LOGIN)
                val params = UriFragmentParser.parse(request.url)
                val error = params["error"]
                // Did we fail?
                when {
                    error != null -> onAuthFlowError(
                        error,
                        params["error_description"],
                        null
                    )

                    else -> {
                        // Show loading while we PKCE and/or create user account.
                        viewModel.authFinished.value = true

                        when {
                            viewModel.useWebServerFlow() ->
                                viewModel.onWebServerFlowComplete(
                                    params["code"],
                                    ::onAuthFlowError,
                                    ::onAuthFlowSuccess,
                                    onAuthFlowFinished = ::onAuthFlowFinished,
                                )

                            else ->
                                CoroutineScope(Default).launch {
                                    viewModel.onAuthFlowComplete(
                                        TokenEndpointResponse(params),
                                        ::onAuthFlowError,
                                        ::onAuthFlowSuccess,
                                        onAuthFlowFinished = ::onAuthFlowFinished,
                                    )
                                }
                        }
                    }
                }
            }

            return authFlowFinished
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            viewModel.loading.value = true
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            view?.evaluateJavascript(BACKGROUND_COLOR_JAVASCRIPT) { result ->
                if (url == ABOUT_BLANK) {
                    val isDark = SalesforceSDKManager.getInstance().isDarkTheme
                    viewModel.dynamicBackgroundColor.value = Color(ContextCompat.getColor(baseContext,
                        if (isDark) sf__background_dark else sf__background))

                    return@evaluateJavascript
                }

                viewModel.dynamicBackgroundColor.value =
                    if (url?.toUri()?.let { isSalesforceWelcomeDiscoveryUrlPath(it) } == true) {
                        // The Welcome Discovery Phase 1 page (welcome.salesforce.com/discovery)
                        // reports a dark computed background in some states (e.g. after logout),
                        // which would tint the top and bottom app bars black.
                        Color.White
                    } else {
                        validateAndExtractBackgroundColor(result) ?: return@evaluateJavascript
                    }

                // Ensure Status Bar Icons are readable no matter which OS theme is used.
                val titleTextColorLight = viewModel.titleTextColor?.luminance()?.let { it < 0.5 }
                val topAppBarDark = viewModel.topBarColor?.luminance()?.let { it < 0.5 }
                val dynamicThemeIsDark = viewModel.dynamicBackgroundTheme.value == DARK
                val useLightIcons = titleTextColorLight ?: topAppBarDark ?: dynamicThemeIsDark
                WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = useLightIcons
            }.also {
                if (!viewModel.authFinished.value && url != ABOUT_BLANK) {
                    viewModel.loading.value = false
                }
            }

            EventsObservable.get().notifyEvent(AuthWebViewPageFinished, url)
            super.onPageFinished(view, url)
        }

        override fun onReceivedSslError(
            view: WebView,
            handler: SslErrorHandler,
            error: SslError,
        ) {
            val primErrorStringId = when (error.primaryError) {
                SSL_EXPIRED -> sf__ssl_expired
                SSL_IDMISMATCH -> sf__ssl_id_mismatch
                SSL_NOTYETVALID -> sf__ssl_not_yet_valid
                SSL_UNTRUSTED -> sf__ssl_untrusted
                else -> sf__ssl_unknown_error
            }

            // Build the text message
            val text = getString(sf__ssl_error, getString(primErrorStringId))
            e(TAG, "Received SSL error for server: $text")

            // Show the toast
            makeText(baseContext, text, LENGTH_LONG).show()
            handler.cancel()
        }

        override fun onReceivedClientCertRequest(
            view: WebView,
            request: ClientCertRequest,
        ) {
            d(TAG, "Received client certificate request from server")
            request.proceed(key, certChain)
        }
    }

    companion object {

        // region General Constants

        internal const val NEW_USER = "new_user"
        private const val SETUP_REQUEST_CODE = 72
        private const val TAG = "LoginActivity"

        // `auth_trigger` values re-exported from BrowserAuthenticationManager for
        // companion-object references in tests and other SDK code.
        @VisibleForTesting
        internal const val AUTH_TRIGGER_ORG_CONFIG = "org_config"
        @VisibleForTesting
        internal const val AUTH_TRIGGER_MDM = "mdm"
        @VisibleForTesting
        internal const val AUTH_TRIGGER_FORCE_ADVANCED_AUTH = "force_advanced_auth"
        @VisibleForTesting
        internal const val AUTH_TRIGGER_LOGIN_FOR_ADMIN = "login_for_admin"

        private const val AUTHENTICATION_FAILED_INTENT = "com.salesforce.auth.intent.AUTHENTICATION_ERROR"
        private const val HTTP_ERROR_RESPONSE_CODE_INTENT = "com.salesforce.auth.intent.HTTP_RESPONSE_CODE"
        private const val RESPONSE_ERROR_INTENT = "com.salesforce.auth.intent.RESPONSE_ERROR"
        private const val RESPONSE_ERROR_DESCRIPTION_INTENT = "com.salesforce.auth.intent.RESPONSE_ERROR_DESCRIPTION"

        // This parses the expected "rgb(x, x, x)" string.
        internal val rgbTextPattern = "rgb\\((\\d{1,3}), (\\d{1,3}), (\\d{1,3})\\)".toRegex()

        // endregion
        // region LoginWebviewClient Constants

        internal const val ABOUT_BLANK = "about:blank"

        /**
         * The background color of login.salesforce.com, used as the Custom Tab toolbar color
         * (unless the app overrides it via [LoginViewModel.topBarColor]).
         */
        internal val LOGIN_BACKGROUND_COLOR = Color(red = 244, green = 246, blue = 249)

        /**
         * The Custom Tab toolbar color: the app-provided [LoginViewModel.topBarColor] when set,
         * otherwise the fixed [LOGIN_BACKGROUND_COLOR].
         */
        @VisibleForTesting
        internal fun customTabToolbarColor(topBarColor: Color?): Color =
            topBarColor ?: LOGIN_BACKGROUND_COLOR

        internal const val BACKGROUND_COLOR_JAVASCRIPT =
            "(function() { return window.getComputedStyle(document.body, null).getPropertyValue('background-color'); })();"

        internal fun validateAndExtractBackgroundColor(javaScriptResult: String): Color? {
            val rgbMatch = rgbTextPattern.find(javaScriptResult)

            // groupValues[0] is the entire match.  [1] is red, [2] is green, [3] is green.
            rgbMatch?.groupValues?.get(3) ?: return null
            val red = rgbMatch.groupValues[1].toIntOrNull() ?: return null
            val green = rgbMatch.groupValues[2].toIntOrNull() ?: return null
            val blue = rgbMatch.groupValues[3].toIntOrNull() ?: return null

            return Color(red, green, blue)
        }

        // endregion
        // region Telemetry marker selection

        /**
         * Selects the L-marker (login server type) for telemetry.
         * Exactly one of L1–L5 is selected.
         *
         * @param usedWelcomeDiscovery Whether the Welcome Discovery flow was used (captured before WD global is cleared)
         * @param loginServerUrl The selected login server URL at auth completion time, or the
         * Native Login URL for a Native Login
         * @return The L-marker feature code to register
         */
        internal fun selectLMarker(usedWelcomeDiscovery: Boolean, loginServerUrl: String): String = when {
            usedWelcomeDiscovery -> FEATURE_LOGIN_SERVER_WELCOME_DISCOVERY                         // L3
            LoginServerManager.isProductionLoginServer(loginServerUrl) -> FEATURE_LOGIN_SERVER_PRODUCTION  // L1
            LoginServerManager.SANDBOX_LOGIN_URL == loginServerUrl -> FEATURE_LOGIN_SERVER_SANDBOX  // L2
            LoginServerManager.isMyDomainServer(loginServerUrl) -> FEATURE_LOGIN_SERVER_MY_DOMAIN   // L4
            else -> FEATURE_LOGIN_SERVER_OTHER                                                      // L5
        }

        /**
         * Selects the B-marker (browser login reason) for telemetry.
         * Returns exactly one of B1, B3, or B4 if browser login was used, or null if it was not.
         * Priority: B3 (admin) > B4 (force flag) > B1 (server auth config)
         *
         * Note: B2 (MDM) is defined in [Features] but is never selected on Android. On Android,
         * MDM forces cert auth via a different code path that never sets [completedViaBrowserTab].
         *
         * @param completedViaBrowserTab Whether login completed via browser Custom Tab
         * @param completedViaAdminCustomTab Whether login completed via the "Login for Admin" Custom Tab
         * @param isMdmForced Unused on Android — reserved for future use (always pass false)
         * @param forceAdvancedAuth Whether the [SalesforceSDKManager.forceAdvancedAuthentication] flag is set
         * @return The B-marker feature code to register, or null if browser login was not used
         */
        @VisibleForTesting
        internal fun selectBMarker(
            completedViaBrowserTab: Boolean,
            completedViaAdminCustomTab: Boolean,
            @Suppress("UNUSED_PARAMETER") isMdmForced: Boolean,
            forceAdvancedAuth: Boolean,
        ): String? = when {
            !completedViaBrowserTab -> null
            completedViaAdminCustomTab -> FEATURE_BROWSER_LOGIN_FOR_ADMIN   // B3
            forceAdvancedAuth -> FEATURE_BROWSER_LOGIN_FORCE_FLAG           // B4
            else -> FEATURE_BROWSER_LOGIN_SERVER_AUTH_CONFIG                // B1 fallthrough
        }

        /**
         * Selects the `auth_trigger` value sent to `/services/oauth2/authorize` on the native
         * browser (Custom Tab) path, telling the server why browser login was chosen.
         * Priority: login_for_admin > mdm > force_advanced_auth > org_config, mirroring
         * [selectBMarker]'s B3 > B2 > B4 > B1 priority.
         *
         * @param isAdminLogin Whether this Custom Tab launch is the "Login for Admin" flow
         * @param isMdmForced Unused on Android — reserved for future use (always pass false).
         * See [selectBMarker]'s identically-named parameter: MDM forces cert auth via a
         * different code path that never reaches the Custom Tab launch.
         * @param forceAdvancedAuth Whether the [SalesforceSDKManager.forceAdvancedAuthentication] flag is set
         * @return The `auth_trigger` value to send with the authorize request
         */
        @VisibleForTesting
        internal fun selectAuthTrigger(
            isAdminLogin: Boolean,
            @Suppress("UNUSED_PARAMETER") isMdmForced: Boolean,
            forceAdvancedAuth: Boolean,
        ): String = when {
            isAdminLogin -> AUTH_TRIGGER_LOGIN_FOR_ADMIN         // B3 — highest priority
            forceAdvancedAuth -> AUTH_TRIGGER_FORCE_ADVANCED_AUTH // B4
            else -> AUTH_TRIGGER_ORG_CONFIG                       // B1 — fallback
            // B2/mdm unreachable here — MDM forces cert auth on Android, see selectBMarker
        }

        // endregion
        // region Log In Via Salesforce Identity API UI Bridge Front Door URL Public Implementation

        /**
         * For QR code login URLs, the URL path which distinguishes them from other URLs provided by
         * the app's internal QR code reader or deep link intents from external QR code readers.
         *
         * Apps may customize this so long as it matches the server-side Apex class or other code
         * generating the QR code.
         *
         * Apps need not use the QR code login URL structure provided in this companion object if
         * they wish to entirely customize the QR code login URL format and implement a custom
         * parsing scheme.
         */
        @Suppress("MemberVisibilityCanBePrivate")
        var qrCodeLoginUrlPath = "/login/qr"

        /**
         * For QR code login URLs, the URL query string parameter name for the Salesforce Identity
         * API UI Bridge parameters JSON object.
         *
         * Apps may customize this so long as it matches the server-side Apex class or other code
         * generating the QR code.
         */
        @Suppress("MemberVisibilityCanBePrivate")
        var qrCodeLoginUrlJsonParameterName = "bridgeJson"

        /**
         * For QR code login URLs, the Salesforce Identity API UI Bridge parameters JSON key for the
         * frontdoor URL.
         *
         * Apps may customize this so long as it matches the server-side Apex class or other code
         * generating the QR code.
         */
        @Suppress("MemberVisibilityCanBePrivate")
        var qrCodeLoginUrlJsonFrontdoorBridgeUrlKey = "frontdoor_bridge_url"

        /**
         * For QR code login URLs, the Salesforce Identity API UI Bridge parameters JSON key for the
         * PKCE code verifier, which is only used when the front door URL was generated for the web
         * server authorization flow.  The user agent flow does not require a value for this
         * parameter.
         *
         * Apps may customize this so long as it matches the server-side Apex class or other code
         * generating the QR code.
         */
        @Suppress("MemberVisibilityCanBePrivate")
        var qrCodeLoginUrlJsonPkceCodeVerifierKey = "pkce_code_verifier"

        /**
         * Determines if the provided intent has QR code login parameters.
         * @param intent The intent to determine QR code login enablement for
         * @return Boolean true if the intent has QR code login parameters or
         * false otherwise
         */
        fun isQrCodeLoginUrlIntent(
            intent: Intent,
        ) = intent.data?.path?.contains(qrCodeLoginUrlPath) == true

        /**
         * Determines if the provided intent has front door bridge URL
         * parameters.
         * @param intent The intent to determine front door bridge URL
         * enablement for
         * @return Boolean true if the intent has front door bridge URL
         * parameters or false otherwise
         */
        private fun isFrontdoorBridgeUrlIntent(
            intent: Intent,
        ) = intent.hasExtra(EXTRA_KEY_FRONTDOOR_BRIDGE_URL)

        /**
         * Parses Salesforce Identity API UI Bridge parameters from the provided login QR code login
         * URL.
         * @param qrCodeLoginUrl The QR code login URL
         * @return The UI Bridge API parameters or null if the QR code login URL cannot provide them
         * for any reason
         */
        fun uiBridgeApiParametersFromQrCodeLoginUrl(
            qrCodeLoginUrl: String?,
        ) = qrCodeLoginUrl?.let { qrCodeLoginUrlUnwrapped ->
            uiBridgeApiJsonFromQrCodeLoginUrl(qrCodeLoginUrlUnwrapped)?.let { uiBridgeApiJson ->
                uiBridgeApiParametersFromUiBridgeApiJson(uiBridgeApiJson)
            }
        }

        /**
         * A data class representing Salesforce Identity API UI Bridge parameters.
         */
        data class UiBridgeApiParameters(

            /** The front door bridge URL */
            val frontdoorBridgeUrl: String,

            /** The PKCE code verifier */
            val pkceCodeVerifier: String?,
        )

        // endregion
        // region Salesforce Welcome Login Public Implementation

        /** Intent extra key for Salesforce Welcome login username hint value */
        const val EXTRA_KEY_LOGIN_HINT = "login_hint"

        /** Intent extra key for Salesforce Welcome login host to use with login hint */
        const val EXTRA_KEY_LOGIN_HOST = "login_host"

        // endregion
        // region Log In Via Salesforce Identity API UI Bridge Front Door URL Private Implementation

        /** Extras key for the Salesforce Identity API UI Bridge front door URL */
        const val EXTRA_KEY_FRONTDOOR_BRIDGE_URL = "frontdoor_bridge_url"

        /** Extras key for the Salesforce Identity API UI PKCE code verifier */
        const val EXTRA_KEY_PKCE_CODE_VERIFIER = "pkce_code_verifier"

        /**
         * For QR code login URLs, a regular expression to extract the Salesforce Identity API UI
         * Bridge parameter JSON string.
         */
        private val qrCodeLoginJsonRegex by lazy {
            """\?$qrCodeLoginUrlJsonParameterName=(%7B.*%7D)""".toRegex()
        }

        /**
         * Parses Salesforce Identity API UI Bridge parameters JSON string from the provided QR code
         * login URL.
         *
         * @param qrCodeLoginUrl The QR code login URL
         * @return String: The UI Bridge API parameter JSON or null if the QR code login URL cannot
         * provide the JSON for any reason
         */
        private fun uiBridgeApiJsonFromQrCodeLoginUrl(
            qrCodeLoginUrl: String,
        ) = qrCodeLoginJsonRegex.find(qrCodeLoginUrl)?.groups?.get(1)?.value?.let {
            URLDecoder.decode(it, "UTF-8")
        }

        /**
         * Creates Salesforce Identity API UI Bridge parameters from the provided JSON string.
         * @param uiBridgeApiParameterJsonString The UI Bridge API parameters JSON string
         * @return The UI Bridge API parameters
         */
        private fun uiBridgeApiParametersFromUiBridgeApiJson(
            uiBridgeApiParameterJsonString: String,
        ) = JSONObject(uiBridgeApiParameterJsonString).let { uiBridgeApiParameterJson ->
            UiBridgeApiParameters(
                uiBridgeApiParameterJson.getString(qrCodeLoginUrlJsonFrontdoorBridgeUrlKey),
                when (uiBridgeApiParameterJson.has(qrCodeLoginUrlJsonPkceCodeVerifierKey)) {
                    true -> uiBridgeApiParameterJson.optString(qrCodeLoginUrlJsonPkceCodeVerifierKey)
                    else -> null
                }
            )
        }

        // endregion
        // region Salesforce Welcome Login Private Implementation

        /** The default Salesforce Welcome Discovery mobile callback URL.  This value is fixed until future Salesforce Welcome updates */
        internal const val SALESFORCE_WELCOME_DISCOVERY_MOBILE_CALLBACK_URL = "sfdc://discocallback"

        /** The Salesforce Welcome Discovery mobile callback URL's "login hint" parameter key */
        private const val SALESFORCE_WELCOME_DISCOVERY_MOBILE_CALLBACK_URL_QUERY_PARAMETER_KEY_LOGIN_HINT = "login_hint"

        /** The Salesforce Welcome Discovery mobile callback URL's "my domain" parameter key */
        private const val SALESFORCE_WELCOME_DISCOVERY_MOBILE_CALLBACK_URL_QUERY_PARAMETER_KEY_MY_DOMAIN = "my_domain"

        /** The Salesforce Welcome Discovery mobile URL's callback URL query string parameter name */
        @VisibleForTesting
        const val SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CALLBACK_URL = "callback_url"

        /** The Salesforce Welcome Discovery mobile URL's client id (consumer key) query string parameter name */
        @VisibleForTesting
        const val SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID = "client_id"

        /** The Salesforce Welcome Discovery mobile URL's client version query string parameter name */
        @VisibleForTesting
        const val SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_VERSION = "client_version"

        /** The URL path used by Salesforce Welcome Discovery URLs */
        @VisibleForTesting
        const val SALESFORCE_WELCOME_DISCOVERY_URL_PATH = "/discovery"

        /**
         * The result of a simulated Welcome Discovery flow. Holds the values that the real
         * `sfdc://discocallback?login_hint=&my_domain=` URL would have provided.  Set on
         * [SalesforceSDKManager.simulatedDiscoveryResult] from the Login Options screen to
         * bypass the email round-trip during automated tests.
         */
        data class SimulatedDiscoveryResult(
            val loginHint: String,
            val loginHost: String,
        )

        /**
         * Determines if the provided URL has the Salesforce Welcome Discovery
         * path.
         * @param uri The URL to examine for the Salesforce Welcome Discovery
         * path
         * @return Boolean true if the URL has the Salesforce Welcome Discovery
         * path or false otherwise
         */
        fun isSalesforceWelcomeDiscoveryUrlPath(
            uri: Uri,
        ) = uri.path?.contains(
            SALESFORCE_WELCOME_DISCOVERY_URL_PATH
        ) == true

        /**
         * Determines if the provided URL has the Salesforce Welcome Discovery
         * path and parameters for mobile callback.  The client id (consumer
         * key) of the URL must match the boot config's consumer key.
         * @param uri The URL to examine for the Salesforce Welcome Discovery
         * path and parameters for mobile callback
         * @return Boolean true if the URL has the Salesforce Welcome Discovery
         * path and parameters for mobile callback and matches the boot config's
         * consumer key or false otherwise
         */
        fun isSalesforceWelcomeDiscoveryMobileUrl(
            uri: Uri,
        ): Boolean {
            if (!uri.isHierarchical) return false

            val isDiscovery = isSalesforceWelcomeDiscoveryUrlPath(uri)

            return isDiscovery && uri.queryParameterNames.contains(
                SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID
            ) && uri.queryParameterNames.contains(
                SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_VERSION
            ) && uri.queryParameterNames.contains(
                SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CALLBACK_URL
            )
        }

        /**
         * Determines if the provided URL has the Salesforce Welcome Discovery
         * path and parameters for mobile callback.  The client id (consumer
         * key) of the URL must match the boot config's consumer key.
         * @param uri The URL to examine for the Salesforce Welcome Discovery
         * path and parameters for mobile callback
         * @return Boolean true if the URL has the Salesforce Welcome Discovery
         * path and parameters for mobile callback and matches the boot config's
         * consumer key or false otherwise
         */
        @Deprecated(message = "Deprecated in 13.1.1.  Will be removed in 14.0.0.  Use isSalesforceWelcomeDiscoveryMobileUrl(Uri).")
        fun isSalesforceWelcomeDiscoveryMobileUrl(
            @Suppress("unused") context: Context,
            uri: Uri,
        ) = isSalesforceWelcomeDiscoveryMobileCallbackUrl(uri)

        /**
         * Determines if the provided URL is a Salesforce Welcome Discovery
         * mobile callback URL.
         * @param uri The URL to determine is a Salesforce Welcome Discovery
         * mobile callback URL
         * @return Boolean true if the URL is a Salesforce Welcome Discovery
         * mobile callback URL, false otherwise
         */
        private fun isSalesforceWelcomeDiscoveryMobileCallbackUrl(uri: Uri) =
            uri.toString().startsWith(SALESFORCE_WELCOME_DISCOVERY_MOBILE_CALLBACK_URL)

        /**
         * Starts login with the provided Salesforce Welcome login username hint
         * and login host.
         * @param context The Android context
         * @param loginHint The Salesforce Welcome login username hint
         * @param loginHost The Salesforce Welcome login host
         */
        @VisibleForTesting
        internal fun startDefaultLoginWithHintAndHost(
            context: Context,
            loginHint: String,
            loginHost: String,
        ) {
            Intent(context, SalesforceSDKManager.getInstance().webViewLoginActivityClass).apply {
                putExtra(EXTRA_KEY_LOGIN_HINT, loginHint)
                putExtra(EXTRA_KEY_LOGIN_HOST, loginHost)
                flags = FLAG_ACTIVITY_SINGLE_TOP
                context.startActivity(this)
            }
        }

        // endregion
    }

    // region Activity Result Callback Classes

    /**
     * An activity result callback used when browser-based authentication loads
     * the OAuth authorization URL in the external browser custom tab activity.
     * @param activity The login activity.  This parameter is intended for
     * testing purposes only. Defaults to this inner class receiver
     */
    @VisibleForTesting
    internal inner class CustomTabActivityResult(
        private val activity: LoginActivity = this@LoginActivity,
    ) : ActivityResultCallback<ActivityResult> {

        override fun onActivityResult(result: ActivityResult) {
            // Android can deliver RESULT_CANCELED before the OAuth redirect. Delegate to the
            // manager so the state machine can resolve the race on onResume.
            if (result.resultCode == RESULT_CANCELED) {
                activity.browserAuthManager.handleActivityResult(RESULT_CANCELED)
            }
        }
    }

    /**
     * Activity result callback for the "Login for Admin" custom tab.
     * Cancelling here is a no-op — the manager's handleActivityResult(isAdmin=true) returns
     * immediately, leaving the existing WebView login page intact.
     */
    @VisibleForTesting
    internal inner class AdminCustomTabActivityResult(
        private val activity: LoginActivity = this@LoginActivity,
    ) : ActivityResultCallback<ActivityResult> {
        override fun onActivityResult(result: ActivityResult) {
            if (result.resultCode == RESULT_CANCELED) {
                activity.browserAuthManager.handleActivityResult(RESULT_CANCELED, isAdmin = true)
            }
        }
    }

    // endregion
    // region Observer Classes

    /**
     * An observer for pending login server that continues the authentication
     * flow by determining the switch between default login and Salesforce
     * Welcome Discovery before applying the pending login server to the
     * activity.
     * @param activity The login activity.  This parameter is intended for
     * testing purposes only. Defaults to this inner class receiver
     */
    @VisibleForTesting
    internal inner class PendingServerObserver(
        private val activity: LoginActivity = this@LoginActivity,
    ) : Observer<String> {
        override fun onChanged(value: String) {
            val pendingServerUri = value.toUri()
            val intent = activity.intent
            val data = intent.data

            // Guard against observing a pending login server already provided by the intent data, such as a Salesforce Welcome Discovery mobile URL.
            val dataHostMatches = data?.host == pendingServerUri.host
            val dataPathMatches = data?.path == pendingServerUri.path
            val uriMatches = dataHostMatches && dataPathMatches
            val extraMatches = intent.getStringExtra(EXTRA_KEY_LOGIN_HOST) == pendingServerUri.host
            if (uriMatches || extraMatches) {
                activity.viewModel.previousPendingServer = value
                return
            }

            // Use the URL to switch between default or Salesforce Welcome Discovery log in, if applicable.
            if (activity.switchDefaultOrSalesforceWelcomeDiscoveryLogin(pendingServerUri)) {
                activity.viewModel.previousPendingServer = value
                return
            }

            activity.viewModel.applyPendingServer(pendingLoginServer = value)
        }
    }

    // endregion
}
