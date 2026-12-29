/*
 * Copyright (c) 2026-present, salesforce.com, inc.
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

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.salesforce.androidsdk.app.Features
import com.salesforce.androidsdk.app.SalesforceSDKManager
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.TlsVersion
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.conscrypt.Conscrypt
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.Provider
import java.security.Security
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException

/**
 * Tests for the (default-on, opt-out) bundled Conscrypt TLS provider used by [HttpAccess] clients.
 */
@RunWith(AndroidJUnit4::class)
class HttpAccessConscryptTest {

    private val httpAccess = HttpAccess(null, "test-user-agent")

    private var originalEnabled = true
    private var originalProcessWide = true
    private var originalInUse = false
    private var originalProviders: List<Provider> = emptyList()
    private var originalWithdrawn = false

    @Before
    fun setUp() {
        originalEnabled = HttpAccess.isBundledConscryptEnabled()
        originalProcessWide = HttpAccess.isBundledConscryptProcessWide()
        originalInUse = HttpAccess.isBundledConscryptInUse()
        originalProviders = Security.getProviders().toList()
        originalWithdrawn = HttpAccess.setProviderWithdrawnByFailure(false)
        // Start every test without any Conscrypt provider installed.
        Security.removeProvider(CONSCRYPT)
    }

    @After
    fun tearDown() {
        HttpAccess.forceBundledSetupFailure = false
        HttpAccess.forceBundledConfigureFailure = false
        HttpAccess.setBundledConscryptEnabled(originalEnabled)
        HttpAccess.setBundledConscryptProcessWide(originalProcessWide)
        HttpAccess.afterScopedSetupHook = null
        HttpAccess.setProviderWithdrawnByFailure(originalWithdrawn)
        restoreProviders()
        // The providers were changed directly: restore the scoped state (CS) and reconcile the flags (CP).
        HttpAccess.restoreBundledConscryptInUse(originalInUse)
        HttpAccess.refreshFeatureFlags()
    }

    /**
     * Restores the provider list captured in setUp (identity, not names) changing only what differs, so that
     * platform providers that were never touched stay registered for background TLS/JCA lookups meanwhile.
     */
    private fun restoreProviders() {
        // Drop providers that were not there originally (SDK- or test-installed ones).
        Security.getProviders().filter { current -> originalProviders.none { it === current } }
            .forEach { Security.removeProvider(it.name) }
        originalProviders.forEachIndexed { index, provider ->
            val current = Security.getProviders()
            if (current.getOrNull(index) !== provider) {
                if (current.any { it === provider }) Security.removeProvider(provider.name)
                Security.insertProviderAt(provider, index + 1)
            }
        }
    }

    @Test
    fun test_givenDefaults_whenChecked_thenBundledConscryptIsEnabledAndProcessWide() {
        assertTrue(HttpAccess.isBundledConscryptEnabled())
        assertTrue(HttpAccess.isBundledConscryptProcessWide())
    }

    @Test
    fun test_givenDefaults_whenBuilderCreated_thenConfiguredWithBundledConscrypt() {
        assertTrue(usesBundledConscrypt())
    }

    @Test
    fun test_givenAppInstalledSameNameProvider_whenBuilderCreated_thenStillConfiguredWithBundledConscrypt() {
        Security.insertProviderAt(Conscrypt.newProvider(), 1)
        assertTrue(usesBundledConscrypt())
    }

    @Test
    fun test_givenPromotedProvider_whenBundledSetupFails_thenProviderIsWithdrawn() {
        promoteAndAssertProvider()
        HttpAccess.forceBundledSetupFailure = true
        httpAccess.createNewClientBuilder()
        assertNull(Security.getProvider(CONSCRYPT))
    }

