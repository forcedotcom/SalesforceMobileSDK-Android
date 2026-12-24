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

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity.BOTTOM
import android.view.Gravity.END
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout.LayoutParams
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults.itemShape
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment.Companion.CenterVertically
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.auth.HttpAccess
import com.salesforce.androidsdk.ui.LoginActivity
import com.salesforce.androidsdk.ui.LoginViewModel
import com.salesforce.androidsdk.util.SalesforceSDKLogger.w
import com.salesforce.samples.authflowtester.AppAttestationControls.ARM_CODE
import com.salesforce.samples.authflowtester.AppAttestationControls.ARM_REFRESH
import com.salesforce.samples.authflowtester.AppAttestationControls.CODE_PHASE
import com.salesforce.samples.authflowtester.AppAttestationControls.CODE_SELECTION
import com.salesforce.samples.authflowtester.AppAttestationControls.DONE
import com.salesforce.samples.authflowtester.AppAttestationControls.ENABLED
import com.salesforce.samples.authflowtester.AppAttestationControls.FROM_LOGIN
import com.salesforce.samples.authflowtester.AppAttestationControls.REFRESH_PHASE
import com.salesforce.samples.authflowtester.AppAttestationControls.REFRESH_REPORT
import com.salesforce.samples.authflowtester.AppAttestationControls.REFRESH_SELECTION
import com.salesforce.samples.authflowtester.AppAttestationControls.REPORT
import com.salesforce.samples.authflowtester.AppAttestationControls.RESET
import com.salesforce.samples.authflowtester.AppAttestationControls.arm
import com.salesforce.samples.authflowtester.AppAttestationControls.choices
import com.salesforce.samples.authflowtester.AppAttestationControls.label
import com.salesforce.samples.authflowtester.AppAttestationControls.projectConfigured
import com.salesforce.samples.authflowtester.AppAttestationControls.reset
import com.salesforce.samples.authflowtester.AppAttestationControls.selectedOwner
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.ownerAlias
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.ownerForCredentials
import com.salesforce.samples.authflowtester.R.string.sf__aa_arm_code
import com.salesforce.samples.authflowtester.R.string.sf__aa_arm_refresh
import com.salesforce.samples.authflowtester.R.string.sf__aa_code
import com.salesforce.samples.authflowtester.R.string.sf__aa_done
import com.salesforce.samples.authflowtester.R.string.sf__aa_enabled
import com.salesforce.samples.authflowtester.R.string.sf__aa_local_failure
import com.salesforce.samples.authflowtester.R.string.sf__aa_mismatch
import com.salesforce.samples.authflowtester.R.string.sf__aa_normal
import com.salesforce.samples.authflowtester.R.string.sf__aa_omit
import com.salesforce.samples.authflowtester.R.string.sf__aa_phase_code
import com.salesforce.samples.authflowtester.R.string.sf__aa_phase_refresh
import com.salesforce.samples.authflowtester.R.string.sf__aa_refresh
import com.salesforce.samples.authflowtester.R.string.sf__aa_reset
import com.salesforce.samples.authflowtester.R.string.sf__aa_retryable
import com.salesforce.samples.authflowtester.R.string.sf__aa_selected_code
import com.salesforce.samples.authflowtester.R.string.sf__aa_selected_refresh
import com.salesforce.samples.authflowtester.R.string.sf__aa_skip
import com.salesforce.samples.authflowtester.R.string.sf__aa_terminal
import com.salesforce.samples.authflowtester.R.string.sf__aa_title
import com.salesforce.samples.authflowtester.R.string.sf__aa_update_report
import com.salesforce.samples.authflowtester.R.string.sf__aa_variant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject
import java.io.FileNotFoundException
import java.lang.Class.forName
import android.widget.Button as AndroidButton
import com.salesforce.androidsdk.accounts.UserAccountManager.getInstance as getAccountManager
import com.salesforce.androidsdk.app.SalesforceSDKManager.Companion.getInstance as getSdkManager
import com.salesforce.samples.authflowtester.AppAttestationControls.report as readAttestationReport
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.arm as armTestFault
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.choices as testChoices
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.controller as createController
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.reset as resetTestOperations
import com.salesforce.samples.authflowtester.AppAttestationTestOperations.snapshot as operationSnapshot

/**
 * Internal AuthFlowTester App Attestation controls and reflection access to SDK
 * App Attestation test operations.
 *
 * This is for test purposes only and not intended for production use.
 */
internal object AppAttestationControls {

