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

import android.R.anim.slide_in_left
import android.R.anim.slide_out_right
import android.annotation.SuppressLint
import android.app.Activity.RESULT_CANCELED
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
import android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
import android.graphics.BitmapFactory.decodeResource
import android.net.Uri
import android.os.Bundle
import android.widget.Toast.LENGTH_LONG
import android.widget.Toast.makeText
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.VisibleForTesting
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsIntent.OPEN_IN_BROWSER_STATE_OFF
import androidx.browser.customtabs.ExperimentalInitialNavigationCanLeaveBrowser
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.net.toUri
import com.salesforce.androidsdk.R.drawable.sf__action_back
import com.salesforce.androidsdk.R.string.sf__advanced_auth_manifest_error_message
import com.salesforce.androidsdk.R.string.sf__advanced_auth_manifest_error_title
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.config.OAuthConfig
import com.salesforce.androidsdk.ui.LoginActivity
import com.salesforce.androidsdk.ui.LoginActivity.Companion.AUTH_TRIGGER_FORCE_ADVANCED_AUTH
import com.salesforce.androidsdk.ui.LoginActivity.Companion.AUTH_TRIGGER_LOGIN_FOR_ADMIN
import com.salesforce.androidsdk.ui.LoginActivity.Companion.AUTH_TRIGGER_ORG_CONFIG
import com.salesforce.androidsdk.ui.LoginActivity.Companion.LOGIN_BACKGROUND_COLOR
import com.salesforce.androidsdk.ui.LoginActivity.Companion.customTabToolbarColor
import com.salesforce.androidsdk.util.SalesforceSDKLogger.e
import com.salesforce.androidsdk.util.SalesforceSDKLogger.w
import com.salesforce.androidsdk.util.UriFragmentParser

/**
 * Context captured at the start of a browser authentication attempt — snapshotted
 * from [com.salesforce.androidsdk.ui.LoginViewModel] when [BrowserAuthenticationManager.launch]
 * is called so that redirect handling always uses the correct OAuth configuration and
 * PKCE verifier even if the view model has advanced (e.g. a concurrent server-picker
 * interaction).
 *
 * [isAdminLogin] is true for a "Login for Admin" Custom Tab attempt and governs
 * [AUTH_TRIGGER_LOGIN_FOR_ADMIN] selection and no-op cancellation behaviour.
 */
internal data class BrowserAttemptContext(
    val oAuthConfig: OAuthConfig,
    val codeVerifier: String,
    val isAdminLogin: Boolean,
    /** The login-server URL that produced the authorization URL, used as the token endpoint. */
    val loginServerUrl: String,
    /**
     * The [LoginViewModel.pendingCredentialsIdentifier] active at launch time. For DPoP logins
     * this is the key-alias that bound `dpop_jkt` in the authorization request; it must be
     * passed unchanged to [LoginViewModel.doCodeExchange] so the proof uses the correct key.
     * Null for non-DPoP logins.
     */
    val pendingCredentialsId: String?,
    /**
     * The resolved consumer key at launch time — the value of `LoginViewModel.consumerKey`
     * which honours the deprecated `clientId` override. Captured once so the exchange and
     * account creation always use the key that was bound to the authorization URL.
     */
    val resolvedConsumerKey: String,
    /**
     * Whether App Attestation was enabled when the authorization URL was generated.
     * Sourced from [LoginViewModel.LaunchAttemptSnapshot.appAttestationTransaction.enabled]
     * at launch time and persisted across Activity recreation so the exchange always uses
     * the transaction setting that matched the authorization request, not the live ViewModel
     * field which a concurrent [LoginViewModel.generateAuthorizationUrl] may have overwritten.
     */
    val appAttestationEnabled: Boolean,
)

/**
 * Owns the Custom Tab (Advanced Authentication / browser login) lifecycle for
 * [LoginActivity] in MSDK 14.1, and is the basis for the public
 * BrowserAuthenticationManager that ships in MSDK 15.0.
 *
 * Responsibilities:
 * - Building and launching the [CustomTabsIntent] for regular and Login-for-Admin flows.
 * - Snapshotting the OAuth config and PKCE verifier at launch time.
 * - Running the redirect / dismissal race state machine ([handleActivityResult],
 *   [handleRedirectIntent], [resolvePendingCancellation]).
 * - Parsing the OAuth redirect URI and delivering results via [onCompleted].
 * - Firing [onCancelled] after the race resolves with no redirect.
 * - Persisting all attempt state across Activity recreation ([saveState]/[restoreState]).
 *
 * [LoginActivity] retains the [ActivityResultLauncher] registrations and all public /
 * protected callbacks ([onAuthFlowSuccess], [onAuthFlowError], [onAuthFlowCancelled]).
 */
