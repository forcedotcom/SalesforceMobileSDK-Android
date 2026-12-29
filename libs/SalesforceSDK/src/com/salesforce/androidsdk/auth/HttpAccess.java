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
package com.salesforce.androidsdk.auth;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;

import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import com.salesforce.androidsdk.accounts.UserAccount;
import com.salesforce.androidsdk.app.Features;
import com.salesforce.androidsdk.app.SalesforceSDKManager;
import com.salesforce.androidsdk.util.SalesforceSDKLogger;

import org.conscrypt.Conscrypt;

import java.io.IOException;
import java.security.KeyStore;
import java.security.Provider;
import java.security.Security;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import okhttp3.ConnectionSpec;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Generic HTTP Access layer - used internally by {@link com.salesforce.androidsdk.rest.RestClient}
 * and {@link OAuth2}. This class watches network changes as well.
 */
public class HttpAccess {

    // Timeouts.
    public static final int CONNECT_TIMEOUT = 60;
    public static final int READ_TIMEOUT = 20;

    // User agent header name.
	private static final String USER_AGENT = "User-Agent";

    private String userAgent;
    // Volatile: reset (without taking this instance's monitor) by setBundledConscryptEnabled, which holds the class monitor.
    private volatile OkHttpClient okHttpClient;

    // Connection manager.
    private final ConnectivityManager conMgr;

    private static final String TAG = "HttpAccess";

    // Singleton instance.
    public static HttpAccess DEFAULT;

    // Whether MSDK's clients use the bundled Conscrypt TLS provider (see setBundledConscryptEnabled).
    private static volatile boolean bundledConscryptEnabled = true;

    // Whether the bundled provider is also installed process-wide (see setBundledConscryptProcessWide).
    private static volatile boolean bundledConscryptProcessWide = true;

    // Socket factories created from the bundled provider, so tests can assert what a client was configured with.
    private static final Set<SSLSocketFactory> BUNDLED_SOCKET_FACTORIES =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    // Socket factories created by the explicit device-provider fallback (tests only).
    private static final Set<SSLSocketFactory> DEVICE_SOCKET_FACTORIES =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    // Test seam: makes the bundled TLS setup fail, to exercise the fallback to the device's provider.
    @VisibleForTesting
    static volatile boolean forceBundledSetupFailure = false;

    /** Test hook: fail after the bundled socket factory was created, while configuring the client. */
    @VisibleForTesting
    static volatile boolean forceBundledConfigureFailure = false;

    // False until the SDK initializes HttpAccess or creates its first client builder. Settings changes made before
    // that point never install the provider process-wide, so an app that opts out of the process-wide install
    // (or of Conscrypt) early cannot leave other libraries holding factories from a provider promoted in between.
    private static volatile boolean processWidePromotionAllowed = false;

    /** Test hook: simulates the state before the SDK initialized HttpAccess; returns the previous value. */
    @VisibleForTesting
    static boolean setProcessWidePromotionAllowed(boolean allowed) {
        final boolean previous = processWidePromotionAllowed;
        processWidePromotionAllowed = allowed;
        return previous;
    }

    /** Test hook: runs between a successful scoped setup and the promotion decision, while the lock is held. */
    @VisibleForTesting
    static volatile Runnable afterScopedSetupHook = null;

    // True after a scoped setup failure withdrew the provider. While set, nothing installs it again (init, settings
    // changes, other triggers): only a later successful scoped setup, which proves the provider works end to end,
    // clears it. A factory-only trial is not enough, it does not exercise the step that failed.
    private static volatile boolean providerWithdrawnByFailure = false;

    /** Test hook: clears the withdrawn-by-failure state; returns the previous value. */
    @VisibleForTesting
    static boolean setProviderWithdrawnByFailure(boolean withdrawn) {
        final boolean previous = providerWithdrawnByFailure;
        providerWithdrawnByFailure = withdrawn;
        return previous;
    }

    // Bundled Conscrypt provider; created lazily.
    private static Provider conscryptProvider;

    // Outcome of the most recent client builder setup: true if the last builder was configured with the bundled
    // provider, false if it fell back to the device's provider. Reset when the app opts out. Reported as feature
    // flag CS. It is a global flag, not a per-client property.
    private static volatile boolean bundledConscryptInUse = false;