    /**
     * Accessibility identifier for opening App Attestation controls.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val OPEN = "aa_open_controls"

    /**
     * Accessibility identifier for resetting App Attestation faults and
     * reports.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val RESET = "aa_reset"

    /**
     * Accessibility identifier for the redacted App Attestation/OAuth report.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val REPORT = "aa_report"

    /**
     * Accessibility identifier for the appAttestationEnabled control.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val ENABLED = "aa_enabled"

    /**
     * Accessibility identifier for reserving an App Attestation test fault for
     * the next browser OAuth authorization attempt.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val ARM_CODE = "aa_arm_code_exchange"

    /**
     * Accessibility identifier for reserving an App Attestation test fault for
     * the selected account's next OAuth token refresh.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val ARM_REFRESH = "aa_arm_refresh"

    /**
     * Accessibility identifier for the code-exchange phase selector.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val CODE_PHASE = "aa_phase_code_exchange"

    /**
     * Accessibility identifier for the token-refresh phase selector.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val REFRESH_PHASE = "aa_phase_refresh"

    /**
     * Accessibility identifier for the selected code-exchange test fault.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val CODE_SELECTION = "aa_code_selection"

    /**
     * Accessibility identifier for the selected token-refresh test fault.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val REFRESH_SELECTION = "aa_refresh_selection"

    /**
     * Accessibility identifier for updating the redacted App Attestation/OAuth
     * report.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val REFRESH_REPORT = "aa_refresh_report"

    /**
     * Accessibility identifier for returning to authentication.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val DONE = "aa_done"

    /**
     * Launch extra selecting an App Attestation test fault for one OAuth
     * authorization code exchange.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val EXTRA_CODE = "AA_CODE_EXCHANGE"

    /**
     * Launch extra selecting an App Attestation test fault for one OAuth token
     * refresh.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val EXTRA_REFRESH = "AA_REFRESH"

    /**
     * Launch extra resetting App Attestation controls before reserving new App
     * Attestation test faults.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val EXTRA_RESET = "AA_RESET"

    /**
     * Launch extra identifying App Attestation controls opened from login.
     *
     * This is for test purposes only and not intended for production use.
     */
    const val FROM_LOGIN = "from_login"

    /**
     * Fully qualified name of the retained SDK App Attestation reflection
     * bridge.
     *
     * This is for test purposes only and not intended for production use.
     */
    private const val SDK_BRIDGE = "com.salesforce.androidsdk.auth.AppAttestationTestHooks"

    /**
     * Supported App Attestation test-fault selector values.
     *
     * This is for test purposes only and not intended for production use.
     */
    val choices get() = testChoices

    /**
     * Returns the string resource ID for [choice]'s App Attestation test-fault
     * label. Unrecognized selectors use the retryable-error label.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun label(choice: String) = when (choice) {
        "normal" -> sf__aa_normal
        "omit_parameter" -> sf__aa_omit
        "skip_challenge_acquisition" -> sf__aa_skip
        "different_challenge_hash" -> sf__aa_mismatch
        "local_provider_failure" -> sf__aa_local_failure
        "app_attest_failed" -> sf__aa_terminal
        else -> sf__aa_retryable
    }

    /**
     * Whether a Google Cloud project number has been loaded successfully for
     * App Attestation.
     *
     * This is for test purposes only and not intended for production use.
     */
    var projectConfigured = false
        private set

    /**
     * Whether a browser OAuth authorization URL reload is pending for
     * [LoginActivity].
     *
     * This is for test purposes only and not intended for production use.
     */
    private var reloadLoginOnReturn = false

    /**
     * The SDK App Attestation reflection-bridge class, resolved on demand.
     *
     * This is for test purposes only and not intended for production use.
     */
    private val bridge by lazy { forName(SDK_BRIDGE) }

    /**
     * Reads a positive integral Google Cloud project number from the optional
     * app_attestation_config.json asset. Returns null if the asset is absent
     * and records successful reads in [projectConfigured].
     *
     * This is for test purposes only and not intended for production use.
     */
    fun loadProject(context: Context): Long? {
        val config = try {
            context.assets.open("app_attestation_config.json").bufferedReader().use { it.readText() }
        } catch (_: FileNotFoundException) { return null }
        return parseProject(config).also { projectConfigured = true }
    }