internal class BrowserAuthenticationManager(private val context: Context) {

    // region Completion flags (read by LoginActivity for telemetry)

    /**
     * True when the most recently completed attempt used the browser Custom Tab.
     * Reset by [resetCompletionFlags] after [LoginActivity.onAuthFlowSuccess] reads it,
     * and by the WebView path in [LoginActivity.AuthWebViewClient].
     */
    var isCompletedViaBrowserTab: Boolean = false
        internal set

    /**
     * True when the most recently completed attempt used the Login-for-Admin Custom Tab.
     * Reset together with [isCompletedViaBrowserTab] by [resetCompletionFlags].
     */
    var isCompletedViaAdminTab: Boolean = false
        internal set

    /**
     * Clears [isCompletedViaBrowserTab] and [isCompletedViaAdminTab].
     * Called from [LoginActivity.onAuthFlowSuccess] after the flags are read for
     * telemetry, and from the WebView path after a non-browser login completes.
     */
    fun resetCompletionFlags() {
        isCompletedViaBrowserTab = false
        isCompletedViaAdminTab = false
    }

    // endregion

    // region Callbacks (re-armed by LoginActivity.onCreate after restoreState)

    /**
     * Delivers the redirect result with the attempt context.  Exactly one of [code]
     * and [error] is non-null.  Set by [launch] and re-armed by [LoginActivity] after
     * [restoreState] so Activity recreation does not leave an in-flight attempt without
     * a delivery channel.
     */
    var onCompleted: ((code: String?, error: String?, errorDesc: String?, attempt: BrowserAttemptContext) -> Unit)? = null

    /**
     * Fired when the Custom Tab is dismissed with no redirect.  Set by [launch] and
     * re-armed by [LoginActivity] after [restoreState].
     */
    var onCancelled: (() -> Unit)? = null

    // endregion

    // region Attempt context (snapshot at launch; persisted across Activity recreation)

    /**
     * Single immutable snapshot of the attempt that is in progress. Written atomically
     * at the end of a successful [launch] call so that a concurrent [launch] (e.g. the user
     * picks a different server while a tab is open) cannot partially overwrite the previous
     * attempt's context. [handleRedirectIntent] reads this reference once; it always sees
     * either the complete old context or the complete new one, never a mix.
     *
     * Accessed from production code ([LoginActivity.onNewIntent]) so @VisibleForTesting is
     * intentionally omitted; `internal` provides test accessibility.
     */
    internal var pendingAttemptContext: BrowserAttemptContext? = null

    // endregion

    // region State machine

    @VisibleForTesting
    internal var resultHandled: Boolean = false

    @VisibleForTesting
    internal var pendingCancellation: Boolean = false

    // endregion

    // region Public API