    @Test
    fun test_givenBundledSetupFails_whenBuilderCreated_thenFallsBackAndProviderIsNotPromoted() {
        HttpAccess.forceBundledSetupFailure = true
        assertFalse(usesBundledConscrypt())
        assertNull(Security.getProvider(CONSCRYPT))
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_PROCESS_WIDE))
        // The builder was configured explicitly with a device provider, not left to an implicit pick.
        assertTrue(HttpAccess.isDeviceSocketFactory(httpAccess.createNewClientBuilder().build().sslSocketFactory))
    }

    @Test
    fun test_givenProviderAlreadyPromoted_whenBundledSetupFails_thenClientUsesDeviceProviderExplicitly() {
        httpAccess.createNewClientBuilder()
        assertSame(HttpAccess.getConscryptProvider(), Security.getProvider(CONSCRYPT))
        HttpAccess.forceBundledSetupFailure = true
        // Not the bundled factory, and not an implicit pick of the promoted provider: the client uses the
        // factory the SDK created explicitly from a device provider (an implicit pick would be unrecorded).
        val client = httpAccess.createNewClientBuilder().build()
        assertFalse(HttpAccess.isBundledSocketFactory(client.sslSocketFactory))
        assertTrue(HttpAccess.isDeviceSocketFactory(client.sslSocketFactory))
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
        // The bundled provider failed, so its process-wide promotion is withdrawn even though the fallback worked.
        assertNull(Security.getProvider(CONSCRYPT))
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_PROCESS_WIDE))
    }

    @Test
    fun test_givenBundledConfigurationFailsAfterFactoryCreation_whenBuilderCreated_thenProviderIsNotPromotedAgain() {
        httpAccess.createNewClientBuilder()
        assertSame(HttpAccess.getConscryptProvider(), Security.getProvider(CONSCRYPT))
        // The factory can be created, but configuring the client fails: the withdrawal must stick.
        HttpAccess.forceBundledConfigureFailure = true
        val client = httpAccess.createNewClientBuilder().build()
        assertTrue(HttpAccess.isDeviceSocketFactory(client.sslSocketFactory))
        assertNull(Security.getProvider(CONSCRYPT))
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_PROCESS_WIDE))
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
    }

    @Test
    fun test_givenPromotedProvider_whenIndependentClientLooksUpTrustManager_thenGetsNonSdkProvider() {
        httpAccess.createNewClientBuilder()
        val sdkProvider = HttpAccess.getConscryptProvider()
        assertSame(sdkProvider, Security.getProvider(CONSCRYPT))
        // Promotion must not change the default trust manager for clients that do not use the SDK's context.
        val factory = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
        assertNotSame(sdkProvider, factory.provider)
        assertNull(sdkProvider.getService("TrustManagerFactory", factory.algorithm))
    }

    @Test
    fun test_givenSelectedTrustManagerFactoryFailsToInitialize_whenBuilderCreated_thenThrowsInsteadOfUsingLowerPriorityProvider() {
        val broken = object : Provider("BrokenTmf", 1.0, "test") {
            init { put("TrustManagerFactory.PKIX", BrokenTrustManagerFactory::class.java.name) }
        }
        promoteAndAssertProvider()
        Security.insertProviderAt(broken, 1)
        assertSame(broken, Security.getProviders("TrustManagerFactory.PKIX")[0])
        assertThrows(IllegalStateException::class.java) { httpAccess.createNewClientBuilder() }
        assertFalse(HttpAccess.isBundledConscryptInUse())
        // The promoted provider was withdrawn, and neither a settings change nor init() reinstalls it.
        assertNull(Security.getProvider(CONSCRYPT))
        HttpAccess.setBundledConscryptProcessWide(true)
        HttpAccess.init(InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as android.app.Application)
        assertNull(Security.getProvider(CONSCRYPT))
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
    }

    @Test
    fun test_givenSelectedTrustManagerFactoryCannotBeInstantiated_whenBuilderCreated_thenThrowsAndDoesNotReachClientConstruction() {
        // The factory is advertised but its class cannot be instantiated: an unqualified lookup (as done by
        // OkHttp's build() on an unconfigured builder) would skip it and select a lower-priority provider.
        val broken = object : Provider("BrokenTmf", 1.0, "test") {
            init { put("TrustManagerFactory.PKIX", "does.not.Exist") }
        }
        promoteAndAssertProvider()
        Security.insertProviderAt(broken, 1)
        assertSame(broken, Security.getProviders("TrustManagerFactory.PKIX")[0])
        assertThrows(IllegalStateException::class.java) { httpAccess.createNewClientBuilder().build() }
        assertThrows(IllegalStateException::class.java) { httpAccess.createNewClientBuilder() }
        assertFalse(HttpAccess.isBundledConscryptInUse())
        assertNull(Security.getProvider(CONSCRYPT))
    }

    @Test
    fun test_givenNoUsableTrustManagerProvider_whenBuilderCreated_thenThrows() {
        Security.getProviders("TrustManagerFactory.PKIX")?.forEach { Security.removeProvider(it.name) }
        assertThrows(IllegalStateException::class.java) { httpAccess.createNewClientBuilder() }
        assertFalse(HttpAccess.isBundledConscryptInUse())
        // No implicit retry that could select the excluded SDK provider; it is not left promoted either.
        assertNull(Security.getProvider(CONSCRYPT))
    }

    /** A trust manager factory that fails to initialize, to check that lookup fails instead of moving on to the next provider. */
    class BrokenTrustManagerFactory : javax.net.ssl.TrustManagerFactorySpi() {
        override fun engineInit(ks: java.security.KeyStore?) = throw java.security.KeyStoreException("broken")
        override fun engineInit(spec: javax.net.ssl.ManagerFactoryParameters?) = throw java.security.KeyStoreException("broken")
        override fun engineGetTrustManagers(): Array<javax.net.ssl.TrustManager> = emptyArray()
    }

    @Test
    fun test_givenBundledSetupFailsAndNoTlsProviderAtAll_whenBuilderCreated_thenDoesNotThrow() {
        // Security.getProviders("SSLContext.TLS") returns null when no provider matches.
        HttpAccess.setBundledConscryptProcessWide(false)
        HttpAccess.forceBundledSetupFailure = true
        Security.getProviders("SSLContext.TLS")?.forEach { Security.removeProvider(it.name) }
        assertNull(Security.getProviders("SSLContext.TLS"))
        httpAccess.createNewClientBuilder()
        assertFalse(HttpAccess.isBundledConscryptInUse())
    }

    @Test
    fun test_givenPromotedProvider_whenBundledSetupFailsAndNoDeviceProvider_thenSdkProviderIsRemoved() {
        httpAccess.createNewClientBuilder()
        val sdkProvider = HttpAccess.getConscryptProvider()
        assertSame(sdkProvider, Security.getProvider(CONSCRYPT))
        HttpAccess.forceBundledSetupFailure = true
        // Make every non-SDK TLS provider ineligible (tearDown restores them).
        Security.getProviders("SSLContext.TLS").filter { it !== sdkProvider }
            .forEach { Security.removeProvider(it.name) }
        // Not built: with no TLS provider left, OkHttp itself could not create a default context.
        httpAccess.createNewClientBuilder()
        // The failed SDK provider must not stay installed, or the builder would pick it implicitly.
        assertNull(Security.getProvider(CONSCRYPT))
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_PROCESS_WIDE))
    }

    @Test
    fun test_givenOptedOut_whenBuilderCreated_thenNotConfiguredWithBundledConscrypt() {
        httpAccess.createNewClientBuilder()
        HttpAccess.setBundledConscryptEnabled(false)
        assertFalse(usesBundledConscrypt())
    }

    @Test
    fun test_givenProcessWideTurnedOff_whenBuilderCreated_thenSecurityProvidersUnchanged() {
        HttpAccess.setBundledConscryptProcessWide(false)
        val before = Security.getProviders().map { it.name }
        httpAccess.createNewClientBuilder()
        assertEquals(before, Security.getProviders().map { it.name })
        assertTrue(usesBundledConscrypt())
    }

    @Test
    fun test_givenDefaults_whenBuilderCreated_thenConscryptIsTopProviderForOtherLibraries() {
        httpAccess.createNewClientBuilder()
        assertSame(HttpAccess.getConscryptProvider(), Security.getProviders().first())
        assertSame(HttpAccess.getConscryptProvider(), SSLContext.getInstance("TLS").provider)
    }

    @Test
    fun test_givenSdkInstalledProvider_whenProcessWideTurnedOff_thenProviderIsRemoved() {
        httpAccess.createNewClientBuilder()
        assertSame(HttpAccess.getConscryptProvider(), Security.getProvider(CONSCRYPT))
        HttpAccess.setBundledConscryptProcessWide(false)
        assertNull(Security.getProvider(CONSCRYPT))
    }

    @Test
    fun test_givenOptedOut_whenBuilderCreated_thenProviderIsNotInstalled() {
        HttpAccess.setBundledConscryptEnabled(false)
        httpAccess.createNewClientBuilder()
        assertNull(Security.getProvider(CONSCRYPT))
    }

    @Test
    fun test_givenSdkInstalledProvider_whenOptedOut_thenProviderIsRemoved() {
        httpAccess.createNewClientBuilder()
        assertNotNull(Security.getProvider(CONSCRYPT))
        HttpAccess.setBundledConscryptEnabled(false)
        assertNull(Security.getProvider(CONSCRYPT))
    }

    @Test
    fun test_givenAppInstalledSameNameProvider_whenBuilderCreated_thenAppProviderIsKept() {
        val appProvider = Conscrypt.newProvider()
        Security.insertProviderAt(appProvider, 1)
        httpAccess.createNewClientBuilder()
        assertSame(appProvider, Security.getProvider(CONSCRYPT))
        // The SDK did not install it, so it must not remove it either.
        HttpAccess.setBundledConscryptProcessWide(false)
        assertSame(appProvider, Security.getProvider(CONSCRYPT))
        HttpAccess.setBundledConscryptEnabled(false)
        assertSame(appProvider, Security.getProvider(CONSCRYPT))
    }

    @Test
    fun test_givenProviderReplacedWhileRemovalInFlight_whenOptedOut_thenReplacementIsKept() {
        httpAccess.createNewClientBuilder()
        assertSame(HttpAccess.getConscryptProvider(), Security.getProvider(CONSCRYPT))
        val appProvider = Conscrypt.newProvider()
        val holding = java.util.concurrent.CountDownLatch(1)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val removerBlocked = java.util.concurrent.atomic.AtomicBoolean(false)
        val remover = Thread {
            try {
                HttpAccess.setBundledConscryptEnabled(false)
            } catch (t: Throwable) {
                failures.add(t)
            }
        }

        // Another writer holds the Security monitor, the way Security's own writers do while
        // swapping providers, and replaces the SDK's provider before releasing it.
        val swapper = Thread {
            try {
                synchronized(Security::class.java) {
                    holding.countDown()
                    remover.start()
                    // Wait until the removal is blocked, either on the monitor (checked under lock)
                    // or just before removeProvider (check outside the lock). Only swap once that
                    // schedule is established, so the test cannot pass without reproducing the race.
                    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
                    while (remover.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                        Thread.yield()
                    }
                    if (remover.state == Thread.State.BLOCKED) {
                        removerBlocked.set(true)
                        Security.removeProvider(CONSCRYPT)
                        Security.insertProviderAt(appProvider, 1)
                    }
                }
            } catch (t: Throwable) {
                failures.add(t)
            }
        }
        swapper.start()
        assertTrue("swapper did not take the Security monitor", holding.await(10, java.util.concurrent.TimeUnit.SECONDS))
        swapper.join(15_000)
        remover.join(15_000)

        // Establish the schedule and worker completion before looking at the outcome.
        assertFalse("swapper did not terminate", swapper.isAlive)
        assertFalse("remover did not terminate", remover.isAlive)
        assertTrue("remover never reached the blocked point; the race was not reproduced", removerBlocked.get())
        assertTrue("worker failures: $failures", failures.isEmpty())
        assertSame(appProvider, Security.getProvider(CONSCRYPT))
    }

    @Test
    fun test_givenDefaults_whenBuilderCreated_thenBothConscryptFeatureFlagsAreRegistered() {
        httpAccess.createNewClientBuilder()
        assertTrue(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
        assertTrue(isFeatureRegistered(Features.FEATURE_CONSCRYPT_PROCESS_WIDE))
    }

    @Test
    fun test_givenProcessWideTurnedOff_whenBuilderCreated_thenOnlyScopedFeatureFlagIsRegistered() {
        HttpAccess.setBundledConscryptProcessWide(false)
        httpAccess.createNewClientBuilder()
        assertTrue(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_PROCESS_WIDE))
    }

    @Test
    fun test_givenOptedOut_whenBuilderCreated_thenNoConscryptFeatureFlagIsRegistered() {
        httpAccess.createNewClientBuilder()
        HttpAccess.setBundledConscryptEnabled(false)
        httpAccess.createNewClientBuilder()
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_PROCESS_WIDE))
    }

    @Test
    fun test_givenCachedBundledClient_whenOptedOutLate_thenScopedFlagIsClearedButCachedClientKeepsBundledProvider() {
        val cachedClient = httpAccess.createNewClientBuilder().build()
        assertTrue(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
        HttpAccess.setBundledConscryptEnabled(false)
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
        @Suppress("DEPRECATION")
        assertTrue(HttpAccess.isBundledSocketFactory(cachedClient.sslSocketFactory))
    }

    @Test
    fun test_givenBundledScopedSetupFailsAfterSuccess_whenBuilderCreated_thenScopedFlagIsCleared() {
        httpAccess.createNewClientBuilder()
        assertTrue(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
        HttpAccess.forceBundledSetupFailure = true
        httpAccess.createNewClientBuilder()
        assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_SCOPED))
    }

    @Test
    fun test_givenBuilderSucceededAndAnotherFailsBeforePromotion_whenBothFinish_thenProviderIsNotReinstalledByTheFirst() {
        var failing: Thread? = null
        var failingState: Thread.State? = null
        HttpAccess.afterScopedSetupHook = Runnable {
            // Runs inside the first builder, after its scoped setup succeeded and before its promotion decision.
            HttpAccess.afterScopedSetupHook = null
            HttpAccess.forceBundledConfigureFailure = true
            failing = Thread { httpAccess.createNewClientBuilder() }.also { it.start() }
            failing!!.join(1000)
            failingState = failing!!.state
        }
        httpAccess.createNewClientBuilder()
        failing!!.join(10000)
        assertFalse("The failing builder must not finish while the first holds the lock", failingState == Thread.State.TERMINATED)
        assertEquals(Thread.State.BLOCKED, failingState)
        assertFalse(failing!!.isAlive)
        // The failure came last, so the provider must be withdrawn and not reinstalled by the first builder.
        assertNull(Security.getProvider(CONSCRYPT))
    }

    @Test
    fun test_givenBeforeInit_whenFirstBuilderCreatedWhileDisabled_thenReEnablingPromotes() {
        val previous = HttpAccess.setProcessWidePromotionAllowed(false)
        try {
            HttpAccess.setBundledConscryptEnabled(false)
            httpAccess.createNewClientBuilder()
            assertNull(Security.getProvider(CONSCRYPT))
            HttpAccess.setBundledConscryptEnabled(true)
            assertSame(HttpAccess.getConscryptProvider(), Security.getProvider(CONSCRYPT))
        } finally {
            HttpAccess.setProcessWidePromotionAllowed(previous)
        }
    }

    @Test
    fun test_givenProviderWithdrawnAfterConfigureFailure_whenInitCalledAgain_thenProviderStaysWithdrawnUntilScopedSetupSucceeds() {
        httpAccess.createNewClientBuilder()
        assertSame(HttpAccess.getConscryptProvider(), Security.getProvider(CONSCRYPT))
        HttpAccess.forceBundledConfigureFailure = true
        httpAccess.createNewClientBuilder()
        assertNull(Security.getProvider(CONSCRYPT))

        HttpAccess.forceBundledConfigureFailure = false
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        HttpAccess.init(context)
        assertNull("init must not reinstall a provider withdrawn by a failure", Security.getProvider(CONSCRYPT))
        HttpAccess.setBundledConscryptProcessWide(true)
        assertNull("a settings change must not reinstall it either", Security.getProvider(CONSCRYPT))

        httpAccess.createNewClientBuilder()
        assertSame(HttpAccess.getConscryptProvider(), Security.getProvider(CONSCRYPT))
    }

    // Settings calls made before the SDK initializes HttpAccess must not promote the provider.

    @Test
    fun test_givenBeforeInit_whenEnabledAndProcessWideSetToTrue_thenProviderIsNotInstalled() {
        val previous = HttpAccess.setProcessWidePromotionAllowed(false)
        try {
            HttpAccess.setBundledConscryptEnabled(true)
            HttpAccess.setBundledConscryptProcessWide(true)
            assertNull(Security.getProvider(CONSCRYPT))
        } finally {
            HttpAccess.setProcessWidePromotionAllowed(previous)
        }
    }

    @Test
    fun test_givenBeforeInit_whenProcessWideTurnedOffAfterEnabling_thenFirstBuilderDoesNotPromote() {
        val previous = HttpAccess.setProcessWidePromotionAllowed(false)
        try {
            HttpAccess.setBundledConscryptEnabled(true)
            HttpAccess.setBundledConscryptProcessWide(false)
            assertNull(Security.getProvider(CONSCRYPT))
            httpAccess.createNewClientBuilder()
            assertNull(Security.getProvider(CONSCRYPT))
            assertTrue(usesBundledConscrypt())
            assertFalse(isFeatureRegistered(Features.FEATURE_CONSCRYPT_PROCESS_WIDE))
        } finally {
            HttpAccess.setProcessWidePromotionAllowed(previous)
        }
    }

    @Test
    fun test_givenBeforeInit_whenFirstBuilderCreated_thenProviderIsPromotedAndLaterSettingsApplyImmediately() {
        val previous = HttpAccess.setProcessWidePromotionAllowed(false)
        try {
            httpAccess.createNewClientBuilder()
            assertSame(HttpAccess.getConscryptProvider(), Security.getProvider(CONSCRYPT))
            HttpAccess.setBundledConscryptProcessWide(false)
            assertNull(Security.getProvider(CONSCRYPT))
            HttpAccess.setBundledConscryptProcessWide(true)
            assertSame(HttpAccess.getConscryptProvider(), Security.getProvider(CONSCRYPT))
        } finally {
            HttpAccess.setProcessWidePromotionAllowed(previous)
        }
    }

    private fun isFeatureRegistered(code: String) =
        SalesforceSDKManager.getInstance().isGlobalFeatureRegistered(code)

    @Test
    fun test_givenDefaults_whenBuilderCreated_thenStillOffersTls13WithTls12Fallback() {
        val spec = httpAccess.createNewClientBuilder().build().connectionSpecs.single()
        assertEquals(ConnectionSpec.MODERN_TLS.tlsVersions, spec.tlsVersions)
    }

    @Test
    fun test_givenConscryptSocketFactory_whenTls13Server_thenNegotiatesTls13() {
        assertEquals(TlsVersion.TLS_1_3, negotiatedTlsVersion(arrayOf("TLSv1.3")))
    }

    @Test
    fun test_givenConscryptSocketFactory_whenTls12OnlyServer_thenFallsBackToTls12() {
        assertEquals(TlsVersion.TLS_1_2, negotiatedTlsVersion(arrayOf("TLSv1.2")))
    }

    @Test
    fun test_givenDefaults_whenServerCertificateNotTrusted_thenHandshakeFails() {
        val host = InetAddress.getByName("localhost").canonicalHostName
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName(host).build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val server = MockWebServer()
        server.useHttps(serverCertificates.sslSocketFactory(), false)
        server.enqueue(MockResponse().setBody("ok"))
        server.start(InetAddress.getByName(host), 0)
        try {
            // Default platform trust must not accept a self-signed certificate.
            httpAccess.createNewClientBuilder().build()
                .newCall(Request.Builder().url(server.url("/")).build()).execute().close()
            fail("Expected the handshake to fail")
        } catch (e: SSLException) {
            // Must be a certificate validation failure, not a protocol or socket error.
            assertTrue("Unexpected failure: $e", generateSequence<Throwable>(e) { it.cause }
                .any { it is CertificateException || it is CertPathValidatorException })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun test_givenServerCertTrustedByNetworkSecurityConfig_whenRequest_thenHandshakeSucceeds() {
        val server = startLocalhostServer(loadNscServerCertificate())
        try {
            promoteAndAssertProvider()
            val client = httpAccess.createNewClientBuilder().build()
            // The trust decision must come from the bundled provider, not from a fallback to device TLS.
            assertTrue(HttpAccess.isBundledSocketFactory(client.sslSocketFactory))
            client.newCall(Request.Builder().url(server.url("/")).build()).execute().use {
                assertEquals(200, it.code)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun test_givenServerCertFromCaNotInNetworkSecurityConfig_whenRequest_thenHandshakeFails() {
        val untrusted = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val server = startLocalhostServer(untrusted)
        try {
            promoteAndAssertProvider()
            val client = httpAccess.createNewClientBuilder().build()
            assertTrue(HttpAccess.isBundledSocketFactory(client.sslSocketFactory))
            client.newCall(Request.Builder().url(server.url("/")).build()).execute().close()
            fail("Expected the handshake to fail")
        } catch (e: SSLException) {
            assertTrue("Unexpected failure: $e", generateSequence<Throwable>(e) { it.cause }
                .any { it is CertificateException || it is CertPathValidatorException })
        } finally {
            server.shutdown()
        }
    }

    /**
     * Promotes the SDK provider first and asserts it is installed, so that the client that makes the request
     * is built after promotion (a later builder is the one that could be affected by the promoted provider).
     */
    private fun promoteAndAssertProvider() {
        httpAccess.createNewClientBuilder()
        assertSame(HttpAccess.getConscryptProvider(), Security.getProvider(CONSCRYPT))
    }

    // Independent clients: they do not get the SDK's explicit trust manager, so promotion must not change their trust.

    @Test
    fun test_givenPromotedProvider_whenIndependentOkHttpClientRequestsNscTrustedServer_thenAccepted() {
        val server = startLocalhostServer(loadNscServerCertificate())
        try {
            promoteAndAssertProvider()
            okhttp3.OkHttpClient().newCall(Request.Builder().url(server.url("/")).build()).execute().use {
                assertEquals(200, it.code)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun test_givenPromotedProvider_whenIndependentOkHttpClientRequestsUntrustedServer_thenRejected() {
        val server = startLocalhostServer(HeldCertificate.Builder().addSubjectAlternativeName("localhost").build())
        try {
            promoteAndAssertProvider()
            okhttp3.OkHttpClient().newCall(Request.Builder().url(server.url("/")).build()).execute().close()
            fail("Expected the handshake to fail")
        } catch (e: SSLException) {
            assertCertificateFailure(e)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun test_givenPromotedProvider_whenDefaultSslContextWithNullTrustManagersRequestsNscTrustedServer_thenAccepted() {
        val server = startLocalhostServer(loadNscServerCertificate())
        try {
            promoteAndAssertProvider()
            assertEquals(200, httpsUrlConnectionStatus(server))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun test_givenPromotedProvider_whenDefaultSslContextWithNullTrustManagersRequestsUntrustedServer_thenRejected() {
        val server = startLocalhostServer(HeldCertificate.Builder().addSubjectAlternativeName("localhost").build())
        try {
            promoteAndAssertProvider()
            httpsUrlConnectionStatus(server)
            fail("Expected the handshake to fail")
        } catch (e: SSLException) {
            assertCertificateFailure(e)
        } finally {
            server.shutdown()
        }
    }

    /** A request through an unqualified `SSLContext.getInstance("TLS")` initialized without trust managers. */
    private fun httpsUrlConnectionStatus(server: MockWebServer): Int {
        val context = SSLContext.getInstance("TLS").apply { init(null, null, null) }
        val connection = server.url("/").toUrl().openConnection() as javax.net.ssl.HttpsURLConnection
        connection.sslSocketFactory = context.socketFactory
        try {
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private fun assertCertificateFailure(e: SSLException) {
        assertTrue("Unexpected failure: $e", generateSequence<Throwable>(e) { it.cause }
            .any { it is CertificateException || it is CertPathValidatorException })
    }

    // Non-TLS JCA lookups: promotion puts the provider first for every algorithm it offers, so unqualified
    // Cipher/Signature/Mac lookups must still work with Android Keystore keys.

    private val keystoreAliases = mutableListOf<String>()

    private fun keystoreAlias(name: String) = "conscrypt_test_$name".also { keystoreAliases.add(it) }

    @After
    fun deleteKeystoreAliases() {
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keystoreAliases.forEach { runCatching { keyStore.deleteEntry(it) } }
    }

    @Test
    fun test_givenPromotedProvider_whenUnqualifiedAesGcmWithKeystoreKey_thenEncryptsAndDecrypts() {
        promoteAndAssertProvider()
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(keystoreAlias("aes"),
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        val key = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }.generateKey()
        val plain = "secret".toByteArray()
        val encrypt = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        encrypt.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
        val encrypted = encrypt.doFinal(plain)
        val decrypt = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        decrypt.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, encrypt.iv))
        assertTrue(plain.contentEquals(decrypt.doFinal(encrypted)))
    }

    @Test
    fun test_givenPromotedProvider_whenUnqualifiedEcdsaWithKeystoreKey_thenSignsAndVerifies() {
        promoteAndAssertProvider()
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(keystoreAlias("ec"),
            android.security.keystore.KeyProperties.PURPOSE_SIGN or android.security.keystore.KeyProperties.PURPOSE_VERIFY)
            .setDigests(android.security.keystore.KeyProperties.DIGEST_SHA256)
            .build()
        val pair = java.security.KeyPairGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            .apply { initialize(spec) }.generateKeyPair()
        val data = "data".toByteArray()
        val signature = java.security.Signature.getInstance("SHA256withECDSA")
        signature.initSign(pair.private)
        signature.update(data)
        val signed = signature.sign()
        val verify = java.security.Signature.getInstance("SHA256withECDSA")
        verify.initVerify(pair.public)
        verify.update(data)
        assertTrue(verify.verify(signed))
    }

    @Test
    fun test_givenPromotedProvider_whenUnqualifiedHmacWithKeystoreKey_thenComputesMac() {
        promoteAndAssertProvider()
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(keystoreAlias("hmac"),
            android.security.keystore.KeyProperties.PURPOSE_SIGN).build()
        val key = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore")
            .apply { init(spec) }.generateKey()
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(key)
        assertEquals(32, mac.doFinal("data".toByteArray()).size)
    }

    @Test
    fun test_givenPromotedProvider_whenUnqualifiedRsaWithKeystoreKey_thenEncryptsAndDecrypts() {
        promoteAndAssertProvider()
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(keystoreAlias("rsa"),
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
            .build()
        val pair = java.security.KeyPairGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
            .apply { initialize(spec) }.generateKeyPair()
        val plain = "secret".toByteArray()
        val encrypt = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding")
        encrypt.init(javax.crypto.Cipher.ENCRYPT_MODE, pair.public)
        val decrypt = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding")
        decrypt.init(javax.crypto.Cipher.DECRYPT_MODE, pair.private)
        assertTrue(plain.contentEquals(decrypt.doFinal(encrypt.doFinal(plain))))
    }

    private fun loadNscServerCertificate(): HeldCertificate {
        val pem = InstrumentationRegistry.getInstrumentation().context.assets
            .open("test_nsc_server.pem").bufferedReader().use { it.readText() }
        return HeldCertificate.decode(pem)
    }

    private fun startLocalhostServer(certificate: HeldCertificate): MockWebServer {
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        return MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            enqueue(MockResponse().setBody("ok"))
            start(InetAddress.getByName("localhost"), 0)
        }
    }

    @Test
    fun test_givenDefaults_whenRequestToCloudflareTrace_thenOffersHybridMlKem() {
        assumeTrue("Network unavailable", isCloudflareReachable())
        // A successful handshake here also covers certificate validation through the production
        // builder with the platform's trusted CAs; TLS failures fail the test.
        val trace = fetchTrace()
        assertTrue(trace, trace.contains("tls=TLSv1.3"))
        assertTrue(trace, trace.contains("kex=X25519MLKEM768"))
    }

    @Test
    fun test_givenOptedOut_whenRequestToCloudflareTrace_thenRequestSucceeds() {
        HttpAccess.setBundledConscryptEnabled(false)
        assumeTrue("Network unavailable", isCloudflareReachable())
        val trace = fetchTrace()
        assertTrue(trace, trace.contains("tls=TLSv1.3"))
    }

    @Test
    fun test_givenPromotedProvider_whenIndependentOkHttpClientRequestsCloudflareTrace_thenNegotiatesHybridMlKem() {
        assumeTrue("Network unavailable", isCloudflareReachable())
        promoteAndAssertProvider()
        // A plain client created after promotion: it is not given the SDK's socket factory or trust manager,
        // so ML-KEM here comes only from the process-wide provider.
        val trace = okhttp3.OkHttpClient().newCall(Request.Builder().url("https://cloudflare.com/cdn-cgi/trace").build())
            .execute().use { it.body.string() }
        assertTrue(trace, trace.contains("tls=TLSv1.3"))
        assertTrue(trace, trace.contains("kex=X25519MLKEM768"))
    }

    /** True if the client built from a new builder uses a socket factory the SDK created from its bundled provider. */
    @Suppress("DEPRECATION")
    private fun usesBundledConscrypt() =
        HttpAccess.isBundledSocketFactory(httpAccess.createNewClientBuilder().build().sslSocketFactory)

    /** Separate from the TLS checks so that only a missing network skips a test, never a TLS failure. */
    private fun isCloudflareReachable() = try {
        Socket().use { it.connect(InetSocketAddress("cloudflare.com", 443), 5000) }
        true
    } catch (e: IOException) {
        false
    }

    private fun fetchTrace(): String =
        httpAccess.createNewClientBuilder().build()
            .newCall(Request.Builder().url("https://cloudflare.com/cdn-cgi/trace").build())
            .execute().use { it.body.string() }

    /**
     * Performs a real TLS handshake between a client using the bundled Conscrypt socket
     * factory and a local server restricted to [serverProtocols]; returns the negotiated version.
     */
    private fun negotiatedTlsVersion(serverProtocols: Array<String>): TlsVersion? {
        val host = InetAddress.getByName("localhost").canonicalHostName
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName(host).build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientCertificates = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()

        val server = MockWebServer()
        server.useHttps(
            HttpAccessTlsTest.RestrictedProtocolsSocketFactory(serverCertificates.sslSocketFactory(), serverProtocols),
            false,
        )
        server.enqueue(MockResponse().setBody("ok"))
        server.start(InetAddress.getByName(host), 0)
        try {
            val client = OkHttpClient.Builder()
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
                .sslSocketFactory(
                    HttpAccess.createConscryptSocketFactory(clientCertificates.trustManager),
                    clientCertificates.trustManager,
                )
                .build()
            client.newCall(Request.Builder().url(server.url("/")).build()).execute().use { response ->
                assertEquals(200, response.code)
                return response.handshake?.tlsVersion
            }
        } finally {
            server.shutdown()
        }
    }

    private companion object {
        const val CONSCRYPT = "Conscrypt"
    }
}