    /**
     * Enables or disables the TLS stack bundled with the SDK (Conscrypt) for MSDK's own
     * OkHttp clients. It is enabled by default: it adds the hybrid post-quantum key
     * exchange X25519MLKEM768 to TLS 1.3 connections, which the device's TLS provider
     * does not offer on current Android versions. Pass false to opt out and use the
     * device's TLS provider.
     * <p>
     * Applies to clients created by {@link #createNewClientBuilder()} after the call, so
     * call it before the first {@link #init(Context)} or client builder creation, which can happen
     * before {@code Application.onCreate} (for example when a ContentProvider initializes the SDK).
     * Called later, it does not reconfigure most clients that already exist: cached
     * {@code RestClient} clients keep the bundled provider until their caches are cleared
     * ({@code RestClient.clearCaches}, which happens at that user's logout). The SDK's own
     * client used for OAuth calls (token refresh, revoke, identity) is rebuilt on its next use.
     * Certificate validation still uses the platform's default trust manager (system and
     * user CAs, network security configuration). If the bundled provider cannot be
     * initialized, clients silently use the device's TLS provider.
     * <p>
     * Disabling also disables the process-wide installation, see
     * {@link #setBundledConscryptProcessWide(boolean)}.
     *
     * @param enabled False to opt out of the bundled Conscrypt provider.
     */
    public static synchronized void setBundledConscryptEnabled(boolean enabled) {
        final boolean changed = bundledConscryptEnabled != enabled;
        bundledConscryptEnabled = enabled;
        if (!enabled) {
            bundledConscryptInUse = false;
        }
        if (changed && DEFAULT != null) {
            // The shared OAuth client was built with the previous setting: rebuild it on next use.
            DEFAULT.okHttpClient = null;
        }
        updateProcessWideProvider();
    }

    /**
     * Returns the configured setting, not the actual state: it can be true before the SDK is
     * initialized or after the bundled provider failed to initialize (clients then use the
     * device's provider), and false while already cached clients still use the bundled provider.
     *
     * @return True if the app has not opted out of the bundled Conscrypt provider.
     */
    public static boolean isBundledConscryptEnabled() {
        return bundledConscryptEnabled;
    }

    /**
     * @return True if the last client builder was configured with the bundled provider.
     */
    @VisibleForTesting
    static boolean isBundledConscryptInUse() {
        return bundledConscryptInUse;
    }

    /** Restores the scoped-usage state (feature flag CS) that a test saved earlier. */
    @VisibleForTesting
    static void restoreBundledConscryptInUse(boolean inUse) {
        bundledConscryptInUse = inUse;
    }

    /**
     * Controls whether the bundled Conscrypt provider is also installed as the app's top
     * security provider ({@code Security.insertProviderAt(provider, 1)}), so that other
     * libraries in the process that talk to Salesforce directly, without going through
     * {@code RestClient}/{@code HttpAccess}, also get the hybrid post-quantum key
     * exchange. On by default (when the bundled provider is enabled); the provider is
     * installed when {@link #init(Context)} runs or the first client builder is created,
     * never by a call to this method or to {@link #setBundledConscryptEnabled(boolean)}
     * made before that.
     * <p>
     * This changes TLS for every library in the process that creates its connections
     * through the default JSSE providers afterwards, including libraries unrelated to
     * Salesforce. Pass false to keep the bundled provider limited to MSDK's own clients.
     * Call it before the first {@link #init(Context)} or client builder creation, for example early in
     * {@code Application.onCreate} (which can be too late if a ContentProvider initializes the SDK
     * first): connections and factories that were created before the provider is
     * installed keep the provider they were built with. Has no effect while
     * {@link #setBundledConscryptEnabled(boolean)} is false. If another provider named
     * "Conscrypt" is already installed, it is left in place.
     *
     * @param processWide False to keep the bundled provider limited to MSDK's clients.
     */
    public static synchronized void setBundledConscryptProcessWide(boolean processWide) {
        bundledConscryptProcessWide = processWide;
        updateProcessWideProvider();
    }

    /**
     * @return True if the bundled Conscrypt provider is to be installed process-wide.
     */
    public static boolean isBundledConscryptProcessWide() {
        return bundledConscryptProcessWide;
    }

