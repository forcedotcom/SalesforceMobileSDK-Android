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
package com.salesforce.samples.authflowtester.pageObjects

import androidx.test.platform.app.InstrumentationRegistry.getInstrumentation
import androidx.test.uiautomator.UiDevice.getInstance
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector

/**
 * UI actions and accessibility selectors for AuthFlowTester App Attestation
 * controls.
 *
 * This is for test purposes only and not intended for production use.
 */
@Suppress("unused") // Shared App Attestation UI automation entry points.
class AppAttestationControlsPageObject {

    /**
     * The active instrumentation device.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val device = getInstance(getInstrumentation())

    /**
     * Opens App Attestation controls from the current AuthFlowTester screen.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun open() = click("aa_open_controls")

    /**
     * Selects the App Attestation test fault for a browser OAuth authorization
     * attempt.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun selectCodeExchange(choice: String) {
        click("aa_phase_code_exchange")
        click("aa_code_$choice")
    }

    /**
     * Selects the App Attestation test fault for the current account's OAuth
     * token refresh.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun selectRefresh(choice: String) {
        click("aa_phase_refresh")
        click("aa_refresh_$choice")
    }

    /**
     * Reserves the selected App Attestation test fault for the next browser
     * OAuth authorization attempt.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun armCodeExchange() {
        click("aa_phase_code_exchange")
        click("aa_arm_code_exchange")
    }

    /**
     * Reserves the selected App Attestation test fault for the selected
     * account's next OAuth token refresh.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun armRefresh() {
        click("aa_phase_refresh")
        click("aa_arm_refresh")
    }

    /**
     * Disarms App Attestation test faults and clears App Attestation/OAuth
     * reports through the AuthFlowTester UI.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun reset() = click("aa_reset")

    /**
     * Returns from App Attestation controls to the originating AuthFlowTester
     * screen.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun returnToAuthentication() = click("aa_done")

    /**
     * Updates and reads the redacted App Attestation/OAuth operation report.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun readReport(): String {
        click("aa_refresh_report")
        val selector = UiSelector().description("aa_report")
        UiScrollable(UiSelector().scrollable(true)).scrollIntoView(selector)
        return device.findObject(selector).text
    }

    /**
     * Finds and clicks a stable accessibility selector, scrolling if needed.
     *
     * This is for test purposes only and not intended for production use.
     */
    private fun click(description: String) {
        val selector = UiSelector().description(description)
        val objectToClick = device.findObject(selector)
        if (!objectToClick.exists()) UiScrollable(UiSelector().scrollable(true)).scrollIntoView(selector)
        val bounds = objectToClick.visibleBounds
        // Tap delivery does not require an accessibility event when an
        // already-selected OAuth phase is pressed.
        check(!bounds.isEmpty && device.click(bounds.centerX(), bounds.centerY())) {
            "Control unavailable: $description"
        }
        device.waitForIdle()
    }
}