    /**
     * Launches a Custom Tab for the OAuth authorization [url].
     *
     * Snapshots [oAuthConfig] and [codeVerifier] from the caller's current view model state.
     * Resets the state machine for a fresh attempt.  Also sets [onCompleted] and [onCancelled]
     * so they are always current; [LoginActivity] additionally re-arms them in [restoreState]
     * independently to handle Activity recreation.
     *
     * @param url              Web Server Flow OAuth authorization URL.
     * @param launcher         [ActivityResultLauncher] from LoginActivity (regular or admin).
     * @param oAuthConfig      Snapshot of LoginViewModel.oAuthConfig.
     * @param codeVerifier     Snapshot of LoginViewModel.codeVerifier.
     * @param isAdminLogin     True for a Login-for-Admin attempt.
     * @param sharedBrowserSession True when [LoginActivity.sharedBrowserSession] is set;
     *                         omits the `prompt=login` parameter.
     * @param onCompleted      Callback with parsed redirect result + attempt context.
     * @param onCancelled      Callback when the tab is dismissed without a redirect.
     * @param onLaunchFailed   Callback when [launcher] throws (e.g. no browser installed).
     *                         Distinct from [onCancelled]: failure is not a user action and should
     *                         restore the login UI without notifying [onAuthFlowCancelled].
     * @param loginServerUrl   The login-server URL that produced [url]; bound into the token
     *                         exchange so a concurrent server-picker change cannot redirect
     *                         the code to the wrong endpoint.
     * @param pendingCredentialsId The [LoginViewModel.pendingCredentialsIdentifier] at launch
     *                         time, bound to the DPoP key used in the authorization request.
     *                         Null for non-DPoP logins.
     * @param resolvedConsumerKey The resolved consumer key at launch time (`LoginViewModel.consumerKey`),
     *                         capturing the deprecated `clientId` override at the moment the
     *                         authorization URL was built so exchange and account creation use
     *                         the same client ID even if the override changes later.
     * @param appAttestationEnabled Whether App Attestation was enabled when the authorization
     *                         URL was generated. Sourced from
     *                         [LoginViewModel.LaunchAttemptSnapshot.appAttestationTransaction.enabled]
     *                         at launch time; persisted in [BrowserAttemptContext] so the
     *                         exchange always uses the setting that matched the authorization
     *                         request. Defaults to false when no snapshot context is supplied.
     * @param sdkManager       Defaults to [SalesforceSDKManager.getInstance]; override in tests.
     * @param callbackSchemeRegistered Override for testing; defaults to [isCallbackSchemeRegistered].
     */
    @SuppressLint("ExperimentalApi", "ExperimentalInitialNavigationCanLeaveBrowser")
    fun launch(
        url: String,
        launcher: ActivityResultLauncher<Intent>,
        oAuthConfig: OAuthConfig,
        codeVerifier: String,
        isAdminLogin: Boolean,
        sharedBrowserSession: Boolean,
        onCompleted: (code: String?, error: String?, errorDesc: String?, attempt: BrowserAttemptContext) -> Unit,
        onCancelled: () -> Unit,
        onLaunchFailed: (() -> Unit)? = null,
        loginServerUrl: String = "",
        pendingCredentialsId: String? = null,
        resolvedConsumerKey: String = "",
        appAttestationEnabled: Boolean = false,
        topBarColor: Color? = null,
        sdkManager: SalesforceSDKManager = SalesforceSDKManager.getInstance(),
        callbackSchemeRegistered: (String) -> Boolean = ::isCallbackSchemeRegistered,
    ) {
        // Store callbacks first so they are available for onLaunchFailed even on early exit.
        this.onCompleted = onCompleted
        this.onCancelled = onCancelled

        // Validate the redirect URI scheme BEFORE committing to this attempt. If we mutated
        // the attempt context first, a validation failure would overwrite a live in-flight
        // attempt's context, causing that attempt's subsequent redirect to be delivered with
        // the wrong verifier, server, or credentials ID.
        if (!callbackSchemeRegistered(oAuthConfig.redirectUri)) {
            val scheme = oAuthConfig.redirectUri.toUri().scheme?.lowercase()
                ?: oAuthConfig.redirectUri
            e(TAG, "Advanced auth misconfiguration: redirect URI scheme '$scheme' has no " +
                    "matching intent-filter in this app's AndroidManifest.xml. " +
                    "Add an intent-filter with scheme '$scheme' to LoginActivity.")
            if (context.applicationInfo.flags and FLAG_DEBUGGABLE != 0) {
                runCatching {
                    AlertDialog.Builder(context)
                        .setTitle(sf__advanced_auth_manifest_error_title)
                        .setMessage(context.getString(sf__advanced_auth_manifest_error_message, scheme))
                        .setPositiveButton(android.R.string.ok) { _, _ -> }
                        .show()
                }.onFailure { t ->
                    // Context may not be an Activity (e.g. application context in tests).
                    w(TAG, "Could not show redirect scheme misconfiguration dialog: ${t.message}")
                }
            }
            return
        }

        // Scheme check passed — now commit to this attempt. The entire context is written as
        // a single reference so a concurrent launch() cannot partially overwrite it: a racing
        // handleRedirectIntent always sees either the complete old context or the complete new
        // one, never an interleaved mix of fields from both attempts.
        pendingAttemptContext = BrowserAttemptContext(
            oAuthConfig = oAuthConfig,
            codeVerifier = codeVerifier,
            isAdminLogin = isAdminLogin,
            loginServerUrl = loginServerUrl,
            pendingCredentialsId = pendingCredentialsId,
            resolvedConsumerKey = resolvedConsumerKey,
            appAttestationEnabled = appAttestationEnabled,
        )
        // Mark browser-based; clear admin flag for non-admin so a previous admin completion
        // does not bleed into this one.
        isCompletedViaBrowserTab = true
        isCompletedViaAdminTab = isAdminLogin
        // Reset state machine for a fresh attempt.
        resultHandled = false
        pendingCancellation = false

        val customTabBrowser = sdkManager.customTabBrowser
        val customTabBrowserExists = doesBrowserExist(customTabBrowser)
        val customTabsIntent = CustomTabsIntent.Builder().apply {
            setStartAnimations(context, slide_in_left, slide_out_right)
            setExitAnimations(context, slide_in_left, slide_out_right)
            setCloseButtonIcon(decodeResource(context.resources, sf__action_back))
            setShareState(CustomTabsIntent.SHARE_STATE_OFF)
            setDefaultColorSchemeParams(
                CustomTabColorSchemeParams.Builder()
                    .setToolbarColor(customTabToolbarColor(topBarColor).toArgb())
                    .build()
            )
            setBookmarksButtonEnabled(false)
            setInitialNavigationAllowedToLeaveBrowser(false)
            setDownloadButtonEnabled(false)
            setOpenInBrowserButtonState(OPEN_IN_BROWSER_STATE_OFF)
            setInstantAppsEnabled(false)
            setBackgroundInteractionEnabled(false)
            configureEphemeralBrowsing(
                enabled = sdkManager.useEphemeralSessionForAdvancedAuth,
                requestedBrowser = customTabBrowser.takeIf { customTabBrowserExists },
            )
        }.build()

        if (customTabBrowserExists) {
            customTabsIntent.intent.setPackage(customTabBrowser)
        }

        val urlString = buildAuthorizeUrl(url, isAdminLogin, sharedBrowserSession, sdkManager)

        runCatching {
            customTabsIntent.intent.setData(urlString.toUri())
            launcher.launch(customTabsIntent.intent)
        }.onFailure { throwable ->
            e(TAG, "Unable to launch Advanced Authentication, Chrome browser not installed.", throwable)
            makeText(context, "To log in, install Chrome.", LENGTH_LONG).show()
            // A launch failure is not a user-driven cancellation: use the dedicated recovery
            // callback so callers can clearWebView() without also invoking onAuthFlowCancelled.
            onLaunchFailed?.invoke()
        }
    }

