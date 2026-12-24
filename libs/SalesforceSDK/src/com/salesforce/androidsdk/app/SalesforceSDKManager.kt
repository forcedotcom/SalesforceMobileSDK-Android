/*
 * Copyright (c) 2014-present, salesforce.com, inc.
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
@file:Suppress("DEPRECATION") // Imports and uses the deprecated IDPManager/SPManager types and IDP login flow APIs until they are removed in 15.0.

package com.salesforce.androidsdk.app

import android.accounts.Account
import android.accounts.AccountManager
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_ACTIVITY_NEW_TASK
import android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
import android.content.IntentFilter
import android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
import android.content.res.Configuration.UI_MODE_NIGHT_MASK
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import android.os.Build.MODEL
import android.os.Build.VERSION.RELEASE
import android.os.Build.VERSION.SECURITY_PATCH
import android.os.Bundle
import android.os.Handler
import android.os.Looper.getMainLooper
import android.provider.Settings.Secure.ANDROID_ID
import android.provider.Settings.Secure.getString
import android.text.TextUtils.isEmpty
import android.text.TextUtils.join
import android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
import android.webkit.CookieManager
import android.webkit.URLUtil.isHttpsUrl
import android.widget.Toast
import androidx.annotation.CallSuper
import androidx.annotation.RestrictTo
import androidx.annotation.VisibleForTesting
import androidx.annotation.VisibleForTesting.Companion.PRIVATE
import androidx.annotation.VisibleForTesting.Companion.PROTECTED
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.core.content.ContextCompat.RECEIVER_EXPORTED
import androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
import androidx.core.content.ContextCompat.registerReceiver
import androidx.core.net.toUri
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.window.core.layout.WindowHeightSizeClass
import androidx.window.core.layout.WindowSizeClass
import androidx.window.core.layout.WindowWidthSizeClass
import androidx.window.layout.WindowMetricsCalculator
import com.salesforce.androidsdk.R.string.account_type
import com.salesforce.androidsdk.R.string.sf__dev_support_title
import com.salesforce.androidsdk.R.style.SalesforceSDK_AlertDialog
import com.salesforce.androidsdk.R.style.SalesforceSDK_AlertDialog_Dark
import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.accounts.UserAccountBuilder
import com.salesforce.androidsdk.accounts.UserAccountManager
import com.salesforce.androidsdk.accounts.UserAccountManager.USER_SWITCH_TYPE_LOGOUT
import com.salesforce.androidsdk.analytics.AnalyticsPublishingWorker.Companion.enqueueAnalyticsPublishWorkRequest
import com.salesforce.androidsdk.analytics.SalesforceAnalyticsManager
import com.salesforce.androidsdk.analytics.SalesforceAnalyticsManager.SalesforceAnalyticsPublishingType.PublishOnAppBackground
import com.salesforce.androidsdk.analytics.security.Encryptor
import com.salesforce.androidsdk.app.Features.FEATURE_APP_IS_IDP
import com.salesforce.androidsdk.app.Features.FEATURE_APP_IS_SP
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_NATIVE
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_USER_AGENT_HYBRID
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID
import com.salesforce.androidsdk.app.Features.FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID
import com.salesforce.androidsdk.app.Features.FEATURE_BROWSER_LOGIN
import com.salesforce.androidsdk.app.Features.FEATURE_NATIVE_LOGIN
import com.salesforce.androidsdk.app.SalesforceSDKManager.Theme.DARK
import com.salesforce.androidsdk.app.SalesforceSDKManager.Theme.SYSTEM_DEFAULT
import com.salesforce.androidsdk.auth.AppAttestationClient
import com.salesforce.androidsdk.auth.AppAttestationInitialization
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_BEACON_CHILD_CONSUMER_KEY
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_BEACON_CHILD_CONSUMER_SECRET
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_CONTENT_SID
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_COOKIE_CLIENT_SRC
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_COOKIE_SID_CLIENT
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_CREDENTIALS_IDENTIFIER
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_CSRF_TOKEN
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_LIGHTNING_SID
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_ORG_ID
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_PARENT_SID
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_SID_COOKIE_NAME
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_USER_ID
import com.salesforce.androidsdk.auth.AuthenticatorService.KEY_VF_SID
import com.salesforce.androidsdk.auth.HttpAccess
import com.salesforce.androidsdk.auth.HttpAccess.DEFAULT
import com.salesforce.androidsdk.auth.NativeLoginManager
import com.salesforce.androidsdk.auth.OAuth2.LogoutReason
import com.salesforce.androidsdk.auth.OAuth2.LogoutReason.CORRUPT_STATE_MSDK
import com.salesforce.androidsdk.auth.OAuth2.LogoutReason.UNKNOWN
import com.salesforce.androidsdk.auth.OAuth2.revokeRefreshToken
import com.salesforce.androidsdk.auth.RemoteAccessConsumerKeyProvider
import com.salesforce.androidsdk.auth.dpop.DPoPKeyManager
import com.salesforce.androidsdk.auth.dpop.DPoPNonceCache
import com.salesforce.androidsdk.auth.idp.interfaces.IDPManager
import com.salesforce.androidsdk.auth.idp.interfaces.SPManager
import com.salesforce.androidsdk.config.AdminPermsManager
import com.salesforce.androidsdk.config.AdminSettingsManager
import com.salesforce.androidsdk.config.BootConfig.getBootConfig
import com.salesforce.androidsdk.config.LoginServerManager
import com.salesforce.androidsdk.config.LoginServerManager.WELCOME_LOGIN_URL
import com.salesforce.androidsdk.config.OAuthConfig
import com.salesforce.androidsdk.config.RuntimeConfig.ConfigKey.IDPAppPackageName
import com.salesforce.androidsdk.config.RuntimeConfig.getRuntimeConfig
import com.salesforce.androidsdk.developer.support.DevSupportInfo
import com.salesforce.androidsdk.developer.support.notifications.local.ShowDeveloperSupportNotifier.Companion.BROADCAST_INTENT_ACTION_SHOW_DEVELOPER_SUPPORT
import com.salesforce.androidsdk.developer.support.notifications.local.ShowDeveloperSupportNotifier.Companion.hideDeveloperSupportNotification
import com.salesforce.androidsdk.developer.support.notifications.local.ShowDeveloperSupportNotifier.Companion.showDeveloperSupportNotification
import com.salesforce.androidsdk.push.PushMessaging
import com.salesforce.androidsdk.push.PushMessaging.getNotificationsTypes
import com.salesforce.androidsdk.push.PushMessaging.isRegistered
import com.salesforce.androidsdk.push.PushMessaging.register
import com.salesforce.androidsdk.push.PushNotificationInterface
import com.salesforce.androidsdk.push.PushService
import com.salesforce.androidsdk.push.PushService.Companion.pushNotificationsRegistrationType
import com.salesforce.androidsdk.push.PushService.PushNotificationReRegistrationType.ReRegistrationOnAppForeground
import com.salesforce.androidsdk.rest.ClientManager
import com.salesforce.androidsdk.rest.NotificationsActionsResponseBody
import com.salesforce.androidsdk.rest.NotificationsApiClient
import com.salesforce.androidsdk.rest.RestClient
import com.salesforce.androidsdk.rest.clearRefreshStateForUser
import com.salesforce.androidsdk.rest.peekRestClientWithResolvedUser
import com.salesforce.androidsdk.security.BiometricAuthenticationManager
import com.salesforce.androidsdk.security.SalesforceKeyGenerator
import com.salesforce.androidsdk.security.SalesforceKeyGenerator.getEncryptionKey
import com.salesforce.androidsdk.security.ScreenLockManager
import com.salesforce.androidsdk.ui.AccountSwitcherActivity
import com.salesforce.androidsdk.ui.AuthenticationMode
import com.salesforce.androidsdk.ui.DebugNativeLoginActivity
import com.salesforce.androidsdk.ui.DevInfoActivity
import com.salesforce.androidsdk.ui.LoginActivity
import com.salesforce.androidsdk.ui.LoginOptionsActivity
import com.salesforce.androidsdk.ui.LoginViewModel
import com.salesforce.androidsdk.ui.NativeLoginDebugConfig
import com.salesforce.androidsdk.ui.NativeLoginDebugSettings
import com.salesforce.androidsdk.ui.theme.sfDarkColors
import com.salesforce.androidsdk.ui.theme.sfLightColors
import com.salesforce.androidsdk.util.AuthConfigUtil.getMyDomainAuthConfig
import com.salesforce.androidsdk.util.EventsObservable
import com.salesforce.androidsdk.util.EventsObservable.EventType.AppCreateComplete
import com.salesforce.androidsdk.util.EventsObservable.EventType.LogoutComplete
import com.salesforce.androidsdk.util.SalesforceSDKLogger.e
import com.salesforce.androidsdk.util.SalesforceSDKLogger.w
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers.Default
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.lang.String.CASE_INSENSITIVE_ORDER
import java.net.URI
import java.util.Locale.US
import java.util.SortedSet
import java.util.UUID.randomUUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListSet
import java.util.regex.Pattern
import kotlin.time.Duration.Companion.milliseconds
import com.salesforce.androidsdk.auth.idp.IDPManager as DefaultIDPManager
import com.salesforce.androidsdk.auth.idp.SPManager as DefaultSPManager
import com.salesforce.androidsdk.auth.interfaces.NativeLoginManager as NativeLoginManagerInterface
import com.salesforce.androidsdk.security.interfaces.BiometricAuthenticationManager as BiometricAuthenticationManagerInterface
import com.salesforce.androidsdk.security.interfaces.ScreenLockManager as ScreenLockManagerInterface

/**
 * This class serves as an interface to the various functions of the Salesforce
 * SDK. In order to use the SDK, your app must first instantiate the singleton
 * SalesforceSDKManager object by calling the static init() method. After
 * calling init(), use the static getInstance() method to access the singleton
 * SalesforceSDKManager object.
 *
 * TODO: Remove the Android `Context` property of this object, as it is a memory leak.
 *
 * @param context The Android context
 * @param mainActivity Activity that should be launched after the login flow
 * @param loginActivity Login activity
 * @param googleCloudProjectNumber The numeric Google Cloud project number for
 * Google Play Integrity API and Salesforce App Attestation, or null to leave
 * App Attestation unconfigured. This is not the string Google Cloud project ID
 */