    /**
     * Installs or removes the bundled provider in the process-wide provider list to match
     * the current settings. Installs only once promotion is allowed (after {@link #init(Context)} or the first
     * successful client builder); before that, settings changes never install it. Only ever removes the provider instance MSDK installed.
     * <p>
     * The {@code java.security.Security} registry has no compare-and-remove call, but its
     * writers ({@code insertProviderAt}, {@code addProvider}, {@code removeProvider}) are
     * synchronized on {@code Security.class}. The ownership check and the removal (and the
     * absence check and the insertion) are therefore done while holding that monitor, so
     * a writer going through the public {@code Security} API cannot swap the provider in
     * between and have its replacement removed.
     */
    private static synchronized void updateProcessWideProvider() {
        try {
            if (bundledConscryptEnabled && bundledConscryptProcessWide
                    && processWidePromotionAllowed && !providerWithdrawnByFailure) {
                final Provider provider = getConscryptProvider();
                if (Security.getProvider(provider.getName()) == null) {
                    // Validate that the provider works before promoting it for the whole process.
                    // Done outside the Security lock: it runs provider code.
                    createConscryptSocketFactory(defaultTrustManager());
                    synchronized (Security.class) {
                        // Re-checked under the lock; insertProviderAt itself ignores a same-name provider.
                        if (Security.getProvider(provider.getName()) == null) {
                            Security.insertProviderAt(provider, 1);
                        }
                    }
                }
            } else {
                removeOwnedProvider();
            }
        } catch (Exception | LinkageError e) {
            SalesforceSDKLogger.w(TAG, "Could not update the process-wide Conscrypt provider", e);
        }
        updateFeatureFlags();
    }

    /**
     * Removes the bundled provider from {@code Security} if (and only if) it is the instance MSDK installed.
     * The check and the removal run under the {@code Security.class} monitor that the registry's own
     * writers use, so an app-installed replacement of the same name is never removed.
     */
    private static void removeOwnedProvider() {
        final Provider owned = conscryptProvider;
        if (owned == null) {
            return;
        }
        synchronized (Security.class) {
            if (Security.getProvider(owned.getName()) == owned) {
                Security.removeProvider(owned.getName());
            }
        }
    }

    /** Re-publishes the feature flags from the current state. For tests that change providers directly. */
    @VisibleForTesting
    static void refreshFeatureFlags() {
        updateFeatureFlags();
    }

    /** True if the socket factory was created by the SDK's explicit fallback to a device TLS provider. */
    @VisibleForTesting
    static boolean isDeviceSocketFactory(SSLSocketFactory factory) {
        return DEVICE_SOCKET_FACTORIES.contains(factory);
    }

    /** True if the socket factory was created from the bundled provider by the SDK. */
    @VisibleForTesting
    static boolean isBundledSocketFactory(SSLSocketFactory factory) {
        return BUNDLED_SOCKET_FACTORIES.contains(factory);
    }

    /**
     * Reports the state of the bundled Conscrypt provider in the user agent feature flags
     * ({@link Features#FEATURE_CONSCRYPT_SCOPED} and {@link Features#FEATURE_CONSCRYPT_PROCESS_WIDE}).
     * Does nothing until {@link SalesforceSDKManager} is initialized; the flags are registered
     * by the next call after that (HttpAccess initialization or client creation).
     * <p>
     * {@code CS} is the outcome of the most recent client builder setup: it is set when the last builder was
     * configured with the bundled provider, and cleared when a builder falls back to the device's provider and
     * when the app opts out. It does not describe each client: cached {@code RestClient} clients created earlier keep
     * the TLS configuration they were built with, so after a late opt-out they can still use the bundled provider
     * while {@code CS} is absent.
     * <p>
     * The flags are the state the SDK last observed, refreshed when SDK code runs (settings changes,
     * {@code init}, client creation). If an app removes or replaces the provider through
     * {@code java.security.Security} while clients are cached, requests keep reporting the last observed
     * state until the SDK refreshes it.
     */
    private static synchronized void updateFeatureFlags() {
        if (!SalesforceSDKManager.hasInstance()) {
            return;
        }
        final SalesforceSDKManager sdkManager = SalesforceSDKManager.getInstance();
        final boolean processWide = conscryptProvider != null
                && Security.getProvider(conscryptProvider.getName()) == conscryptProvider;
        if (bundledConscryptInUse) {
            sdkManager.registerUsedAppFeature(Features.FEATURE_CONSCRYPT_SCOPED);
        } else {
            sdkManager.unregisterUsedAppFeature(Features.FEATURE_CONSCRYPT_SCOPED);
        }
        if (processWide) {
            sdkManager.registerUsedAppFeature(Features.FEATURE_CONSCRYPT_PROCESS_WIDE);
        } else {
            sdkManager.unregisterUsedAppFeature(Features.FEATURE_CONSCRYPT_PROCESS_WIDE);
        }
    }