    /**
     * Called from [LoginActivity.CustomTabActivityResult] when [resultCode] == RESULT_CANCELED.
     * Pass [isAdmin] = true for the Login-for-Admin launcher; that cancellation is a no-op.
     */
    fun handleActivityResult(resultCode: Int, isAdmin: Boolean = false) {
        if (isAdmin) return // Admin-tab cancel preserves the WebView login page; no state change.
        if (resultCode == RESULT_CANCELED && !resultHandled) {
            pendingCancellation = true
        }
    }

    /**
     * Called from [LoginActivity.onNewIntent] after [LoginActivity.isCustomTabAuthFinishedCallback]
     * confirms the intent carries data.  Validates the URI against the snapshotted
     * [OAuthConfig.redirectUri], parses the OAuth params, and fires [onCompleted].
     *
     * @return true if the redirect was consumed, false if the URI does not match the
     *         active attempt's redirect URI (or no attempt is in progress).
     */
    fun handleRedirectIntent(intent: Intent): Boolean {
        val data = intent.data ?: return false
        // Snap the reference once so both the URI check and the callback use the same
        // attempt context even if a concurrent launch() fires between the two reads.
        val attempt = pendingAttemptContext ?: return false

        val formattedUrl = data.toString().replace("///", "/").lowercase()
        val callbackUrl = attempt.oAuthConfig.redirectUri.replace("///", "/").lowercase()
        if (!formattedUrl.startsWith(callbackUrl)) return false

        resultHandled = true
        pendingCancellation = false

        val params = UriFragmentParser.parse(data)
        val error = params["error"]
        onCompleted?.invoke(params["code"], error, params["error_description"], attempt)
        return true
    }