    /**
     * Parses a positive integral Google Cloud project number without rounding
     * the numeric JSON value. Rejects strings, fractions and values outside
     * the positive Long range.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun parseProject(config: String): Long {
        val number = Json.parseToJsonElement(config).jsonObject["googleCloudProjectNumber"]
        require(number is JsonPrimitive && !number.isString) {
            "App Attestation requires a numeric Google Cloud project number"
        }
        val project = number.content.toBigDecimal().longValueExact()
        require(project > 0) { "App Attestation requires a positive Google Cloud project number" }
        return project
    }

    /**
     * Installs the AuthFlowTester reflection bridge and App Attestation
     * controls entry point on login activities.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun install(application: Application) {
        installTestHttpAccess()
        val controllerType = bridge.declaredClasses.single { it.simpleName == "Controller" }
        val operationType = bridge.declaredClasses.single { it.simpleName == "Operation" }
        val controller = createController(controllerType, operationType)
        bridge.getMethod("appAttestationTestInstall", controllerType)
            .invoke(null, controller)
        application.registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {

            /**
             * Leaves App Attestation controls unchanged.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}

            /**
             * Adds an App Attestation controls entry to [LoginActivity]. Does
             * nothing for other activity types.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun onActivityPostCreated(activity: Activity, state: Bundle?) {
                if (activity !is LoginActivity) return
                activity.addContentView(AndroidButton(activity).apply {
                    text = activity.getString(sf__aa_title)
                    contentDescription = OPEN
                    setOnClickListener {
                        activity.startActivity(
                            Intent(activity, AppAttestationControlsActivity::class.java)
                                .putExtra(FROM_LOGIN, true),
                        )
                    }
                }, LayoutParams(
                    WRAP_CONTENT, WRAP_CONTENT,
                    BOTTOM or END,
                ))
            }

            /**
             * Consumes a pending browser OAuth authorization URL reload by
             * reloading [LoginActivity]'s web view. Does nothing for other
             * activity types or when no reload is pending.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun onActivityResumed(activity: Activity) {
                if (activity is LoginActivity && reloadLoginOnReturn) {
                    reloadLoginOnReturn = false
                    ViewModelProvider(
                        activity, getSdkManager().loginViewModelFactory,
                    )[LoginViewModel::class.java].reloadWebView()
                }
            }

            /**
             * Leaves App Attestation controls unchanged.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun onActivityStarted(activity: Activity) {}

            /**
             * Leaves App Attestation controls unchanged.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun onActivityPaused(activity: Activity) {}

            /**
             * Leaves App Attestation controls unchanged.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun onActivityStopped(activity: Activity) {}

            /**
             * Adds no entries to the saved activity-instance [state] bundle.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}

            /**
             * Leaves App Attestation controls unchanged.
             *
             * This is for test purposes only and not intended for production
             * use.
             */
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /**
     * Reserves the selected App Attestation test fault for the next browser
     * OAuth authorization attempt or selected account's OAuth token refresh.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun arm(phase: String, choice: String, fromLogin: Boolean = false) {
        val owner = if (phase == "code_exchange") "next_login" else {
            requireNotNull(selectedOwner()) { "Refresh controls require a selected account" }
        }
        armTestFault(phase, owner, choice)
        if (phase == "code_exchange" && fromLogin) reloadLoginOnReturn = true
    }

    /**
     * Disarms App Attestation test faults and clears AuthFlowTester reports
     * without changing account credentials.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun reset() {
        reloadLoginOnReturn = false
        resetTestOperations()
    }

    /**
     * Returns the selected account's credentialsIdentifier, with org/user
     * identity as the fallback for legacy account credentials, or null when no
     * account is selected.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun selectedOwner(): String? {
        val user = getAccountManager().currentUser
        return ownerForCredentials(user?.credentialsIdentifier, user)
    }

    /**
     * Combines redacted App Attestation/OAuth operation reports with the current
     * appAttestationEnabled value, Google Cloud project number presence and
     * selected-account state.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun report(): String {
        val manager = getSdkManager()
        val users = getAccountManager().authenticatedUsers.orEmpty()
        return JSONObject(operationSnapshot())
            .put("configured", projectConfigured)
            .put("enabled", manager.appAttestationEnabled)
            .put("warmupRequested", bridge.getMethod("appAttestationTestWarmupRequested", SalesforceSDKManager::class.java)
                .invoke(null, manager))
            .put("accountPresent", users.isNotEmpty())
            .put("selectedAccountPresent", getAccountManager().currentUser != null)
            .put("selectedAccountAlias", ownerAlias(selectedOwner()))
            .put("selectedRefreshCredentialPresent", !getAccountManager().currentUser?.refreshToken.isNullOrEmpty())
            .toString(2)
    }

    /**
     * Installs app-owned synthetic OAuth responses while retaining the current
     * SDK HTTP client's configuration.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun installTestHttpAccess() {
        if (HttpAccess.DEFAULT !is AppAttestationTestHttpAccess) {
            HttpAccess.DEFAULT = AppAttestationTestHttpAccess(HttpAccess.DEFAULT)
        }
    }

    /**
     * Applies valid launch-time App Attestation test-fault selections in
     * UI-test mode. Ignores unknown choices and refresh choices without a
     * selected account. Captures the refresh account identity once for
     * validation and fault reservation. Does not replace the SDK's Google
     * Cloud Project ID.
     *
     * This is for test purposes only and not intended for production use.
     */
    fun applyLaunch(intent: Intent) {
        if (!getSdkManager().isUiTesting) return
        if (intent.getBooleanExtra(EXTRA_RESET, false)) reset()
        for ((extra, phase) in listOf(EXTRA_CODE to "code_exchange", EXTRA_REFRESH to "refresh")) {
            val choice = intent.getStringExtra(extra) ?: continue
            if (choice !in choices) {
                w("AppAttestationControls", "Ignoring unknown App Attestation launch choice for $phase")
                continue
            }
            val owner = if (phase == "code_exchange") "next_login" else selectedOwner()
            if (owner == null) {
                w("AppAttestationControls", "Ignoring App Attestation refresh launch choice: no account is selected")
                continue
            }
            armTestFault(phase, owner, choice)
        }
    }
}