    /**
     * Initializes HttpAccess. Should be called from the application.
     */
    public static synchronized void init(Context app) {
        if (DEFAULT == null) {
            DEFAULT = new HttpAccess(app, null /* user agent will be calculated at request time */);
        }
        processWidePromotionAllowed = true;
        updateProcessWideProvider();
    }

    /**
     * Parameterized constructor.
     *
     * @param app Reference to the application.
     * @param userAgent The user agent to be used with requests.
     */
    public HttpAccess(Context app, String userAgent) {
        this.userAgent = userAgent;

        // Only null in tests.
        if (app == null) {
            conMgr = null;
        } else {

            // Gets the connectivity manager and current network type.
            conMgr = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        }

    }

    /**
     *
     * @return okHttpClient.Builder with appropriate connection spec
     * and user agent interceptor for an authenticated client.
     *
     * @deprecated To be removed in 14.0.  Please use {@link #createNewClientBuilder()} instead.
     */
    @Deprecated
    public OkHttpClient.Builder getOkHttpClientBuilder() {
        return createNewClientBuilder();
    }

    /**
     *
     * @return okHttpClient.Builder with appropriate connection spec
     * and user agent interceptor for an unauthenticated client.
     *
     * @deprecated To be removed in 14.0.  Please use {@link #createNewClientBuilder()} instead.
     */
    @Deprecated
    public OkHttpClient.Builder getUnauthenticatedOkHttpBuilder() {
        return createNewClientBuilder();
    }

    /**
     * Creates a new OkHttp Client Builder with appropriate connection spec
     * and user agent interceptor.
     * <p>
     * The connection spec is OkHttp's {@code MODERN_TLS} with its default TLS versions
     * (TLS 1.3 with TLS 1.2 as a fallback) and deliberately does not pin any version,
     * so TLS 1.3-only endpoints (and TLS 1.3 key exchange groups such as hybrid ML-KEM,
     * offered when the bundled Conscrypt provider is in use) can be negotiated.
     * <p>
     * When the bundled Conscrypt provider is enabled, the builder is configured with it and with the
     * platform's default trust manager. If that trust manager cannot be obtained, this method fails
     * rather than use a different trust policy, so callers that replace the SSL socket factory
     * themselves should still expect it to throw.
     *
     * @return the okHttpClient.Builder
     * @throws IllegalStateException if the platform's default trust manager is unavailable.
     */
    public OkHttpClient.Builder createNewClientBuilder() {
        final OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectionSpecs(Collections.singletonList(ConnectionSpec.MODERN_TLS))
                .connectTimeout(CONNECT_TIMEOUT, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT, TimeUnit.SECONDS)
                .addNetworkInterceptor(new UserAgentInterceptor());
        // One lock for the scoped setup and the promotion decision that follows it. Without it, a builder that
        // succeeded could be overtaken by another builder whose provider-level failure withdraws the provider,
        // and the first would then reinstall it on the strength of a factory-only trial. (The monitor is
        // reentrant: the methods called below are static synchronized on the same class.)
        synchronized (HttpAccess.class) {
            // Creating any builder ends the "before the SDK started using HttpAccess" phase, whether or not
            // bundled Conscrypt is enabled or its setup succeeds, so a later settings change can promote.
            processWidePromotionAllowed = true;
            if (bundledConscryptEnabled) {
                // Not promoted after a failure of the scoped setup: the failure may just have withdrawn
                // the provider, and a factory-only trial could install it again while this builder fell back.
                if (applyBundledConscrypt(builder)) {
                    if (afterScopedSetupHook != null) {
                        afterScopedSetupHook.run();
                    }
                    updateProcessWideProvider();
                }
            } else {
                // Corrects the feature flags if a builder in flight published them before the opt-out.
                updateFeatureFlags();
            }
        }
        return builder;
    }

