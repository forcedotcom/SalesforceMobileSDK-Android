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
import okhttp3.TlsVersion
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
}