open class SalesforceSDKManager protected constructor(
    @JvmField
    protected val context: Context,
    mainActivity: Class<out Activity>,
    private val loginActivity: Class<out Activity>? = null,
    internal val nativeLoginActivity: Class<out Activity>? = null,
    googleCloudProjectNumber: Long? = null,
) : DefaultLifecycleObserver {

    @JvmOverloads
    constructor(
        context: Context,
        mainActivity: Class<out Activity>,
        loginActivity: Class<out Activity>? = null,
        googleCloudProjectNumber: Long? = null,
    ) : this(
        context = context,
        mainActivity = mainActivity,
        loginActivity = loginActivity,
        nativeLoginActivity = null,
        googleCloudProjectNumber = googleCloudProjectNumber
    )

    /** The Android context */
    val appContext: Context = context

    /**
     * Returns the class for the main activity.
     *
     * @return The class for the main activity.
     */
    val mainActivityClass: Class<out Activity> = mainActivity

    /**
     * Null or an authenticated Activity for private use when developer support
     * is enabled.
     */
    private var activityForDeveloperSupport: Activity? = null

    /**
     * Null or the Android Activity lifecycle callbacks object registered when
     * developer support is enabled.
     */
    private var activityLifecycleCallbacksForDeveloperSupport: ActivityLifecycleCallbacks? = null

    /**
     * Null or the show developer support Android broadcast Intent receiver when
     * developer support is enabled.
     */
    private var showDeveloperSupportBroadcastIntentReceiver: BroadcastReceiver? = null

    val webViewLoginActivityClass: Class<out Activity> = loginActivity ?: LoginActivity::class.java

    /**
     * The class of the activity used to perform the login process and create
     * the account: the app's native login activity when one was provided,
     * else [DebugNativeLoginActivity] when the debug Login Options select
     * Native Login (see [debugLoginSettings]), else [webViewLoginActivityClass].
     * Read for each login attempt, so a debug mode change applies to the next
     * one.
     */
    val loginActivityClass: Class<out Activity>
        get() = nativeLoginActivity
            ?: DebugNativeLoginActivity::class.java.takeIf { isDebugNativeLoginActive }
            ?: webViewLoginActivityClass

    /**
     * The debug-only authentication mode and Native Login configuration edited
     * in the developer support Login Options screen.
     * @see NativeLoginDebugSettings
     */
    val debugLoginSettings: NativeLoginDebugSettings by lazy {
        NativeLoginDebugSettings(appContext, this)
    }

    /** True when the debug Login Options route login to [DebugNativeLoginActivity]. */
    internal val isDebugNativeLoginActive: Boolean
        get() = debugLoginSettings.mode == AuthenticationMode.NATIVE

    /**
     * The shared App Attestation client, or null when no Google Cloud project
     * number is configured.
     *
     * Construction is synchronized and starts asynchronous Google Play
     * Integrity Token Provider preparation. Successful construction is cached;
     * synchronous construction failures remain retryable on later access.
     *
     * Access is independent of [appAttestationEnabled] and does not wait for
     * Google Play Integrity Token Provider preparation to complete.
     */
    internal val appAttestationClient by lazy {
        googleCloudProjectNumber?.let { createAppAttestationClient(it) }
    }

    /**
     * The shared App Attestation client when [appAttestationEnabled] is
     * currently true, or null when App Attestation is disabled or no Google
     * Cloud project number is configured.
     *
     * Reads [appAttestationEnabled] on each access. When true, accesses
     * [appAttestationClient], constructing the shared App Attestation client if
     * needed.
     */
    internal val appAttestationClientIfEnabled
        get() = if (appAttestationEnabled) appAttestationClient else null

    /**
     * Whether a Google Cloud project number is configured for App Attestation.
     */
    private val appAttestationConfigured = googleCloudProjectNumber != null

    /**
     * Enables App Attestation for subsequent OAuth token operations and OAuth
     * authorization URL generation. Defaults to true when a Google Cloud
     * project number is configured for App Attestation, otherwise false.
     * Assigning true without a Google Cloud project number leaves App
     * Attestation disabled and logs a warning.
     *
     * Browser authorization captures this value before constructing its URL
     * and retains it for code exchange. Refresh and direct token requests
     * capture it at logical token-operation entry. Changes after capture
     * affect later operations only.
     *
     * Assigning false prevents new Salesforce App Attestation ECA Plug-In
     * challenge requests, Google Play Integrity Token requests and App
     * Attestation generation. It removes App Attestation's requirement to
     * select OAuth web-server flow. Independent browser and OAuth flow settings
     * stay unchanged. Assigning false does not cancel an in-flight OAuth token
     * operation or discard an existing Google Play Integrity Token Provider.
     *
     * Changing this property does not construct or replace the shared App
     * Attestation client, change the Google Cloud project number, or start or
     * wait for Google Play Integrity Token Provider preparation.
     */
    @Volatile
    var appAttestationEnabled = appAttestationConfigured
        set(value) {
            if (value && !appAttestationConfigured) {
                w(TAG, "App Attestation remains disabled: no numeric Google Cloud project number was supplied as googleCloudProjectNumber during SDK initialization")
                return
            }
            field = value
        }

    /**
     * Creates the shared App Attestation client if needed. App Attestation
     * client construction starts asynchronous Google Play Integrity Token
     * Provider preparation for the configured Google Cloud project number,
     * independently of [appAttestationEnabled].
     *
     * Does nothing when no Google Cloud project number is configured. Reuses an
     * existing App Attestation client without restarting preparation. Returns
     * without waiting for Google Play Integrity Token Provider preparation to
     * complete. Logs synchronous runtime failures and returns, leaving failed
     * App Attestation client construction retryable on later access. Fatal
     * errors propagate.
     */
    private fun startAppAttestationWarmup() {
        if (!appAttestationConfigured) return
        try {
            AppAttestationInitialization.start(this)
        } catch (exception: RuntimeException) {
            w(TAG, "Unable to start Google Play Integrity Token Provider preparation (${exception.javaClass.simpleName}: ${exception.message.orEmpty()}); later App Attestation client access can retry", exception)
        }
    }

    /**
     * Creates the Salesforce App Attestation External Client App (ECA) Plugin
     * Client for the selected numeric Google Cloud project number. This must
     * match the project linked to the app's Play Integrity API configuration in
     * Google Play Console and supplied to the Salesforce App Attestation ECA
     * Plugin.
     *
     * @param googleCloudProjectNumber The numeric Google Cloud project number,
     * or null to leave App Attestation unconfigured; not the string project ID
     */
    fun createAppAttestationClient(
        googleCloudProjectNumber: Long? = null
    ) = googleCloudProjectNumber?.let { appAttestationGoogleCloudProjectNumber ->
        AppAttestationClient(
            context = appContext,
            deviceId = deviceId,
            googleCloudProjectNumber = appAttestationGoogleCloudProjectNumber,
            remoteAccessConsumerKeyProvider = RemoteAccessConsumerKeyProvider { loginServer ->
                resolveOAuthConfigForLoginServer(loginServer).consumerKey
            },
            restClient = getUnauthenticatedRestClient()
        )
    }

    /**
     * ViewModel Factory the SDK will use in LoginActivity and composable functions.  Setting this will allow for
     * visual customization without overriding LoginActivity.
     */
    var loginViewModelFactory = LoginViewModel.Factory

    /**
     * Asynchronously retrieves the app config for the specified login host.  If not set or null is
     * returned the values found in the BootConfig file will be used for all servers.
     *
     * The [com.salesforce.androidsdk.util.urlHostOrNull] String extension function may be
     * helpful for simple comparisons.
     */
    var appConfigForLoginHost: suspend (server: String) -> OAuthConfig? = {
        OAuthConfig(getBootConfig(appContext))
    }

    /**
     * Selects requests that should use the UI session as a Bearer token when the current
     * credential is DPoP-bound and has a non-empty UI session ID. This policy is synchronous
     * because it is evaluated while an HTTP request is being authenticated. The callback must be
     * fast and non-blocking because requests for the same user are serialized while it runs. If
     * it throws, the SDK safely falls back to DPoP authentication.
     *
     * Apps may replace this function process-wide. It is not called for ordinary Bearer
     * credentials or when no UI session ID is available. By default it returns false for every
     * path, so no request uses the UI session until an app opts specific paths in.
     */
    @Volatile
    var shouldUseUiSidBearerForPath: (path: String) -> Boolean = { false }

    /** Resolves [shouldUseUiSidBearerForPath] for an authenticated request path. */
    fun shouldUseUiSidBearerForPath(path: String): Boolean =
        shouldUseUiSidBearerForPath.invoke(path)

    internal var debugOverrideAppConfig: OAuthConfig? = null

    /**
     * Resolves the OAuth configuration for the specified login server.
     *
     * Resolution order:
     * 1. Debug override configuration (when [isDebugBuild] is true and override
     * is set)
     * 2. Dynamic app configuration for the login host via
     * [appConfigForLoginHost]
     * 3. Static boot configuration from bootconfig.xml
     *
     * This allows apps to use different OAuth configs per server while
     * supporting debug overrides for development/testing.
     *
     * @param loginServer The login server URL
     * @return The OAuth configuration for the specified server
     */
    internal suspend fun resolveOAuthConfigForLoginServer(
        loginServer: String
    ): OAuthConfig {
        val debugOverride = debugOverrideAppConfig
        return when {
            isDebugBuild && debugOverride != null -> debugOverride
            else -> appConfigForLoginHost(loginServer) ?: OAuthConfig(getBootConfig(appContext))
        }
    }

    /** The class for the account switcher activity */
    var accountSwitcherActivityClass = AccountSwitcherActivity::class.java

    /** The screen lock manager initialization synchronization lock object */
    private val screenLockManagerLock = Any()

    /** The Salesforce SDK manager's screen lock manager */
    var screenLockManager: ScreenLockManagerInterface? = null
        @JvmName("getScreenLockManager")
        get() = field ?: synchronized(screenLockManagerLock) {
            ScreenLockManager()
        }.also { field = it }

    /** The screen lock manager initialization synchronization lock object */
    private val bioAuthManagerLock = Any()

    /** The Salesforce SDK manager's biometric authentication manager */
    var biometricAuthenticationManager: BiometricAuthenticationManagerInterface? = null
        get() = field ?: synchronized(bioAuthManagerLock) {
            BiometricAuthenticationManager()
        }.also { field = it }

    /** The Salesforce SDK manager's login server manager */
    open val loginServerManager by lazy {
        LoginServerManager(appContext)
    }

    /** The Salesforce SDK manager's native login manager */
    var nativeLoginManager: NativeLoginManagerInterface? = null
        private set

    /** Optionally enables features for automated testing.
     *
     * Note that accessors are named for compatibility with Salesforce Mobile
     * SDK 11 */
    @Suppress("RedundantGetter", "RedundantSetter")
    var isTestRun = false
        @JvmName("getIsTestRun")
        get() = field
        @JvmName("setIsTestRun")
        set(value) {
            field = value
        }

    private val loggingOutAccounts = ConcurrentHashMap.newKeySet<Account>()

    /** Indicates if any logout is in progress. */
    var isLoggingOut = false
        private set

    /** Returns whether this exact Android account is currently being logged out. */
    fun isLoggingOut(account: Account): Boolean = loggingOutAccounts.contains(account)

    /** The Salesforce SDK manager's admin settings manager */
    var adminSettingsManager: AdminSettingsManager? = null
        get() = field ?: AdminSettingsManager().also { field = it }

    /** The Salesforce SDK manager's admin permissions manager */
    var adminPermsManager: AdminPermsManager? = null
        get() = field ?: AdminPermsManager().also { field = it }

    /**
     * An implementation of [PushNotificationInterface] that handles received
     * push notifications.
     */
    @get:Synchronized
    @set:Synchronized
    var pushNotificationReceiver: PushNotificationInterface? = null
        set(value) {
            field = value
            PushMessaging.onPushReceiverSetup(appContext)
        }

    /**
     * The class fulfilling push notification registration features.  A default
     * implementation is provided in [PushService].  Setting this property to a
     * subclass will inject the specified class instead.
     *
     * Note, the specified class no longer needs to be specified in the Android
     * manifest as a service.
     */
    @Suppress("unused")
    @get:Synchronized
    @set:Synchronized
    var pushServiceType: Class<out PushService> = PushService::class.java

    /** The unique device ID */
    @SuppressLint("HardwareIds")
    val deviceId: String = getString(appContext.contentResolver, ANDROID_ID)

    /** App feature codes for reporting in the user agent header */
    private val features: SortedSet<String?>

    /** Per-user feature codes keyed by "orgId/userId" */
    private val perUserFeatures: ConcurrentHashMap<String, ConcurrentSkipListSet<String>> = ConcurrentHashMap()

    /**
     * An additional list of OAuth keys to fetch and store from the token
     * endpoint
     */
    var additionalOauthKeys: List<String>? = null

    /**
     * Determines if the authentication web view's cookies will be cleared after
     * authentication.  The default behavior is true to protect against re-use
     * of authentication related cookies and duplication authentication action.
     * Only apps the specifically require persistent cookies should set this to
     * false.
     */
    var clearCookiesAfterLogin = true

    /**
     * Flag for DPoP (Demonstration of Proof-of-Possession, RFC 9449). Defaults
     * to true as of Mobile SDK 14. Controls whether *new logins* initiate DPoP
     * key generation and DPoP-bound token requests: when true, the SDK attaches
     * a DPoP proof JWT to token endpoint requests and uses the `DPoP`
     * Authorization scheme for resource requests when the token endpoint
     * advertises `token_type: DPoP`. Changing this flag only affects logins
     * that happen after the change; it does not retroactively affect existing
     * credentials.
     *
     * NOTE: This flag does NOT affect credentials that are already DPoP-bound.
     * An existing DPoP credential continues to send DPoP proofs on every request
     * regardless of this flag's value, because the server holds a DPoP-bound token
     * and requires a proof on every request. Flipping this off is therefore not a
     * global kill switch for in-flight sessions — to fully disable DPoP for a user,
     * the credential must be re-authenticated as Bearer.
     */
    @get:JvmName("isUseDPoP")
    var useDPoP: Boolean = true

    /**
     * The login brand. In the following example, "<brand>" should be set here.
     * https://community.force.com/services/oauth2/authorize/<brand>?response_type=code&...
     *
     * Note: This API might change in the future.
     */
    @set:Synchronized
    var loginBrand: String? = null

    /**
     * Optionally enables browser based login instead of web view login. This
     * should NOT be used directly by apps as this is meant for internal use
     * based on the value configured on the server
     */
    @set:Synchronized
    open var isBrowserLoginEnabled = false
        @VisibleForTesting(otherwise = PROTECTED)
        set

    /** Optionally enables browser session sharing */
    var isShareBrowserSessionEnabled = false
        @VisibleForTesting
        set

    /**
     * The custom tab browser to use during advanced authentication.
     * NB: The default browser on the device is used:
     * - If null is specified
     * - Or, if the specified browser is not installed
     *
     * Defaults to Chrome.
     *
     * Note: the App is responsible for [package visibility](https://developer.android.com/training/package-visibility).
     */
    @get:Synchronized
    @set:Synchronized
    var customTabBrowser: String? = "com.android.chrome"

    /**
     * Whether advanced authentication requests an ephemeral Custom Tab. A browser that does not
     * support ephemeral browsing may use a regular Custom Tab instead. Defaults to true.
     */
    @get:JvmName("shouldUseEphemeralSessionForAdvancedAuth")
    @set:Synchronized
    @Volatile
    var useEphemeralSessionForAdvancedAuth = true

    // Backing field for [useWebServerAuthentication].  The SDK reads this directly so its own
    // internal use of the flag doesn't trigger the deprecation warning on the public property.
    @Volatile
    private var _useWebServerAuthentication = true

    /**
     * Optionally enables the web server flow for web view log on.  Defaults to
     * true
     */
    @Deprecated("The OAuth user agent flow is being retired; the web server flow will be used for " +
            "WebView login going forward. This flag will be removed in 15.0, or sooner if the server " +
            "no longer supports the user agent flow.")
    @get:JvmName("shouldUseWebServerAuthentication")
    @set:Synchronized
    var useWebServerAuthentication: Boolean
        get() = _useWebServerAuthentication
        set(value) {
            _useWebServerAuthentication = value
        }

    /**
     * Optionally, enables the hybrid authentication flow.  Defaults to true
     */
    @get:JvmName("shouldUseHybridAuthentication")
    @set:Synchronized
    var useHybridAuthentication = true

    // Backing field for [forceAdvancedAuthentication].  The SDK reads this directly so its own
    // internal use of the flag doesn't trigger the deprecation warning on the public property.
    @Volatile
    private var _forceAdvancedAuthentication = true

    /**
     * Forces advanced (browser based) authentication to always be used for login, regardless of
     * the target server's auth configuration, including standard login servers with no My Domain.
     * Defaults to true.
     */
    @Deprecated("Will be removed in 15.0 when WebView login is removed entirely.")
    @get:JvmName("shouldForceAdvancedAuthentication")
    @set:Synchronized
    var forceAdvancedAuthentication: Boolean
        get() = _forceAdvancedAuthentication
        set(value) {
            _forceAdvancedAuthentication = value
        }

    // Used to ensure the webview is reloaded when Dev Menu Login Options are changed.
    internal var loginDevMenuReload = false

    /**
     * When set, the next launch of [com.salesforce.androidsdk.ui.LoginActivity] against
     * [com.salesforce.androidsdk.config.LoginServerManager.WELCOME_LOGIN_URL] is short-circuited
     * to use these values instead of running the real Welcome Discovery WebView flow.  This
     * mirrors the iOS `simulatedDomainDiscoveryResult` hook and is the seam used by automated
     * UI tests to inject a login hint and My Domain.
     *
     * The setter is a no-op in release builds (only honored when [isDebugBuild] is true) so
     * release apps cannot be coerced into bypassing the real discovery flow.
     */
    internal var simulatedDiscoveryResult: LoginActivity.Companion.SimulatedDiscoveryResult? = null
        set(value) {
            if (isDebugBuild) field = value
        }

    /**
     * When true (and [isDebugBuild] is also true), debug-only UI test affordances such as the
     * Welcome Discovery simulation editor in
     * [com.salesforce.androidsdk.ui.LoginOptionsActivity] are visible.  Mirrors iOS' check for
     * the `IS_UI_TESTING` launch argument in `LoginOptionsViewController.swift`.
     *
     * Set by a sample app's launcher Activity from an Intent extra when the activity is
     * launched by the UI test runner.  The setter is a no-op in release builds so manual
     * launches and release-build apps never expose the affordances.
     */
    @VisibleForTesting
    var isUiTesting: Boolean = false
        set(value) {
            if (isDebugBuild) field = value
        }

    /**
     * The regular expression pattern used to detect "Use Custom Domain" input
     * from login web view.
     *
     * Example for a specific org:
     * "^https:\\/\\/mobilesdk\\.my\\.salesforce\\.com\\/\\?startURL=%2Fsetup%2Fsecur%2FRemoteAccessAuthorizationPage\\.apexp"
     *
     * For any my domain:
     * "^https:\\/\\/[a-zA-Z0-9]+\\.my\\.salesforce\\.com/\\?startURL=%2Fsetup%2Fsecur%2FRemoteAccessAuthorizationPage\\.apexp"
     */
    @JvmField
    @get:Synchronized
    @set:Synchronized
    var customDomainInferencePattern: Pattern? = null

    /**
     * The Salesforce Mobile SDK user interface theme.  The value is not
     * persistent across instances of Salesforce SDK Manager
     */
    @set:Synchronized
    var theme = SYSTEM_DEFAULT

    /**
     * @return the color scheme to use for Mobile SDK screens
     */
    @Composable
    fun colorScheme(): ColorScheme {
        return if (isDarkTheme) darkColorScheme() else lightColorScheme()
    }

    /**
     * The light color scheme to use in Mobile SDK screens
     * Defaults to com.salesforce.androidsdk.ui.theme.sfLightColors
     */
    private var _lightColorScheme: ColorScheme? = null

    @Composable
    fun lightColorScheme(): ColorScheme {
        return _lightColorScheme ?: sfLightColors().also { _lightColorScheme = it }
    }

    @Suppress("unused")
    fun setLightColorScheme(value: ColorScheme) {
        _lightColorScheme = value
    }

    /**
     * The dark color scheme to use in Mobile SDK screens
     * Defaults to com.salesforce.androidsdk.ui.theme.sfDarkColors
     */
    private var _darkColorScheme: ColorScheme? = null

    @Composable
    fun darkColorScheme(): ColorScheme {
        return _darkColorScheme ?: sfDarkColors().also { _darkColorScheme = it }
    }

    @Suppress("unused")
    fun setDarkColorScheme(value: ColorScheme) {
        _darkColorScheme = value
    }

    /**
     * The app name to use in [.getUserAgent]. This string must only contain
     * printable ASCII characters.
     *
     * By default, the display name under
     * [android.content.pm.ApplicationInfo.labelRes] will be used.
     */
    @Suppress("INAPPLICABLE_JVM_NAME")
    @get:JvmName("provideAppName")
    open var appName: String? = null
        get() = runCatching {
            if (field == null) {
                val packageInfo = appContext.packageManager.getPackageInfo(
                    appContext.packageName, 0
                )
                appName = packageInfo.applicationInfo?.labelRes?.let {
                    appContext.getString(it)
                }
            }
            field
        }.onFailure { e ->
            w(TAG, "Package info could not be retrieved", e)
        }.getOrDefault("")


    // Backing field for [idpManager].  The SDK reads this directly so its own internal use of the
    // manager doesn't trigger the deprecation warning on the public property.
    @Volatile
    private var _idpManager: IDPManager? = null

    // Backing field for [spManager].  The SDK reads this directly so its own internal use of the
    // manager doesn't trigger the deprecation warning on the public property.
    @Volatile
    private var _spManager: SPManager? = null

    /**
     * The Salesforce SDK manager's admin settings manager. Only
     * defined if setAllowedSPApps() was called first
     */
    @Deprecated("The IDP (Identity Provider) login flow is deprecated and will be removed in " +
            "Salesforce Mobile SDK 15.0. Apps should use advanced (browser-based) authentication.")
    var idpManager: IDPManager?
        get() = _idpManager
        private set(value) {
            _idpManager = value
        }

    /**
     * The Salesforce SDK manager's SP manager. Only defined if
     * setIdpAppPackageName() was called first
     */
    @Deprecated("The IDP (Identity Provider) login flow is deprecated and will be removed in " +
            "Salesforce Mobile SDK 15.0. Apps should use advanced (browser-based) authentication.")
    var spManager: SPManager?
        get() = _spManager
        private set(value) {
            _spManager = value
        }

    /** Indicates if IDP login flow is enabled */
    @Deprecated("The IDP (Identity Provider) login flow is deprecated and will be removed in " +
            "Salesforce Mobile SDK 15.0. Apps should use advanced (browser-based) authentication.")
    val isIDPLoginFlowEnabled
        get() = _spManager != null

    /**
     * The available Mobile SDK style themes.
     */
    enum class Theme {
        LIGHT,
        DARK,
        SYSTEM_DEFAULT
    }

    /** The developer support dialog */
    private var devActionsDialog: AlertDialog? = null

    /**
     * The app specified option to enable developer support features, which
     * overrides the default value from the app's debuggable state.
     */
    private var isDevSupportEnabledOverride: Boolean? = null

    /**
     * Indicates if developer support features are enabled.  Defaults to
     * the app's debuggable state unless another value is specified.
     * @return Boolean true enables developer support features; false otherwise
     */
    open fun isDevSupportEnabled() = isDevSupportEnabledOverride ?: isDebugBuild

    /**
     * Sets if developer support features are enabled.
     * @param value Boolean true enables developer support features; false
     * otherwise
     */
    @Suppress("unused")
    fun setIsDevSupportEnabled(value: Boolean) {
        isDevSupportEnabledOverride = value
    }

    /** Initializer */
    init {
        features = ConcurrentSkipListSet(CASE_INSENSITIVE_ORDER)

        /*
         * Checks if an analytics app name has already been set by the app.
         * If not, fetches the default app name to be used and sets it.
         */
        val currentAiltnAppName = ailtnAppName
        if (isEmpty(currentAiltnAppName)) {
            var ailtnAppName: String? = null
            runCatching {
                val packageInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
                ailtnAppName = packageInfo.applicationInfo?.labelRes?.let { appContext.getString(it) }
            }.onFailure { e ->
                e(TAG, "Package not found", e)
            }
            if (!isEmpty(ailtnAppName)) {
                Companion.ailtnAppName = ailtnAppName
            }
        }

        // If the app runs in multiple processes, all Salesforce SDK manager instances need to run cleanup during logout.
        val cleanupReceiver = CleanupReceiver()
        registerReceiver(
            appContext,
            cleanupReceiver,
            IntentFilter(CLEANUP_INTENT_ACTION),
            RECEIVER_NOT_EXPORTED
        )
        Handler(getMainLooper()).post {
            ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        }
    }

    /** The Salesforce SDK manager's user account manager */
    open val userAccountManager: UserAccountManager by lazy {
        UserAccountManager.getInstance()
    }

    /**
     * Sets authentication ability for Salesforce integration users.  When true,
     * Salesforce integration users will be prohibited from initial
     * authentication and receive an error message.
     *
     * Defaults to false as Salesforce-authored apps are the primary audience
     * for this option.  This functionality will eventually be provided by the
     * backend.
     */
    open var shouldBlockSalesforceIntegrationUser = false

    /**
     * Creates a NativeLoginManager instance that allows the app to use its
     * own native UI for authentication.
     *
     * @param consumerKey The Connected App consumer key.
     * @param callbackUrl The Connected App redirect URI.
     * @param communityUrl The login url for native login.
     * @param reCaptchaSiteKeyId The Google Cloud project reCAPTCHA Key's "Id"
     * as shown in Google Cloud Console under "Products & Solutions", "Security"
     * and "reCAPTCHA Enterprise"
     * @param googleCloudProjectId The Google Cloud project's "Id" as shown in
     * Google Cloud Console
     * @param isReCaptchaEnterprise Specifies if reCAPTCHA uses the enterprise
     * license
     * @return The Native Login Manager.
     */
    @Suppress("unused")
    fun useNativeLogin(
        consumerKey: String,
        callbackUrl: String,
        communityUrl: String,
        reCaptchaSiteKeyId: String? = null,
        googleCloudProjectId: String? = null,
        isReCaptchaEnterprise: Boolean = false,
    ): NativeLoginManagerInterface {
        registerNativeLoginFeatures()
        nativeLoginManager = NativeLoginManager(
            consumerKey,
            callbackUrl,
            communityUrl,
            reCaptchaSiteKeyId,
            googleCloudProjectId,
            isReCaptchaEnterprise
        )
        return nativeLoginManager as NativeLoginManagerInterface
    }

    /**
     * Uses Native Login with the debug Login Options configuration, whose DPoP
     * and hybrid choices apply to Native Login only.
     */
    internal fun useDebugNativeLogin(config: NativeLoginDebugConfig): NativeLoginManagerInterface {
        registerNativeLoginFeatures()
        nativeLoginManager = NativeLoginManager(
            clientId = config.consumerKey,
            redirectUri = config.redirectUri,
            loginUrl = config.communityUrl,
            useDPoP = config.useDPoP,
            useHybridAuthentication = config.useHybridFlow,
        )
        return nativeLoginManager as NativeLoginManagerInterface
    }

    private fun registerNativeLoginFeatures() {
        registerUsedAppFeature(FEATURE_NATIVE_LOGIN)
        // Register A5 global — native login does not go through LoginActivity so it sets this here.
        // Clear all other A-markers to keep exactly one active.
        listOf(
            FEATURE_AUTH_TYPE_WEB_SERVER_NON_HYBRID,
            FEATURE_AUTH_TYPE_WEB_SERVER_HYBRID,
            FEATURE_AUTH_TYPE_USER_AGENT_NON_HYBRID,
            FEATURE_AUTH_TYPE_USER_AGENT_HYBRID,
        ).forEach { unregisterUsedAppFeature(it) }
        registerUsedAppFeature(FEATURE_AUTH_TYPE_NATIVE)
    }

    /**
     * Returns the Salesforce Notifications API types endpoint notification type
     * with the provided type.
     * @param type The notification type
     * @return The notification type from the Salesforce Notifications API types
     * endpoint or null
     */
    fun getNotificationsType(
        type: String
    ) = userAccountManager.currentUser?.let { currentUser ->
        getNotificationsTypes(
            currentUser
        )?.notificationTypes?.firstOrNull { notificationType ->
            notificationType.type == type
        }
    }

    /**
     * Invokes a Salesforce Notifications API notification action.
     * @param notificationId The Salesforce actionable notification's id
     * @param actionKey The Salesforce actionable notification's action key
     * @param restClient The REST client to use when invoking the Salesforce
     * Notifications API.  Note the REST client determines the user account used
     * as well.  This defaults to the current user's REST client.
     * @return The Salesforce Notifications API actions endpoint response or
     * null
     */
    fun invokeServerNotificationAction(
        notificationId: String,
        actionKey: String,
        restClient: RestClient? = clientManager?.peekRestClient()
    ): NotificationsActionsResponseBody? {
        val authenticatedClient = restClient ?: return null
        return NotificationsApiClient(
            restClient = authenticatedClient
        ).submitNotificationAction(
            notificationId = notificationId,
            actionKey = actionKey
        )
    }

    /**
     * Optionally enables browser based login instead of web view login.
     *
     * @param browserLoginEnabled True if Chrome should be used for login; false
     * otherwise
     * @param shareBrowserSessionEnabled True enables browser session sharing;
     * false otherwise
     */
    @Synchronized
    internal fun setBrowserLoginEnabled(
        browserLoginEnabled: Boolean,
        shareBrowserSessionEnabled: Boolean,
    ) {
        isBrowserLoginEnabled = browserLoginEnabled
        isShareBrowserSessionEnabled = shareBrowserSessionEnabled
        when {
            browserLoginEnabled ->
                registerUsedAppFeature(FEATURE_BROWSER_LOGIN)

            else ->
                unregisterUsedAppFeature(FEATURE_BROWSER_LOGIN)
        }
    }

    /** Indicates if this app is configured as an identity provider */
    private val isIdentityProvider
        get() = _idpManager != null

    /**
     * Sets the IDP package name for this app.
     * As a result, this app gets an SP Manager and can be used as an SP
     * @param idpAppPackageName The IDP app package name
     */
    @Deprecated("The IDP (Identity Provider) login flow is deprecated and will be removed in " +
            "Salesforce Mobile SDK 15.0. Apps should use advanced (browser-based) authentication.")
    fun setIDPAppPackageName(idpAppPackageName: String?) {
        registerUsedAppFeature(FEATURE_APP_IS_SP)
        _spManager = idpAppPackageName?.let { DefaultSPManager(it) }
    }

    /**
     * Sets the allowed SP apps for this app.
     * As a result this app gets an IDP manager and can be used as an IDP
     * @param allowedSPApps The list of allows SP app
     */
    @Deprecated("The IDP (Identity Provider) login flow is deprecated and will be removed in " +
            "Salesforce Mobile SDK 15.0. Apps should use advanced (browser-based) authentication.")
    @Suppress("unused", "DEPRECATION") // References the deprecated SPConfig parameter type until it is removed in 15.0.
    fun setAllowedSPApps(allowedSPApps: List<com.salesforce.androidsdk.auth.idp.SPConfig>) {
        registerUsedAppFeature(FEATURE_APP_IS_IDP)
        _idpManager = DefaultIDPManager(allowedSPApps)
    }


    /** Returns the app display name used by the passcode dialog */
    @Suppress("unused")
    open val appDisplayString = DEFAULT_APP_DISPLAY_NAME

    /** Returns the name of the app as defined in AndroidManifest.xml */
    val applicationName
        get() = appContext.packageManager.getApplicationLabel(
            appContext.applicationInfo
        ).toString()

    /**
     * Indicates if a network connection is available.
     *
     * @return True if a network connection is available
     */
    fun hasNetwork() = DEFAULT.hasNetwork()

    /**
     * Cleans cached credentials and data.
     *
     * @param frontActivity The front activity
     * @param userAccount The user account
     * @param shouldDismissActivity Dismisses the current activity if true; does
     * nothing otherwise
     */
    private fun cleanUp(
        frontActivity: Activity?,
        userAccount: UserAccount?,
        shouldDismissActivity: Boolean,
        isLastPersistedAccount: Boolean =
            (userAccountManager.authenticatedUsers?.size ?: 0) <= 1,
    ) {
        // Clean up within this process
        cleanUp(userAccount)

        // Clean up Salesforce SDK manager instances in separate processes
        sendCleanupIntent(userAccount)

        // If this is the last account, finish the front activity if specified
        if (shouldDismissActivity && frontActivity != null && isLastPersistedAccount) {
            frontActivity.finish()
        }

        /*
         * Check how many authenticated accounts are left. If only one account
         * is left, this is the account that is being removed. In this case,
         * safely reset the screen lock manager, admin prefs and encryption
         * keys. Otherwise, don't reset the screen lock manager and admin prefs
         * since there might be other accounts on that same org and these
         * policies are stored at the org level.
         */
        if (isLastPersistedAccount) {
            adminSettingsManager?.resetAll()
            adminPermsManager?.resetAll()
            adminSettingsManager = null
            adminPermsManager = null
            (screenLockManager as ScreenLockManager?)?.reset()
            screenLockManager = null
            biometricAuthenticationManager = null

            // Clear stored identifiers and user info from shared preferences
            SalesforceKeyGenerator.clearAll()
            userAccountManager.clearStoredCurrentUserInfo()
        }
    }

    /**
     * Clean up cached data.
     *
     * Overrides must call `super.cleanUp(userAccount)` — this base
     * implementation invalidates [cachedClientManager] and other
     * account-scoped caches. Skipping the super call reintroduces stale
     * cache reads for the removed/malformed account. [CallSuper] makes
     * Android Lint enforce this at build time.
     *
     * @param userAccount The user account
     */
    @CallSuper
    protected open fun cleanUp(userAccount: UserAccount?) {
        SalesforceAnalyticsManager.reset(userAccount)
        RestClient.clearCaches(userAccount)
        UserAccountManager.getInstance().clearCachedCurrentUser()

        /*
         * The removed/malformed account may be the one clientManager has
         * cached; drop it so the next access re-resolves rather than
         * returning a manager bound to a now-invalid account.
         *
         * This is event-driven invalidation, not per-access re-validation:
         * the cache is only checked for validity here, when an account is
         * actually removed, not on every clientManager read. Re-validating
         * on every access would reintroduce the AccountManager IPC cost
         * this whole cache exists to avoid. Every account-removal path
         * (logout, purgeMalformedPersistedAccount, and the corrupt-account
         * path in getRestClient) funnels through this method, so it is a
         * complete invalidation point for the cache's lifetime.
         */
        cachedClientManager = null

        userAccount?.let { userAccountResolved ->
            clearRefreshStateForUser(userAccountResolved)

            /*
             * Drops this user's persisted feature markers so a later login
             * as the same identity starts from an empty set rather than
             * inheriting the previous session's markers. Without this, the
             * no-op guards in registerUsedAppFeature/unregisterUsedAppFeature
             * (which only persist on an actual set change) can skip writing
             * the new session's flags if they happen to match what's left
             * over from the old one, leaving in-memory and persisted state
             * inconsistent.
             */
            perUserFeatures.remove("${userAccountResolved.orgId}/${userAccountResolved.userId}")

            (screenLockManager as ScreenLockManager?)?.cleanUp(userAccountResolved)
            (biometricAuthenticationManager as BiometricAuthenticationManager)
                .cleanUp(userAccountResolved)
        }
    }

    /**
     * Starts the login flow if user account has been removed.
     */
    protected open fun startLoginPage() {

        // Clear cookies
        CookieManager.getInstance().removeAllCookies(null)

        // Restart the app
        appContext.startActivity(
            Intent(
                appContext,
                mainActivityClass
            ).apply {
                setPackage(appContext.packageName)
                flags = FLAG_ACTIVITY_NEW_TASK
            })
    }

    /**
     * Starts the account switcher activity if an account has been removed.
     */
    private fun startSwitcherActivityIfRequired() {

        /*
         * If the number of accounts remaining is 0, show the login page.
         *
         * If the number of accounts remaining is 1, switch to that user
         * automatically.
         *
         * If there is more than 1 account logged in, shows the account switcher
         * screen so that the user can pick which account to switch to
         */
        val userAccMgr = userAccountManager
        val accounts = userAccMgr.authenticatedUsers
        if (accounts.isNullOrEmpty()) {
            startLoginPage()
        } else if (accounts.size == 1) {
            userAccMgr.switchToUser(
                accounts[0],
                USER_SWITCH_TYPE_LOGOUT,
                null
            )
        } else {
            appContext.startActivity(Intent(
                appContext,
                accountSwitcherActivityClass
            ).apply {
                flags = FLAG_ACTIVITY_NEW_TASK
            })
        }
    }

    /**
     * Updates developer support features to match an Android Activity lifecycle
     * event, including updating the app's authenticated Android Activity.
     *
     * @param authenticatedActivity The new authenticated Android Activity
     * instance, or null
     * @param lifecycleActivity The Android Activity instance provided by the
     * Activity lifecycle event
     */
    private fun updateDeveloperSupportForActivityLifecycle(
        authenticatedActivity: Activity?,
        lifecycleActivity: Activity
    ) {

        // Assign the authenticated Activity
        activityForDeveloperSupport = authenticatedActivity

        // Display or hide the show developer support notification
        when (activityForDeveloperSupport == null) {
            true -> hideDeveloperSupportNotification(lifecycleActivity)
            else -> showDeveloperSupportNotification(lifecycleActivity)
        }
    }

    /**
     * Destroys the stored authentication credentials (removes the account)
     * and, if requested, restarts the app.
     *
     * @param account The user account to logout. Defaults to the current user
     * account
     * @param frontActivity The front activity
     * @param showLoginPage If true, displays the login page after removing the
     * account
     * @param reason The reason for the logout.
     */
    open fun logout(
        account: Account? = userAccountManager.currentAccount,
        frontActivity: Activity?,
        showLoginPage: Boolean = true,
        reason: LogoutReason = UNKNOWN,
    ) {
        val accountToLogout = account ?: userAccountManager.currentAccount
        if (accountToLogout == null) {
            cleanUp(frontActivity, null, showLoginPage)
            clearWebViewCookiesAfterLogout()
            notifyLogoutComplete(showLoginPage, reason, null)
            return
        }

        val accountManager = AccountManager.get(appContext)
        val persistedAccount = accountManager.getAccountsByType(accountToLogout.type)
            .firstOrNull { it == accountToLogout }
            ?: return
        if (!startLogout(persistedAccount)) {
            w(TAG, "Ignoring a duplicate logout for an account already being logged out")
            return
        }

        try {
            val userAccount = userAccountManager.buildUserAccount(persistedAccount)
            if (userAccount == null) {
                purgeMalformedPersistedAccount(
                    account = persistedAccount,
                    cleanupUser = buildPersistedIdentityForCleanup(persistedAccount),
                    frontActivity = frontActivity,
                    showLoginPage = showLoginPage,
                    logoutReason = reason,
                    accountManager = accountManager,
                )
                return
            }

            val refreshToken = userAccount.refreshTokenForPersistence
            val loginServer = userAccount.loginServer
            val isLastAccount =
                accountManager.getAccountsByType(persistedAccount.type).size == 1

            if (isRegistered(appContext, userAccount)) {
                runCatching {
                    PushMessaging.unregisterForLogout(
                        appContext,
                        userAccount,
                        isLastAccount,
                    )
                }.onFailure { error ->
                    e(
                        TAG,
                        "Starting push notification un-registration failed; continuing logout",
                        error,
                    )
                }
            }

            removeAccount(
                showLoginPage = showLoginPage,
                account = persistedAccount,
                userAccount = userAccount,
                refreshToken = refreshToken,
                loginServer = loginServer,
                frontActivity = frontActivity,
                logoutReason = reason,
                accountManager = accountManager,
            )
        } finally {
            finishLogout(persistedAccount)
        }
    }

    /**
     * Attempts to remove a valid persisted account and always completes the remaining logout work.
     * Push unregistration, platform account removal, and token revocation are best-effort and do
     * not prevent local SDK cleanup.
     */
    private fun removeAccount(
        showLoginPage: Boolean,
        account: Account,
        userAccount: UserAccount,
        refreshToken: String?,
        loginServer: String?,
        frontActivity: Activity?,
        logoutReason: LogoutReason,
        accountManager: AccountManager,
    ) {
        val removed = runCatching {
            accountManager.removeAccountExplicitly(account)
        }.onFailure { error ->
            e(TAG, "Removing the persisted account failed", error)
        }.getOrDefault(false)
        if (!removed) {
            e(TAG, "The persisted account could not be removed; continuing logout cleanup")
            clearPersistedCredentials(account, accountManager)
            clearStoredCurrentUserIfMatches(userAccount)
        }
        val isLastPersistedAccount = hasNoOtherPersistedAccounts(account, accountManager)
        cleanUp(
            frontActivity,
            userAccount,
            showLoginPage,
            isLastPersistedAccount,
        )
        userAccount.credentialsIdentifier?.takeIf { it.isNotEmpty() }?.let { id ->
            if (!DPoPKeyManager.deleteKeyPair(DPoPKeyManager.aliasForCredentialsIdentifier(id))) {
                w(TAG, "Failed to delete DPoP key pair on logout")
            }
            DPoPNonceCache.clear(id)
        }

        clearWebViewCookiesAfterLogout()
        notifyLogoutComplete(showLoginPage, logoutReason, userAccount)

        if (refreshToken != null && loginServer != null) {
            CoroutineScope(Default).launch {
                runCatching {
                    revokeRefreshToken(
                        DEFAULT,
                        URI(loginServer),
                        refreshToken,
                        logoutReason,
                        userAccount,
                    )
                }.onFailure { error ->
                    w(TAG, "Revoking token failed", error)
                }
            }
        }
    }

    /**
     * Removes an exact persisted account that cannot be rebuilt into a usable authenticated user.
     * This path deliberately performs only local cleanup: malformed state cannot safely identify a
     * push registration or a refresh token to revoke.
     */
    private fun purgeMalformedPersistedAccount(
        account: Account,
        cleanupUser: UserAccount?,
        frontActivity: Activity?,
        showLoginPage: Boolean,
        logoutReason: LogoutReason,
        accountManager: AccountManager,
    ) {
        val removed = runCatching {
            accountManager.removeAccountExplicitly(account)
        }.onFailure { error ->
            w(TAG, "Removing a malformed persisted account failed", error)
        }.getOrDefault(false)
        if (!removed) {
            clearPersistedCredentials(account, accountManager)
            clearStoredCurrentUserIfMatches(cleanupUser)
            w(TAG, "Malformed persisted account could not be removed; continuing logout cleanup")
        } else {
            val storedUserId = userAccountManager.storedUserId
            val storedOrgId = userAccountManager.storedOrgId
            val removedIdentityWasSelected = cleanupUser?.let { user ->
                user.userId == storedUserId && user.orgId == storedOrgId
            } == true
            val selectedIdentityStillExists = removedIdentityWasSelected &&
                userAccountManager.authenticatedUsers?.any { user ->
                    user.userId == storedUserId && user.orgId == storedOrgId
                } == true
            if (removedIdentityWasSelected && !selectedIdentityStillExists) {
                userAccountManager.clearStoredCurrentUserInfo()
            }
        }
        val isLastPersistedAccount = hasNoOtherPersistedAccounts(account, accountManager)

        runCatching {
            cleanUp(
                frontActivity,
                cleanupUser,
                showLoginPage,
                isLastPersistedAccount,
            )
        }.onFailure { error ->
            w(TAG, "Cleaning local state for a malformed account failed", error)
        }
        runCatching {
            clearWebViewCookiesAfterLogout()
        }.onFailure { error ->
            w(TAG, "Clearing cookies for a malformed account failed", error)
        }
        runCatching {
            notifyLogoutComplete(showLoginPage, logoutReason, cleanupUser)
        }.onFailure { error ->
            w(TAG, "Completing malformed account logout notification failed", error)
        }
    }

    /** Removes usable credentials from an exact account that Android refused to delete. */
    private fun clearPersistedCredentials(
        account: Account,
        accountManager: AccountManager,
    ) {
        runCatching {
            accountManager.clearPassword(account)
        }.onFailure { error ->
            w(TAG, "Clearing the persisted refresh token failed", error)
        }
        val credentialKeys = listOf(
            AccountManager.KEY_AUTHTOKEN,
            KEY_LIGHTNING_SID,
            KEY_VF_SID,
            KEY_CONTENT_SID,
            KEY_CSRF_TOKEN,
            KEY_COOKIE_SID_CLIENT,
            KEY_COOKIE_CLIENT_SRC,
            KEY_SID_COOKIE_NAME,
            KEY_PARENT_SID,
            KEY_BEACON_CHILD_CONSUMER_KEY,
            KEY_BEACON_CHILD_CONSUMER_SECRET,
            KEY_CREDENTIALS_IDENTIFIER,
        ) + additionalOauthKeys.orEmpty()
        credentialKeys.forEach { key ->
            runCatching {
                accountManager.setUserData(account, key, null)
            }.onFailure { error ->
                w(TAG, "Clearing persisted session data failed", error)
            }
        }
        runCatching {
            accountManager.setAuthToken(account, AccountManager.KEY_AUTHTOKEN, null)
        }.onFailure { error ->
            w(TAG, "Clearing the platform access-token cache failed", error)
        }
    }

    private fun hasNoOtherPersistedAccounts(
        account: Account,
        accountManager: AccountManager,
    ): Boolean = accountManager.getAccountsByType(account.type).none { candidate ->
        candidate != account
    }

    private fun clearStoredCurrentUserIfMatches(user: UserAccount?) {
        user ?: return
        if (user.userId == userAccountManager.storedUserId &&
            user.orgId == userAccountManager.storedOrgId
        ) {
            userAccountManager.clearStoredCurrentUserInfo()
        }
    }

    private fun buildPersistedIdentityForCleanup(account: Account): UserAccount? =
        runCatching {
            val accountManager = AccountManager.get(appContext)
            val userId = decrypt(accountManager.getUserData(account, KEY_USER_ID), encryptionKey)
            val orgId = decrypt(accountManager.getUserData(account, KEY_ORG_ID), encryptionKey)
            if (userId.isNullOrBlank() || orgId.isNullOrBlank()) {
                null
            } else {
                UserAccountBuilder.getInstance()
                    .accountName(account.name)
                    .userId(userId)
                    .orgId(orgId)
                    .build()
            }
        }.getOrNull()

    /** Clears the process-wide WebView cookie jar after logout. */
    @VisibleForTesting
    internal open fun clearWebViewCookiesAfterLogout() {
        CookieManager.getInstance().removeAllCookies(null)
    }

    private fun startLogout(account: Account): Boolean =
        synchronized(loggingOutAccounts) {
            loggingOutAccounts.add(account).also { added ->
                if (added) {
                    isLoggingOut = true
                }
            }
        }

    private fun finishLogout(account: Account) {
        synchronized(loggingOutAccounts) {
            loggingOutAccounts.remove(account)
            isLoggingOut = loggingOutAccounts.isNotEmpty()
        }
    }

    /**
     * Sends the logout complete event.
     * @param showLoginPage When true, shows the login page
     */
    private fun notifyLogoutComplete(showLoginPage: Boolean, logoutReason: LogoutReason, userAccount: UserAccount?) {
        EventsObservable.get().notifyEvent(LogoutComplete, logoutReason)
        sendLogoutCompleteIntent(logoutReason, userAccount)
        if (showLoginPage) {
            startSwitcherActivityIfRequired()
        }
    }

    /**
     * Returns a user agent string based on the Salesforce Mobile SDK version.
     * The user agent takes the following form:
     * SalesforceMobileSDK/{salesforceSDK version} android/{android OS version} appName/appVersion {Native|Hybrid} uid_{device id}
     *
     * @return The user agent string to use for all requests
     */
    val userAgent
        get() = getUserAgent("")

    /**
     * Returns a user agent string based on the Salesforce Mobile SDK version.
     * The user agent takes the following form:
     * SalesforceMobileSDK/{salesforceSDK version} android/{android OS version} {provideAppName()}/appVersion {Native|Hybrid} uid_{device id}
     *
     * @param qualifier The user agent qualifier
     * @return The user agent string to use for all requests
     */
    open fun getUserAgent(qualifier: String) = getUserAgent(qualifier, null)

    /**
     * Returns a per-user agent string. Feature flags include both global and user-specific codes.
     *
     * @param qualifier The user agent qualifier
     * @param user The user account, or null to use the current user
     * @return The user agent string to use for all requests
     */
    open fun getUserAgent(qualifier: String, user: UserAccount?) : String {
        val resolvedUser = user ?: userAccountManager.currentUser
        val userKey = resolvedUser?.let { "${it.orgId}/${it.userId}" }
        return buildUserAgent(qualifier, userKey)
    }

    /**
     * Returns a per-user agent string for a credential-free request identity.
     *
     * This is for internal request attribution when constructing a [UserAccount] would have
     * side effects such as registering SDK features.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    open fun getUserAgentForIdentity(qualifier: String, orgId: String?, userId: String?): String {
        val userKey = if (orgId.isNullOrBlank() || userId.isNullOrBlank()) null else "$orgId/$userId"
        return buildUserAgent(qualifier, userKey)
    }

    private fun buildUserAgent(qualifier: String, userKey: String?): String {
        val userFeatures = userKey?.let { perUserFeatures[it] } ?: emptySet<String>()
        val allFeatures = ConcurrentSkipListSet<String>(CASE_INSENSITIVE_ORDER).apply {
            addAll(features.filterNotNull())
            addAll(userFeatures)
        }
        return String.format(
            "SalesforceMobileSDK/%s android mobile/%s (%s) %s/%s %s uid_%s ftr_%s SecurityPatch/%s",
            SDK_VERSION,
            RELEASE,
            MODEL,
            appName,
            appVersion,
            "$appType$qualifier",
            deviceId,
            join(".", allFeatures),
            SECURITY_PATCH
        )
    }

    /** The app version */
    val appVersion: String
        get() = runCatching {
            val packageInfo = appContext.packageManager.getPackageInfo(
                appContext.packageName,
                0
            )
            var result = packageInfo.versionName
            if (packageInfo.versionCode > 0) {
                result = String.format(
                    US,
                    "%s(%s)",
                    packageInfo.versionName,
                    packageInfo.versionCode
                )
            }
            result
        }.onFailure { e ->
            w(TAG, "Package info could not be retrieved", e)
        }.getOrDefault("").toString()

    /**
     * Adds an app feature code for reporting in the user agent header
     * @param appFeatureCode The app feature code
     */
    fun registerUsedAppFeature(appFeatureCode: String?) =
        features.add(appFeatureCode)

    /**
     * Removes an app feature code from reporting in the user agent header
     * @param appFeatureCode The app feature code
     */
    fun unregisterUsedAppFeature(appFeatureCode: String?) =
        features.remove(appFeatureCode)

    /**
     * Returns true if the feature code is in the global (non-user-specific) set.
     * @param appFeatureCode The app feature code
     */
    fun isGlobalFeatureRegistered(appFeatureCode: String) = features.contains(appFeatureCode)

    /**
     * Returns true if the feature code is registered for the given user
     * (falling back to the current user when [user] is null). Reads the
     * per-user feature set that backs the user agent's ftr_ token, so this
     * reflects features such as RTR that are registered per account.
     *
     * @param appFeatureCode The app feature code
     * @param user The user account, or null to use the current user
     */
    internal fun isUserFeatureRegistered(appFeatureCode: String, user: UserAccount? = null): Boolean {
        val resolvedUser = user ?: userAccountManager.currentUser ?: return false
        val key = "${resolvedUser.orgId}/${resolvedUser.userId}"
        return perUserFeatures[key]?.contains(appFeatureCode) == true
    }

    /**
     * Adds a per-user app feature code for reporting in the user agent header.
     * Falls back to the global set when user is null.
     * @param appFeatureCode The app feature code
     * @param user The user account to associate the feature with
     */
    fun registerUsedAppFeature(appFeatureCode: String, user: UserAccount?) {
        if (user == null) { registerUsedAppFeature(appFeatureCode); return }
        val key = "${user.orgId}/${user.userId}"
        val set = perUserFeatures.getOrPut(key) { ConcurrentSkipListSet(CASE_INSENSITIVE_ORDER) }
        /*
         * add() returns false when the code is already present, so this skips
         * the AccountManager round-trip in persistUserFeatureFlags on repeat
         * calls.
         */
        if (set.add(appFeatureCode)) {
            persistUserFeatureFlags(user, set)
        }
    }

    /**
     * Removes a per-user app feature code from reporting in the user agent header.
     * Falls back to the global set when user is null.
     * @param appFeatureCode The app feature code
     * @param user The user account to remove the feature from
     */
    fun unregisterUsedAppFeature(appFeatureCode: String, user: UserAccount?) {
        if (user == null) { unregisterUsedAppFeature(appFeatureCode); return }
        val key = "${user.orgId}/${user.userId}"
        val set = perUserFeatures[key] ?: return
        /*
         * remove() returns false when the code was already absent, so this
         * skips the AccountManager round-trip in persistUserFeatureFlags on
         * repeat/no-op calls.
         */
        if (set.remove(appFeatureCode)) {
            persistUserFeatureFlags(user, set)
        }
    }

    /**
     * Copies cached feature flags to a newly persisted Native Login account.
     * Registration may be a no-op when reauthentication keeps the same marker,
     * even though the replacement account snapshot does not contain those flags.
     */
    internal fun synchronizeUserFeatureFlags(user: UserAccount) {
        val flags = perUserFeatures["${user.orgId}/${user.userId}"] ?: return
        if (user.featureFlags != flags) {
            persistUserFeatureFlags(user, flags)
        }
    }

    private fun persistUserFeatureFlags(user: UserAccount, flags: Set<String>) {
        user.featureFlags = HashSet(flags)
        val account = userAccountManager.buildAccount(user) ?: return
        // Only the flags are written: updateAccount would restore the tokens of this (possibly stale) snapshot
        userAccountManager.updateFeatureFlags(account, flags)
    }

    /** Hydrates per-user features from persisted accounts at startup */
    private fun hydratePerUserFeatures() {
        val users = userAccountManager.authenticatedUsers ?: return
        for (u in users) {
            val flags = u.featureFlags
            if (flags.isNotEmpty()) {
                val key = "${u.orgId}/${u.userId}"
                val set = ConcurrentSkipListSet<String>(CASE_INSENSITIVE_ORDER)
                set.addAll(flags)
                perUserFeatures[key] = set
            }
        }
    }

    /** The app type */
    open val appType = "Native"

    /** Indicates whether the app is a hybrid app */
    open val isHybrid = false

    /** The authentication account type, which should match authenticator.xml */
    val accountType: String by lazy {
        val type = appContext.getString(account_type)
        check(type != "com.salesforce.androidsdk") {
            "No app specific account type found. To ensure users can log in, " +
                    "override the \"account_type\" value in your strings.xml."
        }
        type
    }

    override fun toString() =
        """
            $javaClass: {
              accountType: $accountType
              userAgent: $userAgent
              mainActivityClass: $mainActivityClass
            }
        """.trimIndent()

    /**
     * Single-entry current-user cache for [clientManager], keyed by the
     * current user's org/user ID pair.
     *
     * Holds at most one `(key, manager)` pair, not a per-account map: an A
     * -> B -> A user-switch sequence does not retain A's manager across the
     * trip through B, it replaces A with B and then constructs a new
     * manager when A becomes current again. The tradeoff: an access
     * pattern that rapidly alternates the current user gets no caching
     * benefit (every access is a miss). Not a regression, since that
     * pattern paid the full IPC cost before this cache existed too.
     */
    @Volatile
    private var cachedClientManager: Pair<String, ClientManager>? = null

    /**
     * Returns a manager bound to the user who is current at the time of access,
     * or null when there is no current user. Retaining the returned manager
     * retains that user's identity even if the application later switches
     * users.
     *
     * The manager is cached per current-user identity to avoid re-resolving the
     * AccountManager-backed account on every access; the cache is invalidated
     * whenever the current user's identity changes.
     *
     * Uses [UserAccountManager.getCachedCurrentUser] rather than
     * `getCurrentUser()` for the identity lookup: `getCurrentUser()`
     * unconditionally re-resolves the current account via `AccountManager`
     * on every call, which would reintroduce exactly the IPC this cache
     * exists to avoid. `cachedCurrentUser` only cares about identity
     * (org/user ID) to compute the cache key, so its possibly-stale OAuth
     * fields are fine here; `storeCurrentUserInfo` invalidates this
     * underlying cache on every user switch, so the identity itself is
     * never stale across a switch.
     */
    val clientManager: ClientManager?
        get() {
            val user = userAccountManager.cachedCurrentUser ?: return null
            return resolveClientManager(user)
        }

    /**
     * Resolves (and caches) the [ClientManager] bound to [user]'s identity.
     * Shared by [clientManager] and [getRestClient], which each obtain
     * [user] from a different identity source: [clientManager] re-resolves
     * "who is current" itself via `cachedCurrentUser`, while [getRestClient]
     * derives it from an [Account] it already read once, so the two callers
     * never perform two independent current-user resolutions within the
     * same request.
     */
    private fun resolveClientManager(user: UserAccount): ClientManager? {
        val key = "${user.orgId}/${user.userId}"
        cachedClientManager?.let { (cachedKey, manager) ->
            if (cachedKey == key) return manager
        }
        /*
         * Check-then-act, not atomic: concurrent callers can both miss here
         * and each construct their own ClientManager, with the last write to
         * cachedClientManager winning. @Volatile only guarantees the write is
         * visible to other threads, not that this read-then-write is
         * exclusive. Accepted as benign — the losing manager is simply
         * discarded, not left in an inconsistent state — rather than paying
         * for a lock on this hot path.
         */
        val manager = ClientManager(appContext, user).takeIf { it.account != null } ?: return null
        cachedClientManager = key to manager
        return manager
    }

    /**
     * Returns an authenticated client for the current user or starts login when
     * no persisted account is current. If the current account cannot produce a
     * valid user and client, removes that exact corrupt account and completes
     * the normal logout, account-switching, or login flow without invoking
     * [restClientCallback].
     *
     * Called from `SalesforceActivityDelegate.onResume()`, so this is on the
     * Activity-resume hot path; it goes through [clientManager] rather than
     * constructing a `ClientManager` directly so repeated resumes for the
     * same current user reuse the cached instance instead of re-resolving
     * the account via `AccountManager` on every resume. Passes the already-
     * built [user] into `ClientManager`'s package-private
     * [UserAccount]-accepting `peekRestClient` overload (via the module-
     * internal `peekRestClientWithResolvedUser` bridge in
     * `ClientManagerInternal.kt`) rather than its public no-arg overload,
     * which would otherwise re-decrypt a second [UserAccount] from the same
     * [Account] on every call.
     */
    fun getRestClient(
        activityContext: Activity,
        restClientCallback: RestClientCallback,
    ) {

        /*
         * Resolve identity once (account, then the user built from that
         * exact account) rather than reading userAccountManager.currentAccount
         * and clientManager separately: each independently re-resolves "who
         * is current," so reading them apart could observe two different
         * users if the current user switches in between, delivering one
         * user's client while logging out the other's (stale) account
         * snapshot. Resolving the user from this exact account (rather than
         * from clientManager's own cachedCurrentUser lookup) also preserves
         * the corrupt-account detection below: a malformed account (missing
         * a required field) still resolves to a non-null Account here, so
         * it's still the exact account removed on failure, matching the
         * pre-cache behavior.
         */
        val account = userAccountManager.currentAccount
        val user = account?.let { userAccountManager.buildUserAccount(it) }
        if (account != null) {
            val client = user?.let { resolvedUser ->
                resolveClientManager(resolvedUser)?.peekRestClientWithResolvedUser(resolvedUser)
            }
            if (client == null) {
                w(TAG, "Removing a corrupt current account that cannot create a REST client")
                logout(
                    account = account,
                    frontActivity = activityContext,
                    showLoginPage = true,
                    reason = CORRUPT_STATE_MSDK,
                )
                return
            }
            restClientCallback.authenticatedRestClient(client)
            return
        }

        val loginIntent = Intent(activityContext, loginActivityClass).apply {
            setPackage(activityContext.packageName)
            flags = FLAG_ACTIVITY_SINGLE_TOP
        }

        // LoginActivity completes through SDK broadcasts rather than an
        // Activity result. Starting for result keeps the caller's task alive
        // so its receivers remain registered while login is displayed.
        activityContext.startActivityForResult(loginIntent, 0)
    }

    /** Returns a client that carries no persisted user credentials. */
    fun getUnauthenticatedRestClient() = RestClient(
        RestClient.UnauthenticatedClientInfo(),
        null,
        DEFAULT,
        null,
    )

    /** Callback used by [getRestClient]. */
    fun interface RestClientCallback {
        fun authenticatedRestClient(client: RestClient)
    }

    /**
     * Displays developer support for a specified Android activity.
     *
     * @param frontActivity The Android activity to chose developer support
     * features for and display the dialog
     */
    fun showDevSupportDialog(frontActivity: Activity?) {
        if (!isDevSupportEnabled() || frontActivity == null) return

        runCatching {
            devActionsDialog?.dismiss()
        }

        CoroutineScope(Main).launch {
            val devActions = getDevActions(frontActivity)
            val devActionHandlers = devActions.values.toTypedArray<DevActionHandler>()

            devActionsDialog = AlertDialog.Builder(
                frontActivity,
                if (isDarkTheme)
                    SalesforceSDK_AlertDialog_Dark
                else
                    SalesforceSDK_AlertDialog
            ).setItems(
                devActions.keys.toTypedArray<String>()
            ) { _, which: Int ->
                devActionHandlers[which].onSelected()
                devActionsDialog = null
            }.setOnCancelListener {
                devActionsDialog = null
            }.setTitle(
                sf__dev_support_title
            ).create().also { dialog ->
                dialog.show()
            }
        }
    }

    /**
     * Builds developer support actions for the developer support dialog.
     *
     * @param frontActivity The Android activity to chose developer support
     * features for
     * @return map of title to dev actions handlers to display
     */
    @VisibleForTesting(otherwise = PROTECTED)
    open fun getDevActions(frontActivity: Activity): Map<String, DevActionHandler> {
        val actions = mutableMapOf(
            "Show dev info" to object : DevActionHandler {
                override fun onSelected() {
                    frontActivity.startActivity(
                        Intent(
                            frontActivity,
                            DevInfoActivity::class.java
                        )
                    )
                }
            },
            "Login Options" to object : DevActionHandler {
                override fun onSelected() {
                    frontActivity.startActivity(
                        Intent(
                            frontActivity,
                            LoginOptionsActivity::class.java
                        )
                    )
                }
            },
        )

        // Do not show Logout or Switch User options in Dev menu on the Login screen or if there is no user(s).
        if (frontActivity !is LoginActivity && userAccountManager.cachedCurrentUser != null) {
            actions["Logout"] = object : DevActionHandler {
                override fun onSelected() {
                    logout(frontActivity = frontActivity, reason = LogoutReason.USER_LOGOUT)
                }
            }

            actions["Switch User"] = object : DevActionHandler {
                override fun onSelected() {
                    appContext.startActivity(Intent(
                        appContext,
                        accountSwitcherActivityClass
                    ).apply {
                        flags = FLAG_ACTIVITY_NEW_TASK
                    })
                }
            }

            /*
             * Debug-only helper: proactively drive the SDK's standard
             * token-refresh path so developers can observe Refresh Token
             * Rotation (RTR) state update in the dev info screen without
             * waiting for the access token to expire naturally. This whole
             * menu is only shown when isDevSupportEnabled() is true (debug
             * builds by default).
             */
            actions["Force Token Refresh"] = object : DevActionHandler {
                override fun onSelected() {
                    val user = userAccountManager.currentUser ?: return
                    CoroutineScope(Default).launch {
                        val message = forceTokenRefresh(user)
                        withContext(Main) {
                            Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }

        return actions
    }

    /**
     * Drives the SDK's standard token-refresh path for [user] so developers
     * can observe Refresh Token Rotation (RTR) state update in the dev info
     * screen without waiting for the access token to expire naturally. Backs
     * the debug-only "Force Token Refresh" dev action.
     *
     * @param user The user whose access token should be refreshed.
     * @param restClient The REST client to refresh, or null to construct a
     * manager bound to [user] and resolve its client. Tests can supply a mock
     * to avoid a network call.
     * @return A human-readable result message suitable for a Toast. Never
     * throws; an unavailable user/client or refresh failure is returned as a
     * failure message.
     */
    @VisibleForTesting(otherwise = PRIVATE)
    internal fun forceTokenRefresh(
        user: UserAccount,
        restClient: RestClient? = null
    ): String = try {
        /*
         * Deliberately does not go through the clientManager cache: that
         * cache is bound to userAccountManager.currentUser, but the debug
         * action this backs lets a developer force-refresh a non-current
         * user's token, so this must resolve fresh for the exact [user]
         * passed in rather than reusing whichever account is cached.
         */
        val resolvedClient = restClient ?: ClientManager(appContext, user).peekRestClient()
        if (resolvedClient == null) {
            "Token refresh failed: user is unavailable"
        } else {
            resolvedClient.refreshAccessToken()
            "Token refresh complete — check RTR section in dev info"
        }
    } catch (ex: Exception) {
        e(TAG, "Force Token Refresh failed", ex)
        "Token refresh failed: ${ex.message ?: ex.javaClass.simpleName}"
    }

    /** Information to display in the developer support dialog */
    open val devSupportInfo: DevSupportInfo
        // Reads the deprecated isIDPLoginFlowEnabled flag until it is removed in 15.0.
        get() {
            val userList = userAccountManager.authenticatedUsers?.joinToString(separator = ",\n") {
                "${it.displayName} (${it.username})"
            }
            val basicInfo = listOf(
                "SDK Version" to SDK_VERSION,
                "App Type" to appType,
                "User Agent" to userAgent,
                "Authenticated Users" to (userList ?: "None"),
            )
            val authConfig = listOf(
                "Use Web Server Authentication" to "$_useWebServerAuthentication",
                "Use Hybrid Authentication Token" to "$useHybridAuthentication",
                "Use DPoP" to "$useDPoP",
                "Force Advanced Authentication" to "$_forceAdvancedAuthentication",
                "Use Ephemeral Session for Advanced Authentication" to "$useEphemeralSessionForAdvancedAuth",
                "My Domain Browser Login Enabled" to "$isBrowserLoginEnabled",
                "IDP Enabled" to "$isIDPLoginFlowEnabled",
                "Identity Provider" to "$isIdentityProvider",
            )

            val currentUser = userAccountManager.cachedCurrentUser
            return DevSupportInfo(
                basicInfo,
                authConfig,
                getBootConfig(appContext),
                currentUser,
                getRuntimeConfig(appContext),
            ).apply {
                /*
                 * Surface Refresh Token Rotation (RTR) state so developers can
                 * verify whether RTR is active for the current user's session and
                 * when the token last rotated.
                 */
                additionalSections.add(
                    DevSupportInfo.parseRtrSection(
                        currentUser = currentUser,
                        rtrActive = currentUser != null && isUserFeatureRegistered(Features.FEATURE_RTR, currentUser),
                    )
                )
                additionalSections.add(
                    DevSupportInfo.parseAppAttestationSection(
                        appAttestationClient = appAttestationClientIfEnabled,
                        currentUser = currentUser,
                        aaFeatureActive = currentUser != null && isUserFeatureRegistered(Features.FEATURE_APP_ATTESTATION, currentUser),
                    )
                )
            }
        }

    /** Sends the logout completed intent */
    private fun sendLogoutCompleteIntent(logoutReason: LogoutReason, userAccount: UserAccount?) =
        appContext.sendBroadcast(Intent(
            LOGOUT_COMPLETE_INTENT_ACTION
        ).apply {
            setPackage(appContext.packageName)
            putExtra(LOGOUT_REASON_KEY, logoutReason.toString())
            userAccount?.let { userAccount ->
                putExtra(USER_ACCOUNT_KEY, userAccount.toBundle())
            }
        })

    /**
     * Sends the cleanup intent for the specified user account.
     * @param userAccount The user account to cleanup for
     */
    private fun sendCleanupIntent(
        userAccount: UserAccount?
    ) = appContext.sendBroadcast(
        Intent(CLEANUP_INTENT_ACTION).apply {
            setPackage(appContext.packageName)
            putExtra(
                PROCESS_ID_KEY,
                PROCESS_ID
            )
            userAccount?.let { userAccount ->
                putExtra(
                    USER_ACCOUNT_KEY,
                    userAccount.toBundle()
                )
            }
        }
    )

    private inner class CleanupReceiver : BroadcastReceiver() {
        override fun onReceive(
            context: Context,
            intent: Intent
        ) {
            if (intent.action == CLEANUP_INTENT_ACTION && intent.getStringExtra(PROCESS_ID_KEY) != PROCESS_ID) {
                cleanUp(intent.getBundleExtra(USER_ACCOUNT_KEY)?.let { bundle ->
                    UserAccount(bundle)
                })
            }
        }
    }

    /**
     * An action handler in the developer support dialog.
     */
    interface DevActionHandler {

        /** Called when the action is selected */
        fun onSelected()
    }

    /** Indicates if the application consuming the SDK is debuggable. */
    internal open val isDebugBuild
        get() = appContext.applicationInfo.flags and FLAG_DEBUGGABLE != 0


    /**
     * Indicates if the The Salesforce Mobile SDK user interface dark theme is
     * enabled. It defaults to Android's dark theme enablement if a Salesforce
     * Mobile SDK theme is not set.
     *
     * The value is not persistent across instances of Salesforce SDK Manager
     *
     * @see [theme]
     * @return The enabled Salesforce Mobile SDK user interface theme
     */
    val isDarkTheme: Boolean
        get() = when (theme) {
            SYSTEM_DEFAULT ->
                appContext.resources.configuration.uiMode and UI_MODE_NIGHT_MASK == UI_MODE_NIGHT_YES

            else -> theme == DARK
        }

    /**
     * Sets the system status and navigation bars to the light theme without
     * regard to the system theme.  This is useful when the background is light
     * even when dark theme is enabled.
     *
     * @param activity The activity
     */
    open fun setViewNavigationVisibility(activity: Activity) {
        if (!isDarkTheme || activity.javaClass.name == loginActivityClass.name) {
            /*
             * This covers the case where OS dark theme is true, but app has
             * disabled.
             */
            runCatching {
                activity.window?.insetsController?.setSystemBarsAppearance(
                    APPEARANCE_LIGHT_STATUS_BARS,
                    APPEARANCE_LIGHT_STATUS_BARS
                )
            }
        }
    }

    /**
     * Determines whether the device has a compact screen.
     * Taken directly from https://developer.android.com/guide/topics/large-screens/large-screen-cookbook#kotlin
     */
    open fun compactScreen(activity: Activity): Boolean {
        val metrics = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(activity)
        val width = metrics.bounds.width()
        val height = metrics.bounds.height()
        val density = activity.resources.displayMetrics.density
        val windowSizeClass = WindowSizeClass.compute(width / density, height / density)

        return windowSizeClass.windowWidthSizeClass == WindowWidthSizeClass.COMPACT ||
                windowSizeClass.windowHeightSizeClass == WindowHeightSizeClass.COMPACT
    }

    override fun onPause(owner: LifecycleOwner) {
        super.onPause(owner)

        (screenLockManager as ScreenLockManager?)?.onAppBackgrounded()

        // Publish analytics one-time on app background, if enabled.
        if (SalesforceAnalyticsManager.analyticsPublishingType() == PublishOnAppBackground) {
            enqueueAnalyticsPublishWorkRequest(
                appContext
            )
        }

        (biometricAuthenticationManager as? BiometricAuthenticationManager)?.onAppBackgrounded()

        // Hide the Salesforce Mobile SDK "Show Developer Support" notification
        activityForDeveloperSupport?.let {
            hideDeveloperSupportNotification(it)
        }
    }

    /**
     * Determines the target account (or null for all users) for foreground push
     * re-registration based on [PushService.foregroundRegistrationMode].
     *
     * Returns null when re-registration should be skipped entirely (i.e.
     * [PushService.PushNotificationForegroundRegistrationMode.CURRENT_USER] is set
     * but there is no current user).
     */
    @VisibleForTesting
    internal fun foregroundPushRegistrationTarget(): ForegroundPushTarget? =
        when (PushService.foregroundRegistrationMode) {
            PushService.PushNotificationForegroundRegistrationMode.ALL_USERS ->
                ForegroundPushTarget(account = null)
            PushService.PushNotificationForegroundRegistrationMode.CURRENT_USER ->
                userAccountManager.currentUser?.let { ForegroundPushTarget(account = it) }
        }

    /** Holds the resolved account argument for foreground push re-registration. */
    @VisibleForTesting
    internal data class ForegroundPushTarget(val account: UserAccount?)

    override fun onResume(owner: LifecycleOwner) {
        super.onResume(owner)

        (screenLockManager as ScreenLockManager?)?.onAppForegrounded()
        (biometricAuthenticationManager as? BiometricAuthenticationManager)?.onAppForegrounded()

        // Review push-notifications registration on foreground, if enabled.
        if (pushNotificationsRegistrationType == ReRegistrationOnAppForeground) {
            val target = foregroundPushRegistrationTarget() ?: return@onResume
            register(
                context = appContext,
                account = target.account,
                recreateKey = false
            )
        }

        // Display the Salesforce Mobile SDK "Show Developer Support" notification
        if (activityForDeveloperSupport != null) {
            showDeveloperSupportNotification(
                activityForDeveloperSupport
            )
        }
    }

    companion object {

        /**
         * The instance of the SalesforceSDKManager to use for this process
         * TODO: Remove the suppress lint annotation once the Android context is no longer retained.
         */
        @JvmField
        @SuppressLint("StaticFieldLeak")
        protected var INSTANCE: SalesforceSDKManager? = null

        /** The current version of this SDK */
        const val SDK_VERSION = "14.1.0.dev"

        /**
         * An intent action meant for instances of Salesforce SDK manager
         * residing in other processes ordering them to clean up in-memory
         * caches
         */
        private const val CLEANUP_INTENT_ACTION = "com.salesforce.CLEANUP"

        /** The process id key for broadcast intents */
        private const val PROCESS_ID_KEY = "processId"

        /** The unique per-process id added to broadcast intents to prevent self-processing */
        private val PROCESS_ID = randomUUID().toString()

        /** The user account key for broadcast intents  */
        internal const val USER_ACCOUNT_KEY = "userAccount"

        /** An intent action indicating logout was completed */
        const val LOGOUT_COMPLETE_INTENT_ACTION = "com.salesforce.LOGOUT_COMPLETE"

        /** Key for Logout Reason sent with the logout intent */
        internal const val LOGOUT_REASON_KEY = "logout_reason"

        /** The default app name */
        private const val DEFAULT_APP_DISPLAY_NAME = "Salesforce"

        /** The name for the encryption key */
        private const val INTERNAL_ENTROPY = "6cgs4f"

        /** The logging tag */
        private const val TAG = "SalesforceSDKManager"

        /** The app's AILTN name used by the analytics framework */
        @JvmField
        protected var AILTN_APP_NAME: String? = null

        /** The instance of the SalesforceSDKManager to use for this process */
        @JvmStatic // This removes the `Companion` reference in in Java code
        @Suppress("NON_FINAL_MEMBER_IN_OBJECT") // This allows Java subtypes to override this property without an inspector warning
        open fun getInstance() = INSTANCE ?: throw RuntimeException("Apps must call SalesforceSDKManager.init() first.")

        /** Allow Kotlin subclasses to set themselves as the instance. */
        @Suppress("unused")
        @JvmSynthetic
        fun setInstance(subclass: SalesforceSDKManager) {
            INSTANCE = subclass
        }

        /**
         * Indicates if a Salesforce SDK manager instance is initialized.
         * @return true if SalesforceSDKManager has been initialized already
         */
        @JvmStatic
        fun hasInstance() = INSTANCE != null

        /** Returns the app's AILTN name used by the analytics framework */
        @JvmStatic
        var ailtnAppName: String?
            get() = AILTN_APP_NAME
            set(appName) {
                if (!isEmpty(appName)) AILTN_APP_NAME = appName
            }

        /**
         * An initializer for the Salesforce mobile SDK.
         * @param context The Android context
         * @param mainActivity The app's main activity class
         * @param loginActivity The app login activity class
         * @param googleCloudProjectNumber The numeric Google Cloud project
         * number for Google Play Integrity API and Salesforce App Attestation,
         * or null to leave App Attestation unconfigured; not the string
         * project ID
         */
        private fun init(
            context: Context,
            mainActivity: Class<out Activity>,
            loginActivity: Class<out Activity>? = null,
            nativeLoginActivity: Class<out Activity>? = null,
            googleCloudProjectNumber: Long? = null,
        ) {
            if (INSTANCE == null) {
                INSTANCE = SalesforceSDKManager(
                    context,
                    mainActivity,
                    loginActivity,
                    nativeLoginActivity,
                    googleCloudProjectNumber,
                )
                // Hydrate after INSTANCE is set — UserAccountManager.getInstance() checks
                // SalesforceSDKManager.getInstance() internally, which requires INSTANCE != null.
                INSTANCE?.hydratePerUserFeatures()
            }
            initInternal(context)
            EventsObservable.get().notifyEvent(
                AppCreateComplete
            )
        }

        /**
         * An internal initializer for the Salesforce mobile SDK.
         *
         * For internal use by Salesforce mobile SDK or by subclasses of
         * Salesforce SDK manager.
         *
         * @param context The Android context
         */
        @JvmStatic
        // Auto-wires the deprecated IDP login flow from MDM config until it is removed in 15.0.
        fun initInternal(context: Context) {

            // Upgrades to the latest version
            SalesforceSDKUpgradeManager.getInstance().upgrade()

            // Initializes the HTTP client
            HttpAccess.init(context)

            /*
             * The shared App Attestation client starts asynchronous Google Play
             * Integrity Token Provider preparation independently of
             * appAttestationEnabled. SDK initialization does not wait for
             * Google Play Integrity Token Provider preparation to complete.
             */
            INSTANCE?.startAppAttestationWarmup()

            // Enables IDP login flow if it's set through MDM
            val runtimeConfig = getRuntimeConfig(context)
            val idpAppPackageName = runtimeConfig.getString(IDPAppPackageName)
            if (!isEmpty(idpAppPackageName)) {
                INSTANCE?.setIDPAppPackageName(idpAppPackageName)
            }

            // Set up developer support
            setupDeveloperSupport(context)
        }

        /**
         * Initializes required components. Native apps must call one overload
         * of this method before using the Salesforce Mobile SDK.
         *
         * @param context The Android context
         * @param mainActivity The app's main activity class
         */
        @Suppress("NON_FINAL_MEMBER_IN_OBJECT")
        @JvmStatic
        open fun initNative(
            context: Context,
            mainActivity: Class<out Activity>
        ) = init(
            context,
            mainActivity,
            LoginActivity::class.java
        )

        /**
         * Initializes required components. Native apps must call one overload
         * of this method before using the Salesforce Mobile SDK.
         *
         * @param context The Android context
         * @param mainActivity The app's main activity class
         * @param loginActivity The app's login activity
         */
        fun initNative(
            context: Context,
            mainActivity: Class<out Activity>,
            loginActivity: Class<out Activity>
        ) = init(
            context,
            mainActivity,
            loginActivity,
        )

        /**
         * Initializes required components. Native apps must call one overload
         * of this method before using the Salesforce Mobile SDK.
         *
         * @param context The Android context
         * @param mainActivity The app's main activity class
         * @param loginActivity The app's login activity
         * @param nativeLoginActivity The app's native login activity
         */
        fun initNative(
            context: Context,
            mainActivity: Class<out Activity>,
            loginActivity: Class<out Activity>? = null,
            nativeLoginActivity: Class<out Activity>,
        ) = init(
            context,
            mainActivity,
            loginActivity,
            nativeLoginActivity,
        )

        /**
         * Initializes required components with Salesforce App Attestation
         * enabled. Native apps must call one overload of this method before
         * using the Salesforce Mobile SDK.
         *
         * @param context The Android context
         * @param mainActivity The app's main activity class
         * @param googleCloudProjectNumber The numeric Google Cloud project
         * number for Google Play Integrity API and Salesforce App Attestation;
         * not the string Google Cloud project ID
         */
        @JvmStatic
        fun initNative(
            context: Context,
            mainActivity: Class<out Activity>,
            googleCloudProjectNumber: Long,
        ) = init(
            context,
            mainActivity,
            LoginActivity::class.java,
            googleCloudProjectNumber = googleCloudProjectNumber,
        )

        /**
         * Sets up an Android activity lifecycle callback to maintain the app's
         * authenticated Android activity reference used when developer support
         * is enabled.
         *
         * @param context Either of the Android app context or an activity
         * context
         */
        private fun setupDeveloperSupport(context: Context) {

            // Resolve the Android application object from the provided context.
            val application = when (context) {
                is Application -> context
                is Activity -> context.application
                else -> null
            }

            // Guards
            val salesforceSDKManager = getInstance()
            if (!salesforceSDKManager.isDevSupportEnabled() || application == null || salesforceSDKManager.activityLifecycleCallbacksForDeveloperSupport != null || salesforceSDKManager.showDeveloperSupportBroadcastIntentReceiver != null)
                return

            /*
             * Register an Android activity lifecycle listener to update the
             * authenticated Android activity at appropriate activity lifecycle
             * events.
             */
            val activityLifecycleCallbacks: ActivityLifecycleCallbacks = object : ActivityLifecycleCallbacks {
                override fun onActivityCreated(
                    activity: Activity,
                    savedInstanceState: Bundle?
                ) {
                    /* Intentionally Blank */
                }

                override fun onActivityStarted(activity: Activity) {
                    /* Intentionally Blank */
                }

                override fun onActivityResumed(activity: Activity) {
                    salesforceSDKManager.updateDeveloperSupportForActivityLifecycle(
                        authenticatedActivity = activity,
                        lifecycleActivity = activity,
                    )
                }

                override fun onActivityPaused(activity: Activity) {
                    /* Intentionally Blank */
                }

                override fun onActivityStopped(activity: Activity) {
                    /* Intentionally Blank */
                }

                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
                    /* Intentionally Blank */
                }

                override fun onActivityDestroyed(activity: Activity) {
                    /* Intentionally Blank */
                }
            }
            application.registerActivityLifecycleCallbacks(activityLifecycleCallbacks)
            salesforceSDKManager.activityLifecycleCallbacksForDeveloperSupport = activityLifecycleCallbacks

            // Register an Android broadcast intent receiver to respond to the show developer support notification.
            val showDeveloperSupportBroadcastIntentReceiver: BroadcastReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    salesforceSDKManager.showDevSupportDialog(
                        salesforceSDKManager.activityForDeveloperSupport
                    )
                }
            }
            registerReceiver(
                application,
                showDeveloperSupportBroadcastIntentReceiver,
                IntentFilter(BROADCAST_INTENT_ACTION_SHOW_DEVELOPER_SUPPORT),
                RECEIVER_EXPORTED
            )
            salesforceSDKManager.showDeveloperSupportBroadcastIntentReceiver = showDeveloperSupportBroadcastIntentReceiver
        }

        /**
         * Encrypts the provided data with the provided key.
         *
         * @param data The data to be encrypted
         * @param key The encryption key to use
         * @return The encrypted data
         */
        @JvmStatic
        fun encrypt(
            data: String?,
            key: String?
        ): String? = if (data == null || key == null) null else Encryptor.encrypt(data, key)

        /** The active encryption key */
        @JvmStatic
        val encryptionKey: String
            get() = getEncryptionKey(INTERNAL_ENTROPY)

        /**
         * Decrypts the provided data with the provided key.
         *
         * @param data The data to be decrypted
         * @param key  The encryption key to use
         * @return The decrypted data
         */
        @JvmStatic
        fun decrypt(
            data: String?,
            key: String?
        ): String? = if (data == null || key == null) null else Encryptor.decrypt(data, key)
    }

    /**
     * Fetches the authentication configuration, if required.
     *
     * @param httpAccess The HTTP access to use for API integration.  Defaults
     * to null to use the default HTTP access.  This parameter is intended for
     * testing purposes only and should not be used in release builds.
     * @param loginServerUrl Optional override for the login server URL whose
     * authentication configuration should be fetched.  Defaults to null which
     * uses the [LoginServerManager]'s currently selected server.  Callers
     * driving a transient server (e.g., a Welcome Discovery My Domain that is
     * intentionally not persisted to the server list) should pass the
     * transient URL here so browser login and app attestation are configured
     * for the right server.
     * @param completion An optional function to invoke at the end of the action
     */
    internal fun fetchAuthenticationConfiguration(
        httpAccess: HttpAccess? = null,
        loginServerUrl: String? = null,
        completion: (() -> Unit),
    ) = CoroutineScope(Default).launch {
        // If this takes more than five seconds it can cause Android's application not responding report.
        withTimeoutOrNull(5000L.milliseconds) {
            val loginServer = (loginServerUrl ?: loginServerManager.selectedLoginServer.url).trim()
            val isInvalidServer = !isHttpsUrl(loginServer) || loginServer.toHttpUrlOrNull() == null

            val apiHostName = when {
                loginServer == WELCOME_LOGIN_URL || isInvalidServer -> {
                    // The Welcome Discovery host and malformed servers are never forced into advanced authentication
                    setBrowserLoginEnabled(
                        browserLoginEnabled = false,
                        shareBrowserSessionEnabled = false
                    )

                    // Disable Salesforce App Attestation for login servers that are not My Domain servers.
                    null
                }
                LoginServerManager.isPoolServer(loginServer) -> {
                    // Standard login servers have no auth-config to source a shared-session value from, so
                    // browser login is gated solely on the force flag and shared session stays false.
                    setBrowserLoginEnabled(
                        browserLoginEnabled = _forceAdvancedAuthentication,
                        shareBrowserSessionEnabled = false
                    )

                    // Disable Salesforce App Attestation for login servers that are not My Domain servers.
                    null
                }
                else -> getMyDomainAuthConfig(httpAccess, loginServer).let { authConfig ->
                    setBrowserLoginEnabled(
                        browserLoginEnabled = _forceAdvancedAuthentication || (authConfig?.isBrowserLoginEnabled ?: false),
                        shareBrowserSessionEnabled = authConfig?.isShareBrowserSessionEnabled ?: false
                    )

                    // Consider enabling Salesforce App Attestation for login servers that are My Domain servers.
                    loginServer.toUri().host
                }
            }

            val client = appAttestationClient
            ensureActive()
            client?.apiHostName = apiHostName
        }

        ensureActive()
        completion.invoke()
    }
}