    /**
     * Configures the builder to use the bundled Conscrypt provider, keeping the platform's
     * default trust manager. Leaves the builder unchanged if the TLS provider cannot be initialized (the device's
     * provider is used instead). Throws {@link IllegalStateException} if the platform trust manager itself is
     * unavailable: the trust policy is never replaced by a lower-priority one.
     */
    private static synchronized boolean applyBundledConscrypt(OkHttpClient.Builder builder) {
        // Re-checked under the lock so that an opt-out cannot be overtaken by a builder in flight.
        if (!bundledConscryptEnabled) {
            bundledConscryptInUse = false;
            updateFeatureFlags();
            return false;
        }
        // The trust policy is selected apart from the TLS provider: if the selected trust manager factory fails,
        // the failure is surfaced to the caller. Falling back to another TLS provider would not help (it uses
        // the same trust manager), and returning an unconfigured builder would let OkHttp's own unqualified
        // trust manager lookup skip the broken factory and select a lower-priority one.
        final X509TrustManager trustManager;
        try {
            trustManager = defaultTrustManager();
        } catch (Exception | LinkageError e) {
            bundledConscryptInUse = false;
            providerWithdrawnByFailure = true;
            removeOwnedProvider();
            updateFeatureFlags();
            SalesforceSDKLogger.e(TAG, "The platform trust manager is unavailable", e);
            throw new IllegalStateException("The platform trust manager is unavailable; not using another trust policy", e);
        }
        boolean succeeded = false;
        try {
            final SSLSocketFactory factory = createConscryptSocketFactory(trustManager);
            if (forceBundledConfigureFailure) {
                throw new IllegalStateException("Bundled client configuration failure forced by a test");
            }
            builder.sslSocketFactory(factory, trustManager);
            bundledConscryptInUse = true;
            providerWithdrawnByFailure = false;
            succeeded = true;
        } catch (Exception | LinkageError e) {
            bundledConscryptInUse = false;
            SalesforceSDKLogger.w(TAG, "Bundled Conscrypt unavailable, using the device TLS provider", e);
            // The bundled provider itself failed: withdraw the process-wide promotion so that
            // independent clients do not keep selecting it while SDK requests recover. Also done when no
            // device provider can be configured, since the builder would then pick the failed provider.
            providerWithdrawnByFailure = true;
            removeOwnedProvider();
            applyDeviceTls(builder, trustManager);
        }
        updateFeatureFlags();
        return succeeded;
    }

    /**
     * Configures the builder explicitly with an SSL context from a TLS provider other than the
     * SDK's bundled Conscrypt, so that the fallback does not depend on the process-wide provider
     * order (the bundled provider may already be installed at position 1). Tries each eligible
     * provider in turn, with the trust manager that was already selected.
     *
     * @return False if no provider could be configured, leaving the builder unchanged.
     */
    private static boolean applyDeviceTls(OkHttpClient.Builder builder, X509TrustManager trustManager) {
        // Security.getProviders(filter) returns null when nothing matches: treat that as an empty search.
        final Provider[] providers = Security.getProviders("SSLContext.TLS");
        if (providers == null) {
            return false;
        }
        for (final Provider provider : providers) {
            if (provider == conscryptProvider) {
                continue;
            }
            try {
                final SSLContext sslContext = SSLContext.getInstance("TLS", provider);
                sslContext.init(null, new TrustManager[]{trustManager}, null);
                final SSLSocketFactory factory = sslContext.getSocketFactory();
                DEVICE_SOCKET_FACTORIES.add(factory);
                builder.sslSocketFactory(factory, trustManager);
                return true;
            } catch (Exception | LinkageError e) {
                // A failure of one candidate (including a linkage error) moves on to the next one.
                SalesforceSDKLogger.w(TAG, "Could not configure TLS provider " + provider.getName(), e);
            }
        }
        return false;
    }

    /**
     * @return A socket factory from an SSL context of the bundled Conscrypt provider that
     * validates certificates with the given trust manager.
     */
    @VisibleForTesting
    static SSLSocketFactory createConscryptSocketFactory(X509TrustManager trustManager) throws Exception {
        if (forceBundledSetupFailure) {
            throw new IllegalStateException("Bundled TLS setup failure forced by a test");
        }
        final SSLContext sslContext = SSLContext.getInstance("TLS", getConscryptProvider());
        sslContext.init(null, new TrustManager[]{trustManager}, null);
        final SSLSocketFactory factory = sslContext.getSocketFactory();
        BUNDLED_SOCKET_FACTORIES.add(factory);
        return factory;
    }

    @VisibleForTesting
    static synchronized Provider getConscryptProvider() {
        if (conscryptProvider == null) {
            conscryptProvider = Conscrypt.newProvider();
        }
        return conscryptProvider;
    }

