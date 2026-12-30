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

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebView
import androidx.annotation.VisibleForTesting
import androidx.annotation.VisibleForTesting.Companion.PROTECTED
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Color.Companion.Black
import androidx.compose.ui.graphics.Color.Companion.White
import androidx.compose.ui.graphics.luminance
import androidx.core.net.toUri
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.salesforce.androidsdk.R.string.oauth_display_type
import com.salesforce.androidsdk.R.string.sf__login_with_biometric
import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.app.SalesforceSDKManager.Theme.DARK
import com.salesforce.androidsdk.app.SalesforceSDKManager.Theme.LIGHT
import com.salesforce.androidsdk.auth.AppAttestationContext.captureAppAttestationTransaction
import com.salesforce.androidsdk.auth.AppAttestationContext.withAppAttestationTransaction
import com.salesforce.androidsdk.auth.AppAttestationTransaction
import com.salesforce.androidsdk.auth.HttpAccess
import com.salesforce.androidsdk.auth.OAuth2
import com.salesforce.androidsdk.auth.OAuth2.TokenEndpointResponse
import com.salesforce.androidsdk.auth.OAuth2.exchangeCode
import com.salesforce.androidsdk.auth.defaultBuildAccountName
import com.salesforce.androidsdk.auth.dpop.DPoPKeyManager
import com.salesforce.androidsdk.auth.dpop.DPoPProofBuilder
import com.salesforce.androidsdk.auth.onAuthFlowComplete
import com.salesforce.androidsdk.config.BootConfig
import com.salesforce.androidsdk.config.LoginServerManager
import com.salesforce.androidsdk.config.LoginServerManager.LoginServer
import com.salesforce.androidsdk.config.OAuthConfig
import com.salesforce.androidsdk.config.RuntimeConfig.ConfigKey.OnlyShowAuthorizedHosts
import com.salesforce.androidsdk.config.RuntimeConfig.getRuntimeConfig
import com.salesforce.androidsdk.security.SalesforceKeyGenerator.getRandom128ByteKey
import com.salesforce.androidsdk.security.SalesforceKeyGenerator.getSHA256Hash
import com.salesforce.androidsdk.ui.LoginActivity.Companion.ABOUT_BLANK
import com.salesforce.androidsdk.ui.LoginActivity.Companion.isSalesforceWelcomeDiscoveryUrlPath
import com.salesforce.androidsdk.util.SalesforceSDKLogger.e
import com.salesforce.androidsdk.util.SalesforceSDKLogger.i
import com.salesforce.androidsdk.util.SalesforceSDKLogger.w
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.net.URLEncoder
import java.security.interfaces.ECPublicKey
import kotlin.coroutines.CoroutineContext

/**
 * View model for the login activity managing OAuth authorization URL
 * generation, server selection, and authentication flow state.
 * @param bootConfig The boot configuration providing default OAuth
 * client credentials, redirect URI, and scopes
 * @param backgroundContext The coroutine context used for background
 * work such as OAuth configuration resolution and URL generation.
 * This parameter is intended for testing purposes only. Defaults to
 * [IO]
 */