    /**
     * Called from [LoginActivity.onResume].  Fires [onCancelled] when the Custom Tab
     * was dismissed without a redirect arriving, unless the Activity is finishing/destroyed
     * or the redirect already arrived.
     */
    fun resolvePendingCancellation(isFinishing: Boolean, isDestroyed: Boolean) {
        if (!pendingCancellation) return
        pendingCancellation = false
        if (resultHandled || isFinishing || isDestroyed) return
        resultHandled = true
        onCancelled?.invoke()
    }

    /**
     * Saves all attempt state required to survive Activity recreation, including
     * the snapshotted [OAuthConfig] and [codeVerifier] so that [handleRedirectIntent]
     * can validate and complete an in-flight attempt after process restoration without
     * needing a fresh [launch] call.
     */
    fun saveState(outState: Bundle) {
        outState.putBoolean(KEY_RESULT_HANDLED, resultHandled)
        outState.putBoolean(KEY_PENDING_CANCELLATION, pendingCancellation)
        outState.putBoolean(KEY_COMPLETED_VIA_BROWSER_TAB, isCompletedViaBrowserTab)
        outState.putBoolean(KEY_COMPLETED_VIA_ADMIN_TAB, isCompletedViaAdminTab)
        // Persist the full attempt context so Activity recreation can complete an in-flight attempt.
        pendingAttemptContext?.let { ctx ->
            outState.putBoolean(KEY_IS_ADMIN_LOGIN, ctx.isAdminLogin)
            outState.putString(KEY_CODE_VERIFIER, ctx.codeVerifier)
            outState.putParcelable(KEY_OAUTH_CONFIG, ctx.oAuthConfig)
            outState.putString(KEY_LOGIN_SERVER_URL, ctx.loginServerUrl)
            outState.putString(KEY_PENDING_CREDENTIALS_ID, ctx.pendingCredentialsId)
            outState.putString(KEY_RESOLVED_CONSUMER_KEY, ctx.resolvedConsumerKey)
            outState.putBoolean(KEY_APP_ATTESTATION_ENABLED, ctx.appAttestationEnabled)
        }
    }

    /**
     * Restores state saved by [saveState].  After this call [handleRedirectIntent] can
     * validate redirects and produce a complete [BrowserAttemptContext] without a new
     * [launch] call.  Callers must re-arm [onCompleted] and [onCancelled] separately.
     */
    fun restoreState(savedState: Bundle?) {
        if (savedState == null) return
        resultHandled = savedState.getBoolean(KEY_RESULT_HANDLED, false)
        pendingCancellation = savedState.getBoolean(KEY_PENDING_CANCELLATION, false)
        isCompletedViaBrowserTab = savedState.getBoolean(KEY_COMPLETED_VIA_BROWSER_TAB, false)
        isCompletedViaAdminTab = savedState.getBoolean(KEY_COMPLETED_VIA_ADMIN_TAB, false)
        // Restore the full attempt context as a single immutable object (same as launch() sets it).
        @Suppress("DEPRECATION") // getParcelable(key, Class) requires API 33; min is 31.
        val restoredConfig: OAuthConfig? = savedState.getParcelable(KEY_OAUTH_CONFIG)
        if (restoredConfig != null) {
            val restoredConsumerKey = savedState.getString(KEY_RESOLVED_CONSUMER_KEY, "")
                .ifEmpty { restoredConfig.consumerKey }  // back-compat: older bundles lacked this key
            pendingAttemptContext = BrowserAttemptContext(
                oAuthConfig = restoredConfig,
                codeVerifier = savedState.getString(KEY_CODE_VERIFIER) ?: "",
                isAdminLogin = savedState.getBoolean(KEY_IS_ADMIN_LOGIN, false),
                loginServerUrl = savedState.getString(KEY_LOGIN_SERVER_URL, ""),
                pendingCredentialsId = savedState.getString(KEY_PENDING_CREDENTIALS_ID),
                resolvedConsumerKey = restoredConsumerKey,
                appAttestationEnabled = savedState.getBoolean(KEY_APP_ATTESTATION_ENABLED, false),
            )
        }
    }

    // endregion

    // region Helpers (private / internal for testing)