    /**
     * @return The platform's default trust manager (system and user CAs, network security configuration).
     */
    private static X509TrustManager defaultTrustManager() throws Exception {
        // Looked up while skipping the SDK's own bundled provider instance: it may be at position 1 and
        // its trust manager need not honor the app's network security configuration. A provider of the
        // same name that the app installed is the app's choice and is not skipped. The first remaining
        // provider that offers the algorithm is the one an unqualified lookup would select, so it is the
        // intended trust policy (typically the platform's, which applies the network security configuration).
        // If it cannot initialize, that is an error to surface: trying a lower-priority provider would
        // silently switch SDK requests to a different set of trust anchors. There is no unqualified
        // fallback either (it could select the provider that was excluded).
        final String algorithm = TrustManagerFactory.getDefaultAlgorithm();
        final Provider[] providers = Security.getProviders("TrustManagerFactory." + algorithm);
        if (providers != null) {
            for (final Provider provider : providers) {
                if (provider == conscryptProvider) {
                    continue;
                }
                final TrustManagerFactory factory = TrustManagerFactory.getInstance(algorithm, provider);
                factory.init((KeyStore) null);
                for (final TrustManager trustManager : factory.getTrustManagers()) {
                    if (trustManager instanceof X509TrustManager) {
                        return (X509TrustManager) trustManager;
                    }
                }
                throw new IllegalStateException("No X509TrustManager from the selected provider " + provider.getName());
            }
        }
        throw new IllegalStateException("No X509TrustManager available from a provider other than the SDK's");
    }

    /**
     *
     * @return okHttpClient tied to this HttpAccess - builds one if needed
     */
    public synchronized OkHttpClient getOkHttpClient() {
        if (okHttpClient == null) {
            okHttpClient = createNewClientBuilder().build();
        }
        return okHttpClient;
    }

    /**
     * Returns the status of network connectivity.
     *
     * @return True - if network connectivity is available, False - otherwise.
     */
    public synchronized boolean hasNetwork() {
        boolean isConnected = true;
        if (conMgr != null) {
            final NetworkInfo activeInfo = conMgr.getActiveNetworkInfo();
            if (activeInfo == null || !activeInfo.isConnected()) {
                isConnected = false;
            }
        }
        return isConnected;
    }

    /**
     * Returns the current user agent.
     *
     * @return User agent.
     */
    public String getUserAgent() {
    	return userAgent;
    }

    /**
     * Exception thrown if the device is offline, during an attempted HTTP call.
     */
    public static class NoNetworkException extends IOException {

        private static final long serialVersionUID = 1L;

        public NoNetworkException(String msg) {
            super(msg);
        }
    }

    /**
     * Interceptor that adds user agent header
     */
    public static class UserAgentInterceptor implements Interceptor {

        private String userAgent;
        @Nullable private UserAccount user;
        @Nullable private RequestUserIdentity userIdentity;

        public UserAgentInterceptor() {
            // Use this constructor to have the user agent computed for each call (falls back to current user)
        }

        public UserAgentInterceptor(String userAgent) {
            this.userAgent = userAgent;
        }

        public UserAgentInterceptor(@Nullable UserAccount user) {
            this.user = user;
        }

        /** Internal constructor for RestClient requests that retain identity without credentials. */
        @RestrictTo(RestrictTo.Scope.LIBRARY)
        public UserAgentInterceptor(@Nullable RequestUserIdentity userIdentity) {
            this.userIdentity = userIdentity;
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            Request originalRequest = chain.request();
            final UserAccount requestUser = originalRequest.tag(UserAccount.class);
            final RequestUserIdentity requestUserIdentity = originalRequest.tag(RequestUserIdentity.class);
            final String resolvedUserAgent;
            if (requestUser != null) {
                resolvedUserAgent = SalesforceSDKManager.getInstance().getUserAgent("", requestUser);
            } else if (requestUserIdentity != null) {
                resolvedUserAgent = SalesforceSDKManager.getInstance().getUserAgentForIdentity(
                        "", requestUserIdentity.orgId, requestUserIdentity.userId);
            } else if (userAgent != null) {
                resolvedUserAgent = userAgent;
            } else if (userIdentity != null) {
                resolvedUserAgent = SalesforceSDKManager.getInstance().getUserAgentForIdentity(
                        "", userIdentity.orgId, userIdentity.userId);
            } else {
                resolvedUserAgent = SalesforceSDKManager.getInstance().getUserAgent("", user);
            }
            Request requestWithUserAgent = originalRequest.newBuilder()
                    .header(HttpAccess.USER_AGENT, resolvedUserAgent)
                    .build();
            return chain.proceed(requestWithUserAgent);
        }
    }

    /** Lightweight identity tag for request attribution without constructing a UserAccount. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public static final class RequestUserIdentity {
        public final String orgId;
        public final String userId;

        public RequestUserIdentity(String orgId, String userId) {
            this.orgId = orgId;
            this.userId = userId;
        }
    }
}
