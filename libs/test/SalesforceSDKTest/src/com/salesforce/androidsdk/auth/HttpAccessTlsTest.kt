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
import okhttp3.Request
import okhttp3.TlsVersion
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tests for the TLS configuration of OkHttp clients built by [HttpAccess].
 */
@RunWith(AndroidJUnit4::class)
class HttpAccessTlsTest {

    private val httpAccess = HttpAccess(null, "test-user-agent")

    @Test
    fun test_givenNewClientBuilder_whenBuilt_thenHasSingleTlsConnectionSpec() {
        val specs = httpAccess.createNewClientBuilder().build().connectionSpecs
        assertEquals(1, specs.size)
        assertTrue(specs.first().isTls)
    }

    @Test
    fun test_givenNewClientBuilder_whenBuilt_thenOffersTls13() {
        val tlsVersions = httpAccess.createNewClientBuilder().build().connectionSpecs.first().tlsVersions
        assertNotNull(tlsVersions)
        assertTrue(
            "TLS 1.3 must be offered so TLS 1.3-only endpoints (and hybrid ML-KEM key exchange) can be negotiated",
            tlsVersions!!.contains(TlsVersion.TLS_1_3)
        )
    }

    @Test
    fun test_givenNewClientBuilder_whenBuilt_thenKeepsTls12Fallback() {
        val tlsVersions = httpAccess.createNewClientBuilder().build().connectionSpecs.first().tlsVersions
        assertNotNull(tlsVersions)
        assertTrue(
            "TLS 1.2 must remain as a fallback for servers that do not support TLS 1.3",
            tlsVersions!!.contains(TlsVersion.TLS_1_2)
        )
    }

    @Test
    fun test_givenNewClientBuilder_whenBuilt_thenDoesNotOfferLegacyTlsVersions() {
        val tlsVersions = httpAccess.createNewClientBuilder().build().connectionSpecs.first().tlsVersions
        assertNotNull(tlsVersions)
        assertEquals(setOf(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2), tlsVersions!!.toSet())
    }

    @Test
    fun test_givenTls13OnlyServer_whenRequestMade_thenNegotiatesTls13() {
        assertEquals(TlsVersion.TLS_1_3, negotiatedTlsVersion(arrayOf("TLSv1.3")))
    }

    @Test
    fun test_givenTls12OnlyServer_whenRequestMade_thenFallsBackToTls12() {
        assertEquals(TlsVersion.TLS_1_2, negotiatedTlsVersion(arrayOf("TLSv1.2")))
    }

    /**
     * Performs a real TLS handshake between a client built by [HttpAccess] and a local
     * server restricted to [serverProtocols], and returns the negotiated TLS version.
     */
    private fun negotiatedTlsVersion(serverProtocols: Array<String>): TlsVersion? {
        val host = InetAddress.getByName("localhost").canonicalHostName
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName(host).build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientCertificates = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()

        val server = MockWebServer()
        server.useHttps(RestrictedProtocolsSocketFactory(serverCertificates.sslSocketFactory(), serverProtocols), false)
        server.enqueue(MockResponse().setBody("ok"))
        server.start(InetAddress.getByName(host), 0)
        try {
            val client = httpAccess.createNewClientBuilder()
                .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
                .build()
            client.newCall(Request.Builder().url(server.url("/")).build()).execute().use { response ->
                assertEquals(200, response.code)
                return response.handshake?.tlsVersion
            }
        } finally {
            server.shutdown()
        }
    }

    /** Wraps a server socket factory so accepted sockets only enable [protocols]. */
    internal class RestrictedProtocolsSocketFactory(
        private val delegate: SSLSocketFactory,
        private val protocols: Array<String>,
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(s: Socket, host: String?, port: Int, autoClose: Boolean): Socket =
            restrict(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String?, port: Int): Socket = restrict(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            restrict(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket = restrict(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            restrict(delegate.createSocket(address, port, localAddress, localPort))

        private fun restrict(socket: Socket): Socket = socket.also { (it as SSLSocket).enabledProtocols = protocols }
    }
}