    /**
     * Appends `sdkInfo`, `auth_trigger`, and optionally `prompt=login` to the base
     * authorization URL for the Custom Tab path.
     */
    @VisibleForTesting
    @Suppress("DEPRECATION") // forceAdvancedAuthentication deprecated for removal in 15.0.
    internal fun buildAuthorizeUrl(
        loginUrl: String,
        isAdminLogin: Boolean,
        sharedBrowserSession: Boolean,
        sdkManager: SalesforceSDKManager = SalesforceSDKManager.getInstance(),
    ): String {
        val authTrigger = when {
            isAdminLogin -> AUTH_TRIGGER_LOGIN_FOR_ADMIN
            sdkManager.forceAdvancedAuthentication -> AUTH_TRIGGER_FORCE_ADVANCED_AUTH
            else -> AUTH_TRIGGER_ORG_CONFIG
        }
        val sdkInfo = Uri.encode(sdkManager.getUserAgent(""))
        val urlWithSdkInfo = "$loginUrl&sdkInfo=$sdkInfo&auth_trigger=$authTrigger"
        return if (sharedBrowserSession) urlWithSdkInfo else urlWithSdkInfo + PROMPT_LOGIN
    }

    /**
     * Returns true if the app's manifest contains an intent-filter handling [redirectUri].
     * URI schemes are case-insensitive; Android delivers the redirect with a lowercase
     * scheme, but intent-filter matching is case-sensitive, so the scheme is lowercased
     * before probing. (Carries forward the PR #3086 fix.)
     */
    @VisibleForTesting
    @Suppress("DEPRECATION") // queryIntentActivities(Intent, Int) deprecated at API 33.
    @SuppressLint("QueryPermissionsNeeded") // The manifest already declares <queries> for the browser package.
    internal fun isCallbackSchemeRegistered(redirectUri: String): Boolean {
        val uri = redirectUri.toUri()
        val probeUri = uri.buildUpon().scheme(uri.scheme?.lowercase()).build()
        val probeIntent = Intent(Intent.ACTION_VIEW, probeUri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            setPackage(context.packageName)
        }
        return context.packageManager
            ?.queryIntentActivities(probeIntent, MATCH_DEFAULT_ONLY)
            .isNullOrEmpty()
            .not()
    }

    @VisibleForTesting
    internal fun CustomTabsIntent.Builder.configureEphemeralBrowsing(
        enabled: Boolean,
        requestedBrowser: String?,
        isSupported: (Context, String) -> Boolean = CustomTabsClient::isEphemeralBrowsingSupported,
    ) {
        if (!enabled) return
        val provider = requestedBrowser ?: CustomTabsClient.getPackageName(context, null)
        if (provider != null && !isSupported(context, provider)) {
            w(TAG, "Ephemeral browsing was requested, but Custom Tabs provider '$provider' does " +
                    "not advertise support. The browser may use a regular session.")
        }
        setEphemeralBrowsingEnabled(true)
    }

    @SuppressLint("QueryPermissionsNeeded") // The manifest already declares <queries> for the browser package.
    private fun doesBrowserExist(customTabBrowser: String?) =
        when (customTabBrowser) {
            null -> false
            else -> runCatching {
                context.packageManager?.getApplicationInfo(customTabBrowser, 0) != null
            }.onFailure { throwable ->
                w(TAG, "$customTabBrowser does not exist on this device", throwable)
            }.getOrDefault(false)
        }

    // endregion

    companion object {
        private const val TAG = "BrowserAuthenticationManager"
        private const val PROMPT_LOGIN = "&prompt=login"

        // Bundle keys — prefixed to avoid collision with LoginActivity's existing keys.
        private const val KEY_RESULT_HANDLED = "bam_result_handled"
        private const val KEY_PENDING_CANCELLATION = "bam_pending_cancellation"
        private const val KEY_IS_ADMIN_LOGIN = "bam_is_admin_login"
        private const val KEY_COMPLETED_VIA_BROWSER_TAB = "bam_completed_via_browser_tab"
        private const val KEY_COMPLETED_VIA_ADMIN_TAB = "bam_completed_via_admin_tab"
        private const val KEY_CODE_VERIFIER = "bam_code_verifier"
        private const val KEY_OAUTH_CONFIG = "bam_oauth_config"
        private const val KEY_LOGIN_SERVER_URL = "bam_login_server_url"
        private const val KEY_PENDING_CREDENTIALS_ID = "bam_pending_credentials_id"
        private const val KEY_RESOLVED_CONSUMER_KEY = "bam_resolved_consumer_key"
        private const val KEY_APP_ATTESTATION_ENABLED = "bam_app_attestation_enabled"
    }
}