open class LoginViewModel(
    val bootConfig: BootConfig,
    @get:VisibleForTesting internal val backgroundContext: CoroutineContext = IO,
) : ViewModel() {

    // region UI Customization

    /** TopAppBar Color.  Defaults to WebView background color. */
    open var topBarColor: Color? = null

    /** TopAppBar text.  Defaults to login server url. */
    open var titleText: String? = null

    /**
     * TopAppBar text Color.  Defaults to black on light backgrounds and white
     * on dark backgrounds.  Back and menu buttons will match this color.
     */
    open var titleTextColor: Color? = null

    /** Loading Indicator */
    open val loadingIndicator: (@Composable () -> Unit)? = null

    // DefaultBottomAppBar Customization

    /**
     * A custom button to display on the login view bottom app bar.
     *
     * Note: This button will not be displayed if the user is locked by Biometric Authentication
     * or the Identity Provider flow is enabled.
     */
    open val customBottomBarButton = mutableStateOf<BottomBarButton?>(null)

    // Override App Bars
    /** TopAppBar that will be used instead of the default. */
    open val topAppBar: (@Composable () -> Unit)? = null

    /** BottomAppBar that will be used instead of the default. */
    open val bottomAppBar: (@Composable () -> Unit)? = null

    // endregion

    // Public LiveData
    /** The login server that has been selected by the login server manager, has an authentication configuration and is ready for use */
    val selectedServer = MediatorLiveData<String>()

    /** The selected login server's OAuth authorization URL for use in the web view when browser-based authentication is inactive */
    val loginUrl = MediatorLiveData<String>()

    /**
     * The selected login server's OAuth authorization URL for use in the
     * external browser custom tab when browser-based authentication is active.
     * This provides the login flow with the requirements for advanced
     * authentication, such as client certificates.
     *
     * Future enhancement: Use CustomTabsClient.warmup() and
     * CustomTabsSession.mayLaunchUrl() to pre-warm the browser and
     * speculatively pre-load this URL whenever it changes, improving custom
     * tab launch performance.
     */
    val browserCustomTabUrl = MediatorLiveData<String>()

    /** The Salesforce Identity API UI Bridge front door bridge URL for use in the web view when overriding the standard login URL */
    val frontDoorBridgeUrl = MediatorLiveData<String?>()

    /**
     * Snapshot of all attempt inputs captured at the time the authorization URL is built by
     * [generateAuthorizationUrl]. Passed to [onBrowserCustomTabReady] and stored here for the
     * admin launch path so every launch pairs its URL with the exact inputs that produced it.
     */
    internal data class LaunchAttemptSnapshot(
        val loginServerUrl: String,
        val oAuthConfig: OAuthConfig,
        val codeVerifier: String,
        val pendingCredentialsId: String?,
        val resolvedConsumerKey: String,
        val appAttestationTransaction: AppAttestationTransaction,
    )

    /**
     * Snapshot of the most recently built authorization URL's attempt inputs. Stored here so
     * [LoginActivity.launchLoginForAdminsAction] can retrieve the same inputs that produced
     * [browserCustomTabUrl] without re-reading the live ViewModel state.
     */
    internal var pendingLaunchAttemptSnapshot: LaunchAttemptSnapshot? = null

    /**
     * Callback invoked when [browserCustomTabUrl] is ready. The second argument is a full
     * [LaunchAttemptSnapshot] capturing all inputs used to build the URL — the Activity uses
     * this to populate the attempt context without re-reading any live ViewModel field.
     */
    internal var onBrowserCustomTabReady: ((url: String, snapshot: LaunchAttemptSnapshot) -> Unit)? = null

    /**
     * The callback notified when a WebView OAuth authorization URL's matching
     * token-exchange state is set, before URL observers are notified.
     */
    internal var onWebViewUrlReady: (() -> Unit)? = null

    var showServerPicker = mutableStateOf(false)
    var loading = mutableStateOf(false)

    // Internal LiveData

    /** The Kotlin Coroutine Job fetching the pending login server's authentication configuration */
    @VisibleForTesting
    internal var authenticationConfigurationFetchJob: Job? = null

    /** The login server that has been selected by the login server manager and is pending authentication configuration before becoming the selected login server */
    internal val pendingServer = MediatorLiveData<String>()

    /** The previously observed pending login server for use in switching between default and Salesforce Welcome Discovery log in */
    @VisibleForTesting
    internal var previousPendingServer: String? = null

    internal val authFinished = mutableStateOf(false)
    @Suppress("DEPRECATION") // Reads the deprecated isIDPLoginFlowEnabled flag until it is removed in 15.0.
    internal val isIDPLoginFlowEnabled = derivedStateOf {
        SalesforceSDKManager.getInstance().isIDPLoginFlowEnabled
    }
    internal val showBiometricAuthenticationButton = derivedStateOf {
        with(SalesforceSDKManager.getInstance()) {
            biometricAuthenticationManager?.run {
                locked && hasBiometricOptedIn()
                    && userAccountManager.currentUser?.nativeLogin != true
            }
        } ?: false
    }
    internal val biometricAuthenticationButtonText = mutableIntStateOf(sf__login_with_biometric)
    internal val biometricAuthenticationButtonAction = mutableStateOf<(() -> Unit)?>(null)

    /**
     * Whether the system biometric prompt is currently on screen.  Set by [LoginActivity] around the
     * prompt's lifecycle (true when presented, false when it succeeds or is dismissed) so the login
     * loading indicator can be suppressed behind the prompt.  A snapshot-backed flag is required here
     * rather than deriving from [BiometricAuthenticationManager.locked]: `locked` is a plain var, so a
     * derivedStateOf reading it never recomposes when it flips on unlock and the spinner would never
     * reappear for the subsequent token refresh.
     */
    internal val biometricPromptShowing = mutableStateOf(false)

    /** Whether the biometric opt-in dialog should be shown, driven by [LoginActivity.onAuthFlowFinished]. */
    internal var showBiometricOptInDialog = mutableStateOf(false)

    /** Callback invoked with the user's opt-in choice when the biometric opt-in dialog is dismissed. Set by the Activity. */
    internal var onBiometricOptInResultAction: ((optedIn: Boolean) -> Unit)? = null

    internal fun onBiometricOptInResult(optedIn: Boolean) {
        showBiometricOptInDialog.value = false
        onBiometricOptInResultAction?.invoke(optedIn)
    }

    internal var dynamicBackgroundColor = mutableStateOf(White)
    internal var dynamicBackgroundTheme =
        derivedStateOf { if (dynamicBackgroundColor.value.luminance() > 0.5) DARK else LIGHT }
    internal var dynamicHeaderTextColor =
        derivedStateOf { if (dynamicBackgroundColor.value.luminance() > 0.5) Black else White }
    internal val defaultTitleText: String
        get() = if (loginUrl.value == ABOUT_BLANK) "" else selectedServer.value ?: ""

    internal val serverPickerAddConnectionButtonVisible = !getRuntimeConfig(SalesforceSDKManager.getInstance().appContext).getBoolean(OnlyShowAuthorizedHosts)

    /** Additional Auth Values used for login. */
    open var additionalParameters = hashMapOf<String, String>()

    /**
     * Credentials identifier pre-generated for a pending DPoP login; reused in doCodeExchange().
     * Backed by an [AtomicReference] so compare-and-set at exchange time is race-free.
     */
    private val _pendingCredentialsIdentifier = java.util.concurrent.atomic.AtomicReference<String?>(null)

    @VisibleForTesting
    internal var pendingCredentialsIdentifier: String?
        get() = _pendingCredentialsIdentifier.get()
        set(value) { _pendingCredentialsIdentifier.set(value) }

    /** Connected App/External Client App client Id. */
    @Deprecated("Will be removed in Mobile SDK 14.0, please use " +
            "SalesforceSDKManager.getInstance().appConfigForLoginHost.")
    @VisibleForTesting(PROTECTED)
    internal open var clientId: String = bootConfig.remoteAccessConsumerKey

    /** Authorization Display Type used for login. */
    protected open val authorizationDisplayType =
        SalesforceSDKManager.getInstance().appContext.getString(oauth_display_type)

    /**
     * Returns the OAuth flow selected for the current authorization URL. Before
     * URL generation, selects from [sdkManager]'s current settings. A
     * front-door bridge uses its PKCE verifier to select the flow.
     *
     * @param sdkManager The SDK authentication settings.
     * @return True for Web Server Flow, false for User-Agent Flow.
     */
    internal fun useWebServerFlow(
        sdkManager: SalesforceSDKManager = SalesforceSDKManager.getInstance(),
    ) = if (isUsingFrontDoorBridge) frontdoorBridgeCodeVerifier != null
    else authorizationUsesWebServerFlow
        ?: useWebServerFlow(sdkManager, sdkManager.appAttestationEnabled)

    /**
     * The OAuth flow selected for the current authorization URL, or null before
     * an authorization URL has been generated.
     */
    private var authorizationUsesWebServerFlow: Boolean? = null

    /**
     * The OAuth login server for the published authorization URL, or null
     * before an authorization URL has been generated.
     */
    private var authorizationServer: String? = null

    /**
     * Determines whether OAuth authorization requires Web Server Flow using
     * [capturedAppAttestationEnabled] and [sdkManager]'s authentication
     * settings.
     *
     * A front-door bridge URL takes precedence: a PKCE code verifier selects
     * Web Server Flow; its absence selects User-Agent Flow. Otherwise, Web
     * Server Flow is selected when web-server authentication, browser login, a
     * single-server custom tab or [capturedAppAttestationEnabled] is true.
     */
    @Suppress("DEPRECATION") // Reads the deprecated useWebServerAuthentication flag until it is removed in 15.0.
    private fun useWebServerFlow(
        sdkManager: SalesforceSDKManager,
        capturedAppAttestationEnabled: Boolean,
    ): Boolean = with(sdkManager) {
        // First, an in-use Salesforce Identity API UI Bridge front-door bridge URL takes precedence.
        if (isUsingFrontDoorBridge) {
            // A front-door bridge URL accompanied by a PKCE code verifier requires Web Server Flow.  Otherwise, User Agent-Flow must be used.
            frontdoorBridgeCodeVerifier != null
        }
        // Second, when not using a front-door bridge URL, the app's preferences can be used.
        // App attestation always requires Web Server Flow because attestation is only supported at the token endpoint.
        else {
            useWebServerAuthentication || isBrowserLoginEnabled || singleServerCustomTabActivity || capturedAppAttestationEnabled
        }
    }

    /**
     * Setting this option to true will enable a mode where only a custom tab will be shown.  The first server will be
     * launched in a custom tab immediately and the user will not be able to switch servers.  The LoginActivity is
     * ended if the user attempts to back out of the custom tab.
     *
     * Since browser based authentication requires PKCE (and therefore the Web Server flow) the User Agent flow
     * cannot be used while in this mode.
     */
    open val singleServerCustomTabActivity = false

    /** Value representing if the back button should be shown on the login view. */
    open val shouldShowBackButton = with(SalesforceSDKManager.getInstance()) {
        when {
            // Never show back while biometric-locked; user must authenticate.
            biometricAuthenticationManager?.locked == true -> false
            /*
             * Native Login uses this WebView LoginActivity as a dismissible
             * fallback: handleBackBehavior() finishes and returns to the native
             * login activity, so show the back affordance to match — even with
             * no authenticated users yet.
             */
            nativeLoginActivity != null || isDebugNativeLoginActive -> true
            // Otherwise show back only when an authenticated user exists.
            else -> !userAccountManager.authenticatedUsers.isNullOrEmpty()
        }
    }

    // The default, locally generated code verifier.
    // Not annotated @VisibleForTesting: written from LoginActivity.buildBrowserOnCompleted
    // (production code); `internal` provides test accessibility.
    internal var codeVerifier: String? = null

    /** The Salesforce Welcome Login hint parameter value for the OAuth authorize endpoint */
    internal var loginHint: String? = null

    // For Salesforce Identity API UI Bridge support, indicates use of an overriding front door bridge URL.
    internal val isUsingFrontDoorBridge: Boolean
        get() = frontDoorBridgeUrl.value != null

    /**
     * The App Attestation transaction captured for the current OAuth
     * authorization attempt. Set by [generateAuthorizationUrl] and
     * [generateMigrationAuthorizationPath] (production code). The
     * [VisibleForTesting] annotation widens access from private so test code
     * can read and set the field directly for race condition verification.
     */
    @VisibleForTesting
    internal var appAttestationTransaction: AppAttestationTransaction? = null

    // The optional server used for code exchange.
    internal var frontdoorBridgeServer: String? = null

    // The optional web server flow code verifier accompanying the front door bridge server.
    internal var frontdoorBridgeCodeVerifier: String? = null

    /**
     * Per-call DPoP intent for a pending token-migration re-auth, overriding
     * [SalesforceSDKManager.useDPoP] for that single migration.  Null means "use the global
     * flag" (normal login behavior, unchanged).  Set immediately before
     * [generateMigrationAuthorizationPath] and reset to null once that call returns so the
     * override never leaks into a later, unrelated login on this shared view model.
     */
    internal var dpopOverride: Boolean? = null

    // Dynamic OAuth Config - initialized with bootConfig, then updated asynchronously
    internal var oAuthConfig = OAuthConfig(bootConfig)

    @VisibleForTesting
    internal val consumerKey: String
        get() = consumerKeyFor(oAuthConfig)

    /**
     * Returns the legacy [clientId] override or [config]'s OAuth consumer key.
     */
    private fun consumerKeyFor(config: OAuthConfig) =
        if (clientId != bootConfig.remoteAccessConsumerKey) clientId else config.consumerKey

    init {
        // When the login server manager selects a login server, first fetch its authentication configuration by setting the pending login server. Second, the selected login server will be set afterwards.
        pendingServer.addSource(SalesforceSDKManager.getInstance().loginServerManager.selectedServer, PendingServerSource())

        // Update loginUrl when selectedServer updates so webview automatically reloads
        loginUrl.addSource(selectedServer, LoginUrlSource())
    }

    /**
     * Creates a Salesforce Welcome Discovery mobile URL using the provided
     * Salesforce Welcome Discovery host and path URL.
     * @param salesforceWelcomeDiscoveryHostAndPathUrl The Salesforce Welcome
     * Discovery host and path URL
     * @return A Salesforce Welcome Discovery mobile URL with all required
     * parameters
     */
    internal fun generateSalesforceWelcomeDiscoveryMobileUrl(
        salesforceWelcomeDiscoveryHostAndPathUrl: Uri
    ) = salesforceWelcomeDiscoveryHostAndPathUrl.buildUpon()
        .appendQueryParameter(
            LoginActivity.SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_ID,
            oAuthConfig.consumerKey,
        )
        .appendQueryParameter(
            LoginActivity.SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CLIENT_VERSION,
            URLEncoder.encode(SalesforceSDKManager.getInstance().appVersion, "utf8")
        )
        .appendQueryParameter(
            LoginActivity.SALESFORCE_WELCOME_DISCOVERY_MOBILE_URL_QUERY_PARAMETER_KEY_CALLBACK_URL,
            LoginActivity.SALESFORCE_WELCOME_DISCOVERY_MOBILE_CALLBACK_URL
        )
        .build()

    /** Reloads the WebView with a newly generated authorization URL. */
    open fun reloadWebView() {
        // If the user-selected login server (per LoginServerManager) is Salesforce Welcome
        // Discovery, load the Phase 1 discovery mobile URL directly instead of regenerating a
        // Phase-2-style auth URL.  We intentionally do NOT key off `selectedServer.value` here:
        // during Phase 2, the VM's selectedServer is the discovered My Domain, while the
        // LoginServerManager retains Welcome Discovery as the user's actual server selection.
        // This branch runs BEFORE the isUsingFrontDoorBridge short-circuit by design — Welcome
        // Discovery and frontdoor bridge are mutually exclusive in practice, but defense-in-depth
        // ordering ensures a stray frontdoor URL cannot suppress the discovery reload.
        SalesforceSDKManager.getInstance().loginServerManager.selectedLoginServer?.url
            ?.toUri()?.let { selectedLoginServerUri ->
                if (isSalesforceWelcomeDiscoveryUrlPath(selectedLoginServerUri)) {
                    // Reset the top app bar background to White synchronously so the bar flips
                    // immediately when the user reloads/re-selects Welcome Discovery from Phase 2.
                    // dynamicBackgroundColor is otherwise only updated by AuthWebViewClient.
                    // onPageFinished, which runs after the new page loads — the gap leaves the
                    // Phase-2 color visible on the bar even though the WebView URL has changed.
                    dynamicBackgroundColor.value = White
                    // The discovery URL is deterministic, so re-generating it yields an identical
                    // string and Compose skips the recomposition that reloads the WebView.  Blank it
                    // first (as the User Agent Flow branch below does) so the reassignment is always a
                    // change and the WebView reloads.
                    loginUrl.value = ABOUT_BLANK
                    // Must precede selectedServer reset — LoginUrlSource same-host short-circuit.
                    loginUrl.value =
                        generateSalesforceWelcomeDiscoveryMobileUrl(selectedLoginServerUri).toString()
                    // Must follow loginUrl — depends on same-host short-circuit seeing new loginUrl.
                    val welcomeUrl = selectedLoginServerUri.toString()
                    if (selectedServer.value != welcomeUrl) {
                        selectedServer.value = welcomeUrl
                    }
                    return
                }
            }

        if (!isUsingFrontDoorBridge) {
            selectedServer.value?.let { server ->
                // The Web Server Flow code challenge makes the authorization url unique each time,
                // which triggers recomposition.  For User Agent Flow, change it to blank.
                @Suppress("DEPRECATION") // Reads the deprecated useWebServerAuthentication flag until it is removed in 15.0.
                val useWebServer = SalesforceSDKManager.getInstance().useWebServerAuthentication
                if (!useWebServer) {
                    loginUrl.value = ABOUT_BLANK
                }

                viewModelScope.launch {
                    generateAuthorizationUrl(
                        server = server,
                        coroutineContext = backgroundContext,
                    )
                }
            }
        }
    }

    /** Clear WebView Cookies. */
    open fun clearCookies() =
        CookieManager.getInstance().removeAllCookies(null)

    /** Clear WebView Cache. */
    open fun clearWebViewCache(webView: WebView) {
        webView.clearCache(true)
    }

    /**
     * Automatically log in using the provided UI Bridge API parameters.
     * @param frontdoorBridgeUrl The UI Bridge API front door bridge API
     * @param pkceCodeVerifier The PKCE code verifier
     */
    fun loginWithFrontDoorBridgeUrl(
        frontdoorBridgeUrl: String,
        pkceCodeVerifier: String?,
    ) {
        frontdoorBridgeServer = with(URI(frontdoorBridgeUrl)) { "${scheme}://${host}" }
        frontdoorBridgeCodeVerifier = pkceCodeVerifier
        frontDoorBridgeUrl.value = frontdoorBridgeUrl
    }

    /**
     * The name to be shown for account in Settings -> Accounts & Sync
     * @return name to be shown for account in Settings -> Accounts & Sync
     */
    @VisibleForTesting(PROTECTED)
    internal open fun buildAccountName(
        username: String?,
        instanceServer: String?,
    ) = defaultBuildAccountName(username, instanceServer)

    /**
     * Applies a new pending login server.  The decision to authenticate in a
     * web browser custom tab will be made, which may require fetching the
     * authentication configuration.  The selected server and login URL (OAuth
     * authorization URL) will set to continue the flow.
     * @param sdkManager The Salesforce SDK manager.  This parameter is intended
     * for testing purposes only. Defaults to the shared instance
     * @param pendingLoginServer The new pending login server value
     */
    internal fun applyPendingServer(
        sdkManager: SalesforceSDKManager = SalesforceSDKManager.getInstance(),
        pendingLoginServer: String?,
    ) {
        val pendingLoginServerUnwrapped: String = pendingLoginServer ?: return

        // Recall this pending login server for reference by future updates.
        previousPendingServer = pendingLoginServerUnwrapped

        // When authorization via a single-server, custom tab activity is requested skip fetching the authorization configuration and immediately set the selected login server to generate the OAuth authorization URL.
        if (singleServerCustomTabActivity) {
            selectedServer.postValue(pendingLoginServerUnwrapped)
        }
        // Fetch the pending login server's authentication configuration to set the selected login server and OAuth authorization URL.
        else {
            authenticationConfigurationFetchJob?.cancel()
            authenticationConfigurationFetchJob = sdkManager.fetchAuthenticationConfiguration(
                loginServerUrl = pendingLoginServerUnwrapped,
            ) {
                selectedServer.postValue(pendingLoginServerUnwrapped)
                authenticationConfigurationFetchJob = null
            }
        }
    }

    /**
     * Called when the webview portion of the Web Server flow is finished.  Code exchange
     * passes the result to [onAuthFlowComplete] on success, which handles user creation.
     */
    internal fun onWebServerFlowComplete(
        code: String?,
        onAuthFlowError: (error: String, errorDesc: String?, e: Throwable?) -> Unit,
        onAuthFlowSuccess: (userAccount: UserAccount) -> Unit,
        loginServer: String? = null,
        /**
         * When non-null, used as the PKCE verifier instead of [codeVerifier], preventing a
         * concurrent [generateAuthorizationUrl] from overwriting the value before the IO
         * coroutine reads it.
         */
        codeVerifierOverride: String? = null,
        /**
         * When non-null, used for consumerKey and redirectUri instead of [oAuthConfig], for
         * the same reason as [codeVerifierOverride].
         */
        oAuthConfigOverride: OAuthConfig? = null,
        /**
         * When non-null, used as the DPoP key identifier instead of [pendingCredentialsIdentifier].
         */
        pendingCredentialsIdOverride: String? = null,
        /**
         * True when [pendingCredentialsIdOverride] was explicitly supplied by a browser attempt
         * (even if the value is null for a non-DPoP login). False for legacy / WebView callers
         * that do not supply the override at all.
         *
         * This flag distinguishes "browser attempt captured null" from "caller supplied nothing",
         * preventing [doCodeExchange] from falling back to the live [pendingCredentialsIdentifier]
         * and accidentally stealing a concurrent DPoP attempt's key.
         */
        pendingCredentialsIdOverrideSet: Boolean = false,
        /**
         * When non-null, used as the consumer key for token exchange and account creation.
         * Captures the resolved `LoginViewModel.consumerKey` at launch time (including the
         * deprecated `clientId` override) so changes after launch do not affect the exchange.
         */
        consumerKeyOverride: String? = null,
        tokenMigration: Boolean = false,
        /**
         * When non-null, used as the App Attestation transaction instead of the live
         * [appAttestationTransaction] field, preventing a concurrent [generateAuthorizationUrl]
         * from overwriting or clearing it before the IO coroutine reads it.
         * Null for legacy / WebView callers that read the live field as before.
         */
        appAttestationTransactionOverride: AppAttestationTransaction? = null,
        onAuthFlowFinished: (proceed: () -> Unit) -> Unit = { proceed -> proceed() },
    ) = CoroutineScope(IO).launch {
        doCodeExchange(code, onAuthFlowError, onAuthFlowSuccess, loginServer, codeVerifierOverride, oAuthConfigOverride, pendingCredentialsIdOverride, pendingCredentialsIdOverrideSet, consumerKeyOverride, tokenMigration, appAttestationTransactionOverride, onAuthFlowFinished)
    }

    /**
     * Called when the webview portion of the User Agent flow or the code exchange
     * portion of the Web Server is finished to create and the user.
     */
    internal suspend fun onAuthFlowComplete(
        tr: TokenEndpointResponse,
        onAuthFlowError: (error: String, errorDesc: String?, e: Throwable?) -> Unit,
        onAuthFlowSuccess: (userAccount: UserAccount) -> Unit,
        tokenMigration: Boolean = false,
        loginServer: String? = null,
        credentialsIdentifier: String? = null,
        /** When non-null, used for consumerKey and redirectUri instead of live [oAuthConfig]. */
        oAuthConfigOverride: OAuthConfig? = null,
        /** When non-null, overrides the computed consumer key (browser path: launch-time snapshot). */
        consumerKeyOverride: String? = null,
        onAuthFlowFinished: (proceed: () -> Unit) -> Unit = { proceed -> proceed() },
    ) {
        // Clear cookies after successful authentication to prevent automatic re-login if the user tries to add another user right away.
        if (SalesforceSDKManager.getInstance().clearCookiesAfterLogin) {
            clearCookies()
        }
        val effectiveConfig = oAuthConfigOverride ?: oAuthConfig
        @Suppress("DEPRECATION")
        val effectiveConsumerKey = consumerKeyOverride
            ?: if (clientId != bootConfig.remoteAccessConsumerKey) clientId
               else effectiveConfig.consumerKey
        onAuthFlowComplete(
            tokenResponse = tr,
            loginServer = loginServer ?: selectedServer.value ?: "",
            consumerKey = effectiveConsumerKey,
            redirectUri = effectiveConfig.redirectUri,
            onAuthFlowError = onAuthFlowError,
            onAuthFlowSuccess = onAuthFlowSuccess,
            buildAccountName = ::buildAccountName,
            tokenMigration = tokenMigration,
            credentialsIdentifier = credentialsIdentifier,
            onAuthFlowFinished = onAuthFlowFinished,
        )
    }

    /**
     * Resets all state related to Salesforce Identity API UI Bridge front door bridge URL log in to
     * its default inactive state.
     */
    internal fun resetFrontDoorBridgeUrl() {
        frontDoorBridgeUrl.postValue(null)
        frontdoorBridgeServer = null
        frontdoorBridgeCodeVerifier = null
        authorizationUsesWebServerFlow = null
    }

    /**
     * Returns a valid HTTPS server URL or null if the provided user input is
     * invalid.  This checks both Android's URI and Kotlin's HttpUrl for
     * validity.
     * @param url The user input URL to validate and return
     * @return The validated server URL or null if the provided URL wasn't a
     * valid URL
     */
    internal fun getValidServerUrl(url: String): String? {
        if (!url.contains(".")) return null
        if (url.substringAfterLast(".").isEmpty()) return null

        val result = when {
            URLUtil.isHttpsUrl(url) -> url
            URLUtil.isHttpUrl(url) -> url.replace("http://", "https://")
            else -> "https://$url".toHttpUrlOrNull()?.toString()
        }?.removeSuffix("/")

        return if (runCatching { URI(url) }.isSuccess) {
            result
        } else {
            null
        }
    }

    /**
     * Generates an OAuth authorization URL for token migration given a login
     * [server] and [migrationOAuthConfig].
     */
    internal fun generateMigrationAuthorizationPath(
        server: String,
        migrationOAuthConfig: OAuthConfig,
        sdkManager: SalesforceSDKManager = SalesforceSDKManager.getInstance(),
    ): String {
        // Set oAuthConfig so downstream migration steps (TokenMigrationClientManager's
        // callback URL match and doCodeExchange's consumerKey/redirectUri) use the
        // migration config rather than the default boot config.
        oAuthConfig = migrationOAuthConfig
        authorizationServer = server

        val codeVerifier = getRandom128ByteKey().also { codeVerifier = it }
        appAttestationTransaction = captureAppAttestationTransaction(sdkManager)
        authorizationUsesWebServerFlow = true
        val codeChallenge = getSHA256Hash(codeVerifier)

        val additionalParameters = mutableMapOf<String, String>()

        addDpopJktIfNeeded(server, sdkManager, additionalParameters)

        val authorizationUrl = OAuth2.getAuthorizationUrl(
            /* useWebServerAuthentication = */ true,
            sdkManager.useHybridAuthentication,
            URI(server),
            migrationOAuthConfig.consumerKey,
            migrationOAuthConfig.redirectUri,
            migrationOAuthConfig.scopes?.toTypedArray(),
            /* loginHint = */ null,
            authorizationDisplayType,
            codeChallenge,
            /* addlParams = */ additionalParameters,
        )

        // The per-call override, if any, only applies to this migration's /authorize call.
        // Reset it now so it never leaks into a later, unrelated login on this shared view model.
        dpopOverride = null

        return with(authorizationUrl) { "$path?$query" }
    }

    /**
     * OAuth authorization URLs and their matching token-exchange state.
     *
     * @property server The OAuth login server for these URLs and code exchange.
     * @property config The OAuth client configuration for these URLs.
     * @property codeVerifier The PKCE verifier for these URLs' code challenge.
     * @property attestationTransaction The App Attestation transaction.
     * @property usesWebServerFlow The OAuth flow selected for the WebView URL.
     * @property browserTabUrl The Web Server Flow URL for a custom tab.
     * @property webViewUrl The URL for the selected WebView OAuth flow.
     * @property attemptSnapshot The browser-attempt inputs that produced these URLs.
     */
    private class AuthorizationUrls(
        val server: String,
        val config: OAuthConfig,
        val codeVerifier: String,
        val attestationTransaction: AppAttestationTransaction,
        val usesWebServerFlow: Boolean,
        val browserTabUrl: String,
        val webViewUrl: String,
        val attemptSnapshot: LaunchAttemptSnapshot,
    )

    /**
     * Generates an OAuth authorization URL for the provided server.
     * @param server The login server URL
     * @param sdkManager The Salesforce SDK manager.  This parameter is intended
     * for testing purposes only. Defaults to the shared instance
     * @param coroutineContext The coroutine context.  This parameter is intended
     * for testing purposes only. Defaults to the IO dispatcher
     */
    internal suspend fun generateAuthorizationUrl(
        server: String,
        sdkManager: SalesforceSDKManager = SalesforceSDKManager.getInstance(),
        coroutineContext: CoroutineContext = IO,
    ) {
        // Show loading indicator.
        loading.value = true

        // Perform heavy work (config fetch, URL generation) on the IO dispatcher.
        val urls = withContext(coroutineContext) {
            val config = sdkManager.resolveOAuthConfigForLoginServer(server)
            val consumerKey = consumerKeyFor(config)

            val codeVerifier = getRandom128ByteKey()
            val attestationTransaction = captureAppAttestationTransaction(sdkManager)
            val webServerFlow = useWebServerFlow(sdkManager, attestationTransaction.enabled)
            val codeChallenge = getSHA256Hash(codeVerifier)

            // The credential ID the DPoP step used to derive dpop_jkt, returned (not re-read from the
            // shared slot, which an earlier login's completion can clear) so the snapshot's ID always
            // matches the thumbprint in this request's URL. Null when no dpop_jkt was added.
            // Request-local parameters: dpop_jkt is written into this copy, never into the shared
            // (host-visible) map, so an overlapping request cannot swap this URL's thumbprint.
            // dpop_jkt is SDK-owned; drop any stale value from the shared map as before.
            additionalParameters.remove("dpop_jkt")
            val requestParameters = HashMap(additionalParameters)
            val capturedPendingCredentialsId = addDpopJktIfNeeded(server, sdkManager, requestParameters)

            val webServerAuthorizationUrl = OAuth2.getAuthorizationUrl(
                /* useWebServerAuthentication = */ true,
                sdkManager.useHybridAuthentication,
                URI(server),
                consumerKey,
                config.redirectUri,
                config.scopes?.toTypedArray(),
                loginHint,
                authorizationDisplayType,
                codeChallenge,
                requestParameters
            )

            val browserTabUrlValue = webServerAuthorizationUrl.toString()

            val webViewUrlValue = if (webServerFlow) {
                browserTabUrlValue
            } else {
                val userAgentAuthorizationUrl = OAuth2.getAuthorizationUrl(
                    false,
                    sdkManager.useHybridAuthentication,
                    URI(server),
                    consumerKey,
                    config.redirectUri,
                    config.scopes?.toTypedArray(),
                    loginHint,
                    authorizationDisplayType,
                    codeChallenge,
                    requestParameters
                )
                userAgentAuthorizationUrl.toString()
            }

            // The Salesforce Welcome login hint is only used once.
            loginHint = null

            AuthorizationUrls(
                server, config, codeVerifier, attestationTransaction, webServerFlow,
                browserTabUrlValue, webViewUrlValue,
                LaunchAttemptSnapshot(
                    loginServerUrl = server,
                    oAuthConfig = config,
                    codeVerifier = codeVerifier,
                    pendingCredentialsId = capturedPendingCredentialsId,
                    resolvedConsumerKey = consumerKey,
                    appAttestationTransaction = attestationTransaction,
                ),
            )
        }

        val launchingCustomTab = (sdkManager.isBrowserLoginEnabled || singleServerCustomTabActivity)
                && !isUsingFrontDoorBridge

        // Publish matching token-exchange state before notifying URL observers.
        authorizationServer = urls.server
        oAuthConfig = urls.config
        codeVerifier = urls.codeVerifier
        appAttestationTransaction = urls.attestationTransaction
        authorizationUsesWebServerFlow = launchingCustomTab || urls.usesWebServerFlow
        if (!launchingCustomTab) onWebViewUrlReady?.invoke()
        pendingLaunchAttemptSnapshot = urls.attemptSnapshot  // stored for the admin launch path
        browserCustomTabUrl.value = urls.browserTabUrl

        // When a Custom Tab is the login surface the WebView is never used for login, so keep it blank.
        loginUrl.value = if (launchingCustomTab) ABOUT_BLANK else urls.webViewUrl

        // Launch the browser custom tab when applicable, passing the full attempt snapshot so the
        // Activity does not re-read any live ViewModel field for this URL's inputs.
        if (launchingCustomTab) {
            onBrowserCustomTabReady?.invoke(urls.browserTabUrl, urls.attemptSnapshot)
        }
    }

    @VisibleForTesting
    internal suspend fun doCodeExchange(
        code: String?,
        onAuthFlowError: (error: String, errorDesc: String?, e: Throwable?) -> Unit,
        onAuthFlowSuccess: (userAccount: UserAccount) -> Unit,
        loginServer: String? = null,
        /** See [onWebServerFlowComplete.codeVerifierOverride]. */
        codeVerifierOverride: String? = null,
        /** See [onWebServerFlowComplete.oAuthConfigOverride]. */
        oAuthConfigOverride: OAuthConfig? = null,
        /** See [onWebServerFlowComplete.pendingCredentialsIdOverride]. */
        pendingCredentialsIdOverride: String? = null,
        /** See [onWebServerFlowComplete.pendingCredentialsIdOverrideSet]. */
        pendingCredentialsIdOverrideSet: Boolean = false,
        /** See [onWebServerFlowComplete.consumerKeyOverride]. */
        consumerKeyOverride: String? = null,
        tokenMigration: Boolean = false,
        /** See [onWebServerFlowComplete.appAttestationTransactionOverride]. */
        appAttestationTransactionOverride: AppAttestationTransaction? = null,
        onAuthFlowFinished: (proceed: () -> Unit) -> Unit = { proceed -> proceed() },
    ) = withContext(IO) {
        runCatching {
            val server = when {
                loginServer != null -> loginServer
                isUsingFrontDoorBridge -> frontdoorBridgeServer
                else -> authorizationServer ?: selectedServer.value
            }
            // Use override values when present so a concurrent generateAuthorizationUrl cannot
            // overwrite ViewModel fields between the main-thread assignment and this IO read.
            val verifier = codeVerifierOverride
                ?: if (isUsingFrontDoorBridge) frontdoorBridgeCodeVerifier else codeVerifier
            val effectiveConfig = oAuthConfigOverride ?: oAuthConfig
            // Use the launch-time snapshot when available (browser path), falling back to
            // the live computation (WebView / legacy path). The snapshot captures the deprecated
            // clientId override at the moment the authorization URL was built so a later change
            // to the override does not affect this attempt's exchange or account creation.
            @Suppress("DEPRECATION")
            val effectiveConsumerKey = consumerKeyOverride
                ?: if (clientId != bootConfig.remoteAccessConsumerKey) clientId
                   else effectiveConfig.consumerKey

            // When the browser path sets pendingCredentialsIdOverrideSet=true, use the override
            // even if it is null (non-DPoP launch → generate a fresh UUID). This prevents
            // doCodeExchange from falling back to the live pendingCredentialsIdentifier, which
            // could belong to a concurrent DPoP attempt. Legacy / WebView callers leave
            // pendingCredentialsIdOverrideSet=false and continue to read-and-clear the ViewModel
            // value as before.
            val credentialsIdentifier = when {
                pendingCredentialsIdOverrideSet -> {
                    val id = pendingCredentialsIdOverride ?: java.util.UUID.randomUUID().toString()
                    // Clear the ViewModel slot only when the override is non-null AND the slot
                    // still holds that exact ID. Using compareAndSet makes the check-and-clear
                    // atomic, preventing an older completion from clearing a new ID published
                    // by a concurrent generateAuthorizationUrl after the read but before the write.
                    // When the override is null (non-DPoP launch) the slot belongs to a concurrent
                    // DPoP attempt and must never be touched.
                    if (pendingCredentialsIdOverride != null) {
                        // compareAndSet uses reference equality, but a bundle-restored String has the
                        // same value in a different instance. Read the live reference first, check
                        // by value (.equals), then CAS against the live reference so we atomically
                        // clear the slot if it still holds the same string we just used — whether
                        // that is the original instance or a restored one with equal content.
                        val liveRef = _pendingCredentialsIdentifier.get()
                        if (liveRef == pendingCredentialsIdOverride) {
                            _pendingCredentialsIdentifier.compareAndSet(liveRef, null)
                        }
                    }
                    id
                }
                else ->
                    // Use getAndSet for atomic read-and-clear on the legacy / WebView path.
                    _pendingCredentialsIdentifier.getAndSet(null)
                        ?: java.util.UUID.randomUUID().toString()
            }

            val attestationTransaction = if (appAttestationTransactionOverride != null) {
                // Browser path: use the snapshot value; do NOT touch the live field so a concurrent
                // generateAuthorizationUrl's transaction is not destroyed.
                // Apply the same front-door bridge exclusion as the WebView path: a bridge exchange
                // should never carry attestation, regardless of how the override was set.
                appAttestationTransactionOverride.takeUnless { isUsingFrontDoorBridge }
            } else {
                // WebView / migration path: read and clear the live field as before.
                appAttestationTransaction.takeUnless { isUsingFrontDoorBridge }
                    .also { appAttestationTransaction = null }
            }
            val tokenResponse = withAppAttestationTransaction(attestationTransaction) {
                exchangeCode(
                    HttpAccess.DEFAULT,
                    URI.create(server),
                    effectiveConsumerKey,
                    code,
                    verifier,
                    effectiveConfig.redirectUri,
                    SalesforceSDKManager.getInstance(),
                    credentialsIdentifier,
                )
            }
            // Pass the ORIGINAL oAuthConfigOverride (not effectiveConfig) so the WebView path
            // (oAuthConfigOverride == null) keeps using the consumerKey ViewModel property.
            onAuthFlowComplete(tokenResponse, onAuthFlowError, onAuthFlowSuccess, tokenMigration, server, credentialsIdentifier, oAuthConfigOverride = oAuthConfigOverride, consumerKeyOverride = consumerKeyOverride, onAuthFlowFinished)
        }.onFailure { throwable ->
            e(TAG, "Exception occurred while making token request", throwable)
            onAuthFlowError("Token Request Error", throwable.message, throwable)
        }
    }

    // region Salesforce Welcome Discovery

    /**
     * Determines if the provided pending login server URL is a switch from
     * Salesforce Welcome Discovery back to default log in.
     * @param pendingLoginServerUri The pending login server URL
     * @return Boolean true if the provided pending login server URL is a
     * switch from Salesforce Welcome Discovery back to the default log in,
     * false otherwise.
     */
    internal fun isSwitchFromSalesforceWelcomeDiscoveryToDefaultLogin(
        pendingLoginServerUri: Uri
    ): Boolean {
        val previousPendingLoginServerUri = previousPendingServer ?: return false
        return isSalesforceWelcomeDiscoveryUrlPath(previousPendingLoginServerUri.toUri()).and(!isSalesforceWelcomeDiscoveryUrlPath(pendingLoginServerUri))
    }

    // endregion

    /**
     * Adds `dpop_jkt` to [params] when DPoP is enabled.
     * welcome.salesforce.com/discovery is never passed here — discovery resolves a my-domain
     * server before /authorize is called.
     *
     * If [pendingCredentialsIdentifier] is already set (meaning dpop_jkt was already committed
     * for this login flow, e.g. via a pool-server redirect), the existing key pair is reused so
     * that the auth code's dpop_jkt binding and the token-exchange proof use the same key.
     * Only generates a new key pair when starting a fresh login flow.
     *
     * Whether DPoP is enabled is determined by [dpopOverride] when set (a per-call intent for
     * a pending token migration), falling back to [SalesforceSDKManager.useDPoP] otherwise —
     * the normal-login path never sets [dpopOverride], so its gating is unchanged.
     *
     * @return The credential ID whose key produced the `dpop_jkt` added to [params], or null when
     * no `dpop_jkt` was added. Callers must use this value rather than re-reading the shared
     * [pendingCredentialsIdentifier] slot, which an earlier login's completion can clear.
     */
    private fun addDpopJktIfNeeded(
        server: String,
        sdkManager: SalesforceSDKManager,
        params: MutableMap<String, String>,
    ): String? {
        // Welcome Discovery is a pre-authentication host, not a resource server — never attach
        // dpop_jkt there. Belt-and-suspenders guard: generateAuthorizationUrl is not called for
        // the discovery URL today (reloadWebView short-circuits it), but this prevents a stale
        // thumbprint from leaking if the call graph changes in the future.
        val dpopEnabled = dpopOverride ?: sdkManager.useDPoP
        if (!dpopEnabled || LoginServerManager.WELCOME_LOGIN_URL == server) {
            // Clear any stale dpop_jkt and its key from a previous server-picker entry.
            params.remove("dpop_jkt")
            pendingCredentialsIdentifier?.let {
                val alias = DPoPKeyManager.aliasForCredentialsIdentifier(it)
                if (!DPoPKeyManager.deleteKeyPair(alias)) {
                    w(TAG, "Failed to delete stale DPoP key pair")
                }
            }
            pendingCredentialsIdentifier = null
            return null
        }
        return runCatching {
            val credId = pendingCredentialsIdentifier
                ?: java.util.UUID.randomUUID().toString().also { pendingCredentialsIdentifier = it }
            val alias = DPoPKeyManager.aliasForCredentialsIdentifier(credId)
            val keyPair = DPoPKeyManager.generateOrLoadKeyPair(alias)
            val thumbprint = DPoPProofBuilder.jwkThumbprint(keyPair.public as ECPublicKey)
            params["dpop_jkt"] = thumbprint
            i(TAG, "DPoP binding at /authorize: scope=$credId jkt=$thumbprint")
            credId
        }.onFailure { t ->
            android.util.Log.w(TAG, "Failed to compute dpop_jkt for /authorize; proceeding without it", t)
        }.getOrNull()
    }

    companion object {

        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(
                modelClass: Class<T>,
                extras: CreationExtras,
            ): T {
                // Get the Application object from extras
                val application = checkNotNull(extras[APPLICATION_KEY])
                return LoginViewModel(BootConfig.getBootConfig(application.baseContext)) as T
            }
        }

        private const val TAG = "LoginViewModel"
    }

    /**
     * Models an additional bottom bar button the login view can display.
     * @param title The button's displayable title
     * @param onClick The button's on-click action
     */
    data class BottomBarButton(
        val title: String,
        val onClick: () -> Unit
    )

    /**
     * An observer used to set the web view's OAuth authorization URL from the
     * selected login server.
     * @param viewModel The login activity view model. This parameter is
     * intended for testing purposes only. Defaults to this inner class receiver
     * @param scope The Coroutine scope.  This parameter is intended for testing
     * purposes only. Defaults to the IO scope
     */
    @VisibleForTesting
    inner class LoginUrlSource(
        private val viewModel: LoginViewModel = this@LoginViewModel,
        private val scope: CoroutineScope = viewModelScope,
    ) : Observer<String?> {
        override fun onChanged(value: String?) {
            if (value == null) return

            // Ensure the server has a scheme so it parses as a hierarchical URI.
            val server = if (value.startsWith("http")) value else "https://$value"

            // Avoid unnecessary reloads when the server host hasn't changed.
            val newHost = server.toUri().host
            val currentHost = viewModel.loginUrl.value?.toUri()?.host
            if (newHost != null && newHost == currentHost) return

            scope.launch {
                viewModel.generateAuthorizationUrl(
                    server = server,
                    coroutineContext = viewModel.backgroundContext,
                )
            }
        }
    }

    /**
     * An observer used to set the pending login server from the login server
     * manager's selected login server.
     * @param viewModel The login activity view model. This parameter is
     * intended for testing purposes only. Defaults to this inner class receiver
     */
    @VisibleForTesting
    inner class PendingServerSource(
        private val viewModel: LoginViewModel = this@LoginViewModel,
    ) : Observer<LoginServer> {
        override fun onChanged(value: LoginServer) {
            val loginServer = value.url.trim()
            if (viewModel.pendingServer.value == loginServer) {
                viewModel.reloadWebView()
            } else {
                viewModel.pendingServer.value = loginServer
            }
        }
    }
}
