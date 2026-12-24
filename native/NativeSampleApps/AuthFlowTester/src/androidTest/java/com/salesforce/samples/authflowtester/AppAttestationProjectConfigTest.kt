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

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry.getInstrumentation
import com.salesforce.samples.authflowtester.AppAttestationControls.loadProject
import com.salesforce.samples.authflowtester.AppAttestationControls.parseProject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exact numeric JSON configuration tests for App Attestation.
 *
 * This is for test purposes only and not intended for production use.
 */
@RunWith(AndroidJUnit4::class)
class AppAttestationProjectConfigTest {

    /**
     * Verifies integral JSON values retain their exact positive Long value.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenIntegralProject_whenParsing_thenExactValueIsRetained() {
        val projects = mapOf(
            "123456789" to 123456789L,
            "123.000" to 123L,
            "1e3" to 1000L,
            "9007199254740993.0" to 9007199254740993L,
            "9223372036854775807" to Long.MAX_VALUE,
            "9223372036854775807.0" to Long.MAX_VALUE,
        )
        for ((number, expected) in projects) {
            assertEquals(expected, parseProject("""{"googleCloudProjectNumber":$number}"""))
        }
    }

    /**
     * Verifies fractional and out-of-range JSON values are rejected.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenInexactOrOverflowProject_whenParsing_thenValueIsRejected() {
        for (number in listOf(
            "1.5", "1.0000000000000001", "9223372036854775808",
            "9223372036854775808.0", "9.223372036854776e18",
            "-9223372036854775809",
        )) {
            assertThrows(ArithmeticException::class.java) {
                parseProject("""{"googleCloudProjectNumber":$number}""")
            }
        }
    }

    /**
     * Verifies nonnumeric, missing and nonpositive project values are rejected.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenInvalidProject_whenParsing_thenValueIsRejected() {
        val configurations = listOf(
            "{}", "[]", """{"googleCloudProjectNumber":"123"}""",
            """{"googleCloudProjectNumber":true}""",
            """{"googleCloudProjectNumber":null}""",
            """{"googleCloudProjectNumber":{}}""",
            """{"googleCloudProjectNumber":[]}""",
            """{"googleCloudProjectNumber":0}""",
            """{"googleCloudProjectNumber":-1}""",
        )
        for (config in configurations) {
            assertThrows(IllegalArgumentException::class.java) { parseProject(config) }
        }
    }

    /**
     * Verifies absent project configuration in the test APK returns null,
     * independently of the tested app's project configuration.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenMissingProjectAsset_whenLoading_thenNoProjectIsReturned() {
        assertNull(loadProject(getInstrumentation().context))
    }
}