/**
 * Activity displaying runtime App Attestation settings, App Attestation
 * test-fault controls and redacted App Attestation/OAuth reports.
 *
 * This is for test purposes only and not intended for production use.
 */
class AppAttestationControlsActivity : ComponentActivity() {

    /**
     * Displays appAttestationEnabled, App Attestation test-fault selectors and
     * redacted App Attestation/OAuth reports.
     *
     * This is for test purposes only and not intended for production use.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                var codeChoice by remember { mutableStateOf("normal") }
                var refreshChoice by remember { mutableStateOf("normal") }
                var refreshSelected by remember { mutableStateOf(false) }
                var report by remember { mutableStateOf(readAttestationReport()) }
                val manager = getSdkManager()
                var enabled by remember { mutableStateOf(manager.appAttestationEnabled) }
                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    Text(stringResource(sf__aa_title))
                    Text(stringResource(sf__aa_variant))
                    Row(verticalAlignment = CenterVertically) {
                        Checkbox(enabled, onCheckedChange = {
                            manager.appAttestationEnabled = it
                            enabled = manager.appAttestationEnabled
                            report = readAttestationReport()
                        }, enabled = projectConfigured,
                            modifier = Modifier.semantics { contentDescription = ENABLED })
                        Text(stringResource(sf__aa_enabled))
                    }
                    Text(stringResource(sf__aa_selected_code, stringResource(label(codeChoice))),
                        Modifier.semantics { contentDescription = CODE_SELECTION })
                    Text(stringResource(sf__aa_selected_refresh, stringResource(label(refreshChoice))),
                        Modifier.semantics { contentDescription = REFRESH_SELECTION })
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = !refreshSelected,
                            onClick = { refreshSelected = false },
                            shape = itemShape(index = 0, count = 2),
                            modifier = Modifier.semantics { contentDescription = CODE_PHASE },
                        ) { Text(stringResource(sf__aa_phase_code)) }
                        SegmentedButton(
                            selected = refreshSelected,
                            onClick = { refreshSelected = true },
                            shape = itemShape(index = 1, count = 2),
                            modifier = Modifier.semantics { contentDescription = REFRESH_PHASE },
                        ) { Text(stringResource(sf__aa_phase_refresh)) }
                    }
                    Text(stringResource(if (refreshSelected) sf__aa_refresh else sf__aa_code))
                    choices.forEach { choice ->
                        Row(verticalAlignment = CenterVertically) {
                            RadioButton((if (refreshSelected) refreshChoice else codeChoice) == choice,
                                onClick = {
                                    if (refreshSelected) refreshChoice = choice else codeChoice = choice
                                }, modifier = Modifier.semantics {
                                    contentDescription = "aa_${if (refreshSelected) "refresh" else "code"}_$choice"
                                })
                            Text(stringResource(label(choice)))
                        }
                    }
                    Button(onClick = {
                        if (refreshSelected) arm("refresh", refreshChoice)
                        else arm("code_exchange", codeChoice,
                            intent.getBooleanExtra(FROM_LOGIN, false))
                        report = readAttestationReport()
                    }, enabled = !refreshSelected || selectedOwner() != null,
                        modifier = Modifier.semantics {
                            contentDescription = if (refreshSelected) ARM_REFRESH else ARM_CODE
                        }) {
                        Text(stringResource(if (refreshSelected) sf__aa_arm_refresh else sf__aa_arm_code))
                    }
                    Button(onClick = {
                        reset()
                        codeChoice = "normal"
                        refreshChoice = "normal"
                        report = readAttestationReport()
                    }, modifier = Modifier.semantics { contentDescription = RESET }) {
                        Text(stringResource(sf__aa_reset))
                    }
                    Button(onClick = { report = readAttestationReport() },
                        modifier = Modifier.semantics { contentDescription = REFRESH_REPORT }) {
                        Text(stringResource(sf__aa_update_report))
                    }
                    Text(report, Modifier.fillMaxWidth().semantics { contentDescription = REPORT })
                    Button(onClick = { finish() },
                        modifier = Modifier.semantics { contentDescription = DONE }) {
                        Text(stringResource(sf__aa_done))
                    }
                }
            }
        }
    }
}
