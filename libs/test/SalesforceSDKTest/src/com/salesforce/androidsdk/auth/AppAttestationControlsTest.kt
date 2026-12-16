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
import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.auth.AppAttestationOperations.arm
import com.salesforce.androidsdk.auth.AppAttestationOperations.ownerForCredentials
import com.salesforce.androidsdk.auth.AppAttestationOperations.reserveLogin
import com.salesforce.androidsdk.auth.AppAttestationOperations.reset
import com.salesforce.androidsdk.auth.AppAttestationOperations.snapshot
import com.salesforce.androidsdk.auth.AppAttestationOperations.testAccess
import com.salesforce.androidsdk.auth.AppAttestationOperations.withLogin
import io.mockk.every
import io.mockk.mockk
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import com.salesforce.androidsdk.auth.AppAttestationOperations.begin as beginOperation

/**
 * Exercises App Attestation fault isolation, AuthFlowTester reset behavior and
 * immutable appAttestationEnabled snapshots.
 *
 * This is for test purposes only and not intended for production use.
 */
@RunWith(AndroidJUnit4::class)
class AppAttestationControlsTest {
    /**
     * Resets App Attestation controls and enables SDK-test access to App
     * Attestation operation observations.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Before fun setUp() {
        reset()
        testAccess = true
    }
    /**
     * Clears App Attestation test-fault reservations and disables SDK-test
     * access to App Attestation operation observations.
     *
     * This is for test purposes only and not intended for production use.
     */
    @After fun tearDown() {
        reset()
        testAccess = false
    }

    /**
     * Verifies consumption of only the App Attestation test fault matching the
     * OAuth grant phase and account credentials identity.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenIndependentOwnersAndPhases_whenBeginning_thenOnlyMatchingChoiceConsumed() {
        arm("refresh", "account-a", "omit_parameter")
        assertEquals("normal", begin("refresh", "account-b").choice)
        assertEquals("normal", begin("code_exchange", "account-a").choice)
        assertEquals("omit_parameter", begin("refresh", "account-a").choice)
        assertEquals("normal", begin("refresh", "account-a").choice)
    }

    /**
     * Verifies that a reserved App Attestation test fault remains isolated to
     * its browser OAuth authorization attempt.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenLoginChoice_whenBound_thenAnotherAttemptCannotConsumeIt() {
        val manager = mockk<SalesforceSDKManager>()
        every { manager.appAttestationEnabled } returns true
        arm("code_exchange", "next_login", "different_challenge_hash")
        val login = reserveLogin(manager)
        assertEquals("normal", begin("code_exchange", "other").choice)
        withLogin(login) {
            assertEquals("different_challenge_hash", begin("code_exchange", "owner").choice)
        }
    }

    /**
     * Verifies that resetting App Attestation controls discards in-flight test
     * faults and prevents late OAuth token operation reports.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenArmedAndInFlight_whenReset_thenNoFaultOrLateReportSurvives() {
        arm("refresh", "owner", "omit_parameter")
        val operation = begin("refresh", "owner")
        reset()
        operation.finish()
        assertEquals("normal", operation.choice)
        assertEquals(0, JSONObject(snapshot()).getJSONArray("operations").length())
        assertEquals("normal", begin("refresh", "owner").choice)
    }

    /**
     * Verifies retention of a captured appAttestationEnabled=false value after
     * the SDK manager's value becomes true.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenDisabledOperation_whenGateChanges_thenSnapshotRemainsOff() {
        val manager = mockk<SalesforceSDKManager>()
        every { manager.appAttestationEnabled } returns false
        val operation = beginOperation(manager, "refresh_token", "owner")
        every { manager.appAttestationEnabled } returns true
        assertNull(operation.collectAttestation(manager))
        assertEquals("off", operation.preparation)
    }

    /**
     * Verifies that OAuth authorization code exchange retains the browser
     * attempt's captured appAttestationEnabled=false value.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenBrowserAttempt_whenGateChanges_thenCapturedGateSurvivesUntilExchange() {
        val manager = mockk<SalesforceSDKManager>()
        every { manager.appAttestationEnabled } returns false
        val login = reserveLogin(manager)
        every { manager.appAttestationEnabled } returns true
        withLogin(login) {
            val operation = beginOperation(manager, "authorization_code", "owner")
            assertNull(operation.collectAttestation(manager))
            assertEquals("off", operation.preparation)
        }
    }

    /**
     * Verifies that a controls reset disarms the reserved App Attestation test
     * fault without changing the browser attempt's captured
     * appAttestationEnabled value.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenReservedLoginFault_whenReset_thenGateRetainedAndFaultDisarmed() {
        val manager = mockk<SalesforceSDKManager>()
        every { manager.appAttestationEnabled } returns true
        arm("code_exchange", "next_login", "omit_parameter")
        val login = reserveLogin(manager)
        reset()
        withLogin(login) {
            assertEquals("normal", beginOperation(manager, "authorization_code", "owner").choice)
        }
    }

    /**
     * Verifies OAuth account selection by explicit credentials identifier,
     * account credentials identifier or legacy org/user identity.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenBoundAccount_whenExplicitCredentialIsAbsent_thenSelectorUsesSameOwner() {
        val account = mockk<UserAccount> {
            every { credentialsIdentifier } returns "synthetic-account-credential"
            every { orgId } returns "synthetic-org"
            every { userId } returns "synthetic-user"
        }
        assertEquals("synthetic-explicit", ownerForCredentials("synthetic-explicit", account))
        assertEquals("synthetic-account-credential", ownerForCredentials(null, account))
        every { account.credentialsIdentifier } returns null
        assertEquals("account:synthetic-org/synthetic-user", ownerForCredentials(null, account))
        assertNull(ownerForCredentials(null, null))
    }

    /**
     * Creates an OAuth token operation with App Attestation disabled. Uses a
     * refresh-token grant when [phase] is refresh and an authorization-code
     * grant otherwise.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun begin(phase: String, owner: String) =
        beginOperation(
            mockk<SalesforceSDKManager> { every { appAttestationEnabled } returns false },
            if (phase == "refresh") "refresh_token" else "authorization_code", owner,
        )
}
