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

import android.Manifest.permission.POST_NOTIFICATIONS
import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION_CODES.TIRAMISU
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.rule.GrantPermissionRule
import androidx.test.rule.GrantPermissionRule.grant
import com.salesforce.androidsdk.accounts.UserAccountManager.getInstance
import com.salesforce.samples.authflowtester.AppAttestationControls.choices
import com.salesforce.samples.authflowtester.AppAttestationControls.label
import com.salesforce.samples.authflowtester.AppAttestationControls.reset
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.salesforce.samples.authflowtester.AppAttestationControls.report as readAttestationReport

/**
 * Compose UI tests for arming and resetting App Attestation controls without
 * login or Google Play Integrity Token Provider access.
 *
 * This is for test purposes only and not intended for production use.
 */
class AppAttestationControlUiTests {

    /**
     * Notification permission rule for Android 13 and later.
     *
     * This is for test purposes only and not intended for production use.
     */
    @get:Rule(order = 0)
    val notificationPermission: GrantPermissionRule = if (SDK_INT >= TIRAMISU) {
        grant(POST_NOTIFICATIONS)
    } else grant()

    /**
     * Compose activity rule for [AppAttestationControlsActivity].
     *
     * This is for test purposes only and not intended for production use.
     */
    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<AppAttestationControlsActivity>()

    /**
     * Clears App Attestation test faults and AuthFlowTester reports.
     *
     * This is for test purposes only and not intended for production use.
     */
    @After fun tearDown() { reset() }

    /**
     * Verifies all shared-list choices remain independent across phase
     * switches and both summaries retain their selected values.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenSharedChoices_whenSwitchingPhases_thenEachSelectionIsRetained() {
        val options = choices.toList()
        for ((index, code) in options.withIndex()) {
            val refresh = options[(index + 1) % options.size]
            compose.onNodeWithContentDescription("aa_phase_code_exchange").performScrollTo().performClick()
            compose.onNodeWithContentDescription("aa_code_$code").performScrollTo().performClick()
            compose.onNodeWithContentDescription("aa_phase_refresh").performScrollTo().performClick()
            compose.onNodeWithContentDescription("aa_code_$code").assertDoesNotExist()
            compose.onNodeWithContentDescription("aa_refresh_$refresh").performScrollTo().performClick()
            compose.onNodeWithContentDescription("aa_phase_code_exchange").performScrollTo().performClick()
            compose.onNodeWithContentDescription("aa_code_$code").assertIsSelected()
            compose.onNodeWithContentDescription("aa_refresh_$refresh").assertDoesNotExist()
            compose.onNodeWithContentDescription("aa_code_selection").assertTextEquals(
                compose.activity.getString(R.string.sf__aa_selected_code, compose.activity.getString(label(code))))
            compose.onNodeWithContentDescription("aa_refresh_selection").assertTextEquals(
                compose.activity.getString(R.string.sf__aa_selected_refresh, compose.activity.getString(label(refresh))))
            compose.onNodeWithContentDescription("aa_phase_refresh").performScrollTo().performClick()
            compose.onNodeWithContentDescription("aa_refresh_$refresh").assertIsSelected()
        }
    }

    /**
     * Verifies that resetting a reserved App Attestation test fault leaves the
     * selected account unchanged.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenRuntimeFault_whenReset_thenDisarmedWithoutAccountMutation() {
        val accountBefore = getInstance().currentUser?.credentialsIdentifier
        reset()
        compose.onNodeWithContentDescription("aa_code_omit_parameter").performScrollTo().performClick()
        compose.onNodeWithContentDescription("aa_arm_code_exchange").performScrollTo().performClick()
        assertEquals(1, JSONObject(readAttestationReport()).getJSONArray("armed").length())
        compose.onNodeWithContentDescription("aa_phase_refresh").performScrollTo().performClick()
        compose.onNodeWithContentDescription("aa_refresh_skip_challenge_acquisition").performScrollTo().performClick()
        compose.onNodeWithContentDescription("aa_reset").performScrollTo().performClick()
        val report = JSONObject(readAttestationReport())
        assertEquals(0, report.getJSONArray("armed").length())
        assertEquals(0, report.getJSONArray("operations").length())
        assertEquals(accountBefore, getInstance().currentUser?.credentialsIdentifier)
        assertTrue(report.has("selectedRefreshCredentialPresent"))
        compose.onNodeWithContentDescription("aa_refresh_normal").performScrollTo().assertIsSelected()
        compose.onNodeWithContentDescription("aa_phase_code_exchange").performScrollTo().performClick()
        compose.onNodeWithContentDescription("aa_code_normal").assertIsSelected()
    }
}
