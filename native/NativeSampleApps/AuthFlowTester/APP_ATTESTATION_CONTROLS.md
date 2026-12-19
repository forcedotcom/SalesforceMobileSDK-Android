# App Attestation controls

This internal AuthFlowTester variant exercises the SDK's shared App Attestation client during OAuth authorization code exchange and OAuth token refresh. Native Login wiring is separate. Manual App Attestation controls are available at runtime, including non-debug builds; `IS_UI_TESTING` is not required for that UI. Launch extras require the SDK's debug-only UI-test mode.

## Google Cloud Project ID and appAttestationEnabled

Supply `app_attestation_config.json` in the existing `shared/test` asset input before building AuthFlowTester. Supply the Google Cloud Project ID for App Attestation as a positive JSON integer in the existing `googleCloudProjectNumber` field, for example:

```json
{"googleCloudProjectNumber": 123456789}
```

The example is synthetic. Use the fixture owner's Google Cloud Project ID for an actual run. The loader preserves numeric JSON precision and rejects strings, fractional numbers, nonpositive numbers and values outside the positive Long range. Without the asset file, AuthFlowTester uses the SDK initializer without a Google Cloud Project ID and App Attestation is disabled. AuthFlowTester retains the SDK manager singleton and its shared App Attestation client. Changing the Google Cloud Project ID requires a newly initialized app process; repeated SDK initializer calls and changes to `appAttestationEnabled` retain the original Google Cloud Project ID.

The consumer API is `SalesforceSDKManager.appAttestationEnabled` in Kotlin (`getAppAttestationEnabled()` / `setAppAttestationEnabled(boolean)` in Java). The default is true when a Google Cloud Project ID is configured for App Attestation, otherwise false. Assigning true without a Google Cloud Project ID leaves `appAttestationEnabled` false and logs a configuration warning.

SDK initialization with a Google Cloud Project ID constructs the shared App Attestation client and starts asynchronous Google Play Integrity Token Provider preparation after SDK manager singleton and HTTP initialization. SDK initialization does not wait for Google Play Integrity Token Provider preparation to complete. Assigning false to `appAttestationEnabled` does not cancel Google Play Integrity Token Provider preparation, and assigning true again reuses the App Attestation client. An early Token request shares pending startup preparation instead of starting a competing preparation. Failed preparation remains retryable, and invalid-Token-Provider recovery requests a fresh preparation once.

Reading the OAuth browser-flow decision or redacted App Attestation report does not request a Salesforce App Attestation ECA Plug-In challenge, request a Google Play Integrity Token or generate App Attestation. `warmupRequested` records that SDK initialization requested Google Play Integrity Token Provider preparation; it does not establish that the preparation task started or completed, or that Google Play Integrity or Salesforce accepted an Attestation. Changing `appAttestationEnabled` does not schedule another Google Play Integrity Token Provider preparation attempt.

`appAttestationClient` returns the shared cached App Attestation client independently of `appAttestationEnabled`. `appAttestationClientIfEnabled` returns the same App Attestation client only when `appAttestationEnabled` is currently true. Both properties return null without a Google Cloud Project ID. An available App Attestation client does not establish successful Google Play Integrity Token Provider preparation. OAuth token operations confirm their captured `appAttestationEnabled` value is true before reading `appAttestationClient`; later `appAttestationEnabled` changes therefore cannot mix enabled and disabled App Attestation behavior within that OAuth token operation. SDK calls that depend on the current `appAttestationEnabled` value use `appAttestationClientIfEnabled`. Both App Attestation client properties are Kotlin-internal to the SalesforceSDK module.

OAuth browser authorization captures `appAttestationEnabled` in the browser attempt's LoginViewModel. That captured value selects the OAuth authorization flow and governs App Attestation during OAuth authorization code exchange. Redirect routing and flow telemetry retain the selected flow even when `appAttestationEnabled` changes after the OAuth authorization URL is built. OAuth token refresh and direct OAuth token calls capture `appAttestationEnabled` at OAuth token operation entry. Changes to `appAttestationEnabled` affect the next OAuth token operation and do not cancel an in-flight OAuth token operation. Independent browser, OAuth web-server flow, custom-tab and front-door bridge settings retain their existing behavior. Assigning false to `appAttestationEnabled` removes App Attestation's requirement to select OAuth web-server flow. Existing front-door bridge precedence remains. A bridge code exchange without a locally generated browser authorization attempt captures `appAttestationEnabled` when the OAuth token operation starts.

OAuth authorization URL replacements retain the published URL's selected flow, OAuth login server, OAuth configuration, PKCE verifier and App Attestation transaction until background generation returns successfully. A replacement cancelled before main-context publication leaves that published token-exchange state unchanged. Successful generation publishes the matching token-exchange state before notifying authorization URL observers. This does not add general arbitration between overlapping login-generation jobs.

The OAuth token request's server hostname and OAuth client ID supply the Salesforce App Attestation ECA Plug-In challenge context, independently of the selected login server. Salesforce login-pool hosts, including production login variants, sandbox login and Welcome, and non-HTTPS or hostless OAuth endpoints are excluded before Salesforce App Attestation ECA Plug-In challenge requests, Google Play Integrity Token requests and App Attestation generation. These endpoint exclusions do not suppress Google Play Integrity Token Provider preparation during SDK initialization. A missing OAuth client ID prevents Salesforce App Attestation ECA Plug-In challenge requests and App Attestation generation for ordinary token forms. JWT-bearer forms carry no client_id field, so they resolve the configured OAuth client for their token server without altering the JWT token form. Ordinary OAuth token handling without App Attestation remains in the SDK.

## Browser and OAuth token refresh controls

Open **App Attestation controls** from the login screen or authenticated AuthFlowTester screen. The App Attestation controls entry is installed after LoginActivity creation so SDK login content setup cannot remove the entry. Existing REST API, access-token revoke and concurrent-request UI remains available.

Use **Code exchange** or **Token refresh** to choose the phase shown by the shared seven-option list. Each phase retains its own selected option when switching views, and both selection summaries remain part of either view. The summaries describe selected options; the report separately describes armed and consumed reservations. Switching views does not arm, reset or consume a test fault. Both phases can have independent faults armed at the same time. Reset clears both phases.

Select App Attestation test faults independently for OAuth browser authorization and OAuth token refresh. **Arm next OAuth browser authorization attempt** reserves the selected App Attestation test fault for the next browser authorization attempt. When opened from login, returning to login generates a fresh OAuth authorization URL. The browser attempt's LoginViewModel retains the selected App Attestation test fault and captured `appAttestationEnabled` value. SDK thread context transfers the captured appAttestationEnabled value and an opaque app-owned test reservation to synchronous OAuth authorization code exchange. Another browser authorization attempt cannot consume the reserved App Attestation test fault. There is no global registry keyed by PKCE verifier or credential token. Abandoned LoginViewModels release their App Attestation snapshots normally.

**Arm next OAuth token refresh** targets the selected account's `credentialsIdentifier`, or its org/user identity for legacy account credentials without `credentialsIdentifier`. Switching accounts does not transfer the App Attestation test fault. Each matching OAuth token operation consumes its reserved App Attestation test fault once, before Salesforce App Attestation ECA Plug-In challenge acquisition and App Attestation generation. OAuth token operations without a matching reservation use normal App Attestation behavior. Google Play Integrity Token Provider recovery reuses that OAuth token operation's Salesforce App Attestation ECA Plug-In challenge hash input for the Integrity Token request. A DPoP nonce retry reuses the OAuth request's App Attestation parameter value and generates its ordinary new DPoP header; the DPoP retry cannot consume another App Attestation test fault.

| App Attestation test-fault selector | Behavior |
| --- | --- |
| `normal` | Request a Salesforce App Attestation ECA Plug-In challenge, generate a Google Play Integrity Token and include the App Attestation parameter, with the actual OAuth token response. |
| `omit_parameter` | Generate App Attestation, then omit the entire OAuth `attestation` parameter. An empty App Attestation envelope is not sent. |
| `skip_challenge_acquisition` | Skip Salesforce App Attestation ECA Plug-In challenge requests, Google Play Integrity Token requests and App Attestation generation. This does not establish that the Salesforce App Attestation ECA Plug-In challenge cache is empty. |
| `different_challenge_hash` | Fetch a Salesforce App Attestation ECA Plug-In challenge and alter its input hashed for the Google Play Integrity Token request. |
| `local_provider_failure` | Fetch a Salesforce App Attestation ECA Plug-In challenge, then simulate an unavailable Google Play Integrity Token without generating App Attestation. Continue the ordinary OAuth token request without inventing an OAuth error response. |
| `app_attest_failed` | Return one labelled synthetic terminal OAuth App Attestation error response through the SDK's OAuth response parser. |
| `app_attest_failed_retry` | Return one labelled synthetic retryable OAuth App Attestation error response through the SDK's OAuth response parser. |

Injected OAuth App Attestation error responses do not send an OAuth token HTTP request. Salesforce App Attestation ECA Plug-In challenge requests, Google Play Integrity Token requests and App Attestation generation still precede the injected OAuth response. Synthetic OAuth responses exercise SDK response handling; they do not establish an actual Salesforce or Google Play Integrity outage. Exceptions during App Attestation generation retain the SDK's existing behavior until the separately prepared App Attestation failure-continuation change is reviewed and integrated. App Attestation control results do not qualify another source build or app installation identity.

**Reset App Attestation faults and counters** clears App Attestation test-fault reservations and OAuth token operation observations, including reserved and in-flight test faults. Browser attempts retain their captured `appAttestationEnabled` values. Reset does not restore or delete account credentials, rotate DPoP keys, log an account in or override terminal OAuth error cleanup. Late Google Play Integrity Token Provider and Integrity Token callbacks remain attached to the discarded OAuth token operation observation and cannot republish that observation. Reset cannot withdraw an HTTP request already sent; collect that HTTP response before resetting App Attestation controls.

## Redacted App Attestation and OAuth observations

**Update redacted App Attestation report** reads App Attestation state on demand. The report distinguishes Google Cloud Project ID configuration presence, `appAttestationEnabled`, Google Play Integrity Token Provider preparation, OAuth `attestation` parameter inclusion and parsed OAuth token outcomes. OAuth token operations have per-reset numeric IDs, OAuth grant phases and anonymous account aliases; the selected account's alias is reported separately. The report excludes credentials identifiers, Salesforce App Attestation ECA Plug-In challenge values, raw OAuth errors, App Attestation parameter values, OAuth tokens, Google Play Integrity Tokens and cryptographic keys.

Counters distinguish Salesforce App Attestation ECA Plug-In challenge requests, Google Play Integrity Token Provider preparation, Google Play Integrity Token requests, Google Play Integrity task callbacks, OAuth token HTTP attempts, synthetic OAuth responses and OAuth token operation finalization calls. Google Play Integrity task callbacks can arrive after OAuth token operation completion. Counters are scoped to the observed OAuth token operation. SDK-initialization Google Play Integrity Token Provider preparation is reported separately through `warmupRequested`, without being counted again in the OAuth token operation. `tokenBuilderCompletions` counts calls to the OAuth token operation's finalization method, so a value greater than one exposes repeated finalization. App Attestation generation and OAuth token outcomes are finalized on the first call. This counter does not count REST callers waiting for token refresh or application callbacks; use the existing concurrent-request UI and SDK tests for those counts. `parameterPresent` indicates that the OAuth `attestation` parameter was attached; it does not establish Google Play Integrity or Salesforce acceptance. `resultOrigin` is `not_received` until a parsed OAuth token outcome is recorded, including when request handling ends before a response. Recorded outcomes distinguish `injected_oauth_response` from `sdk_transport`; an SDK HTTP response alone does not establish successful App Attestation with a genuine Google Play Integrity Token. Account and refresh-credential presence are read when the report is requested; terminal OAuth error cleanup is observable without displaying account credentials. Reports retain the most recent 50 OAuth token operations.

Anonymous account aliases are opaque `account_…` labels, stable within one App Attestation controls reset generation. Reset or an app process restart produces fresh labels. Alias derivation uses a private random process salt and the reset generation, without keeping a growing credentials-identity-to-alias map. The most recent 50 operation reports retain their recorded aliases; armed test faults continue to retain their account selectors until consumed, disarmed or reset.

The `preparation` field changes from `preparing` to `preparation_aborted` when its OAuth token operation finishes before an App Attestation generation outcome was recorded, including when Salesforce App Attestation ECA Plug-In challenge acquisition or Google Play Integrity Token Provider preparation throws. Existing terminal outcomes remain intact, and later Google Play Integrity Task callbacks still update their counters.

## Internal App Attestation controls and automation

App Attestation test-fault selection, reservations, reset generations, account aliases, synthetic OAuth responses and JSON reports live in AuthFlowTester's `AppAttestationTestOperations`. These application classes are outside the published SalesforceSDK library. SDK `AppAttestationContext` retains the captured appAttestationEnabled value and transaction scope. Existing SDK debug/release source sets select concrete token coordination, platform requests and initialization implementations. Both perform real SDK work. Only debug includes `AppAttestationTestHooks`, fault reservations, stage callbacks and warm-up observations; release contains no callback controller, test reservation field or warm-up test flag.

AuthFlowTester registers its controller through reflection proxies because it is a separate Kotlin module and cannot directly reference SDK-internal declarations. Runtime callbacks use the retained interface; the SDK does not repeatedly resolve reflection classes or methods for OAuth requests. Hook-dependent SDK fixtures run against SDK debug and install and restore controlled callbacks. Normal token tests also run without any hook contract. No shared production test-access Boolean is introduced.

### Debug-only SDK test-hook boundary

`AppAttestationTestHooks` is Kotlin-internal but its JVM class and members remain callable from Java and reflection. Only SDK debug retains the following source-declared test surface:

| Declaration | Retained members |
| --- | --- |
| `AppAttestationTestHooks` | `appAttestationTestInstall`, `appAttestationTestReserveLogin`, `appAttestationTestBeginOperation`, `appAttestationTestBindOperation`, `appAttestationTestRestoreOperation`, `appAttestationTestCurrentOperation`, `appAttestationTestWarmupRequested` |
| `AppAttestationTestHooks.Controller` | `reserveLogin`, `beginOperation` |
| `AppAttestationTestHooks.Operation` | `beforeChallenge`, `challengeInput`, `attestationParameter`, `onEvent`, `onTokenResult`, `onFinished` |
| `AppAttestationTestHooks.Event` | `DISABLED`, `UNSUPPORTED_SERVER`, `CLIENT_UNAVAILABLE`, `GENERATION_STARTED`, `CHALLENGE_UNAVAILABLE`, `ATTESTATION_UNAVAILABLE`, `ATTESTATION_CREATED`, `CHALLENGE_REQUESTED`, `PROVIDER_PREPARATION_REQUESTED`, `INTEGRITY_TOKEN_REQUESTED`, `INTEGRITY_TASK_CALLBACK_RECEIVED` |

The root object and three nested types carry `@Keep` because the separate test application discovers their names and callback signatures at runtime. The common `GooglePlayAppIntegrityClient` owns provider preparation/cache/retry, request hashing and raw Integrity Token retrieval. `AppAttestationClient` retains Salesforce Challenge acquisition and Attestation encoding. `AppAttestationOAuthTokenRequest` coordinates the OAuth token operation. Build-type-specific `GooglePlayAppIntegrityRequests` and `SalesforceAppAttestationChallengeRequests` perform their platform calls; debug adds stage observations. Serialization, DPoP transport and token-response parser algorithms remain common. The existing SDK debug build supplies test controls; the normal SDK release build excludes their source definitions. No additional build type, module or generated SDK source is introduced. Fault selection, account aliases, synthetic-response construction and reporting remain in the test application; they are absent from the SDK release AAR. The SDK callback contract carries no OAuth HTTP Request or Response. AuthFlowTester adds its own token-endpoint interceptor to the existing HTTP client, retaining ordinary transport and restoring the previous app operation when SDK finalization completes. Compiler-generated object and enum members are additional JVM machinery, not additional test features.

The installed controller defaults to null. Ordinary applications do not install it and cannot select the test application's faults through `appAttestationEnabled`. In the debug SDK, installing a controller explicitly permits local test code to modify App Attestation stages and observe parsed OAuth outcomes. It does not supply an SDK OAuth-response replacement callback. The installer accepts only a controller, without authenticating the calling application or checking its package name. Kotlin-internal visibility and test-only documentation do not enforce a JVM access restriction. These debug-only hooks are absent from the published release AAR and are outside the supported application API; applications should use `SalesforceSDKManager.appAttestationEnabled` for runtime enablement. Each source-declared hook type, method and event carries the testing-only documentation disclaimer. No claim of server-side acceptance follows from a locally substituted response.

Stable App Attestation control accessibility descriptions:

| Purpose | ID |
| --- | --- |
| Open App Attestation controls | `aa_open_controls` |
| `appAttestationEnabled` | `aa_enabled` |
| Visible OAuth phase | `aa_phase_code_exchange` / `aa_phase_refresh` |
| Selected option summaries | `aa_code_selection` / `aa_refresh_selection` |
| Browser App Attestation test-fault selector | `aa_code_<choice>` |
| OAuth refresh App Attestation test-fault selector | `aa_refresh_<choice>` |
| Reserve browser / OAuth refresh test fault | `aa_arm_code_exchange` / `aa_arm_refresh` |
| Reset App Attestation controls | `aa_reset` |
| Read/update App Attestation report | `aa_report` / `aa_refresh_report` |
| Return to authentication | `aa_done` |

`AppAttestationControlsPageObject` exposes the App Attestation controls. Its selection and arm methods show the corresponding phase before locating its existing option/action selector. Optional AuthFlowTesterActivity launch extras are `AA_RESET` (boolean), `AA_CODE_EXCHANGE` and `AA_REFRESH` (App Attestation test-fault selector strings). `AA_REFRESH` requires a current account. These extras are applied only when `IS_UI_TESTING` is true in a debug build. Unknown choices and refresh choices without a selected account are ignored with a warning, leaving valid independent selections available. Release and ordinary launches ignore the extras. Launch extras complement the App Attestation runtime controls without replacing the Google Cloud Project ID or setting `appAttestationEnabled` true without a Google Cloud Project ID.

Focused SDK tests are `AppAttestationContextTest`, `AppAttestationControlTokenTests`, SDK-manager initialization/enablement tests and `LoginViewModelTest` flow-selection regressions. They use controlled SDK callbacks, Salesforce App Attestation ECA Plug-In challenge transport and Google Play Integrity dependencies to exercise normal and intercepted generation, callback binding, captured enablement, provider recovery and DPoP nonce retry. AuthFlowTester's `AppAttestationTestOperationsTest` covers actual app-owned selection, account/phase isolation, reset, redaction and installation of its real proxy adapter through the SDK contract. `AppAttestationControlUiTests` covers the runtime UI. App-policy tests and labelled unavailable-provider simulation do not establish genuine provider-failure handling or signed-app acceptance. Native Login wiring and genuine provider qualification remain separate integration evidence. Current test execution and compilation status are recorded independently from these prepared cases.

Existing SDK initializer signatures and numeric Google Cloud Project ID configuration remain unchanged. Common SDK initialization reads the Kotlin-internal `appAttestationClient` lazy property to serialize App Attestation client construction and start Google Play Integrity Token Provider preparation before the first Google Play Integrity Token request. No new Boolean SDK constructor parameter is introduced.

## App Attestation client construction and hostname updates

The Kotlin-internal `appAttestationClient` property directly uses synchronized lazy construction. SDK initialization explicitly reads `appAttestationClient` after singleton and HTTP setup, so lazy storage does not postpone Google Play Integrity Token Provider preparation until OAuth token use.

Authentication configuration assigns the Salesforce App Attestation API hostname directly to the shared App Attestation client's `apiHostName`, even when `appAttestationEnabled` is false. The SDK manager keeps no duplicate hostname property. Authentication configuration checks coroutine cancellation before assigning the hostname and before invoking completion. Synchronous runtime failures during startup warm-up are logged with their exception type and message, allowing SDK initialization to complete. Failed App Attestation client construction is not cached, so later client access can retry. Fatal errors still propagate. Direct App Attestation client access, including authentication configuration, retains its existing exception behavior.

An asynchronous Google Play Integrity Token Provider preparation failure leaves the App Attestation client cached. Ordinary App Attestation generation retains its existing Google Play Integrity Token Provider preparation/recovery behavior. An App Attestation client reference does not establish that Google Play Integrity Token Provider preparation succeeded.

## Callback contract and prepared coverage

The SDK retains an internal `AppAttestationTestHooks.Event` enum for optional stage observations. AuthFlowTester maps the retained enum names through its reflection adapter. `PROVIDER_PREPARATION_REQUESTED` records a Google Play Integrity Token Provider preparation attempt, `INTEGRITY_TOKEN_REQUESTED` records a Google Play Integrity Token request attempt, and `INTEGRITY_TASK_CALLBACK_RECEIVED` records an observed preparation or Token Task callback. These events do not establish successful preparation or Token generation. Existing report keys `providerPreparations`, `providerRequests` and `providerCallbacks` retain their meanings and names.

Prepared adapter tests cover the complete retained callback signatures, nullable policy results, account and browser-reservation forwarding, both OAuth grants and every SDK event. A separate composition case calls the actual SDK token endpoint implementation with App Attestation disabled and a synthetic OAuth error; its app-owned interceptor bypasses ordinary HTTP execution and its explicit Bearer token type avoids DPoP key lookup. Generation-policy fixtures use enabled App Attestation settings. These source cases distinguish direct app-policy transformations from SDK token-path composition; they do not qualify enabled real-provider behavior or provider preparation at app startup. Compilation and execution status are recorded separately in the local review evidence.

Controlled UI integration tests connect browser fault arming through the production lifecycle callback and SDK authorization capture to actual code exchange. Selected-account refresh tests use the public SDK refresh API in both `refresh_token` and `hybrid_refresh` modes; both belong to the `refresh` control phase. Launch/reset tests retain the selected account and credentials. Lifecycle scheduling, account selection and HTTP responses are controlled, without starting a login WebView, external browser or genuine provider operation.

## Release configuration verification

AuthFlowTester explicitly consumes SDK debug in both app build types. Verify its reflection adapter and controls in debug and non-debuggable release APKs. The latter qualifies a non-debuggable test application using SDK debug; it does not qualify the published release SDK. Verify the clean SDK release AAR and its normal behavior separately. The repository's AuthFlowTester release configuration currently disables minification. For local instrumentation, select the release test target and use existing local debug signing for installation without changing release debuggability or optimization. For example, save this Gradle init script outside the source tree:

```groovy
gradle.beforeProject { project ->
    if (project.path == ':native:NativeSampleApps:AuthFlowTester') {
        project.plugins.withId('com.android.application') {
            project.extensions.getByName('androidComponents').finalizeDsl { android ->
                android.testBuildType = 'release'
                android.buildTypes.getByName('release').signingConfig =
                        android.signingConfigs.getByName('debug')
            }
        }
    }
}
```

Build `:native:NativeSampleApps:AuthFlowTester:assembleRelease` and `:native:NativeSampleApps:AuthFlowTester:assembleReleaseAndroidTest` with that init script. Install the APKs named by their release `output-metadata.json` files on an isolated test emulator. Omit `app_attestation_config.json` and disable network access for controlled-only checks. Run `AppAttestationProjectConfigTest`, `AppAttestationTestOperationsTest`, `AppAttestationControlIntegrationTest` and `AppAttestationControlUiTests` with AndroidJUnitRunner. These cases verify retained interface discovery, controller installation, every callback and event, report generation, runtime controls and SDK token-path composition.

Record the release settings, APK hashes and individual test results. Local debug signing qualifies the non-debuggable test application and its debug-SDK reflection behavior; it does not qualify a Play signing identity, Google Play Integrity acceptance or genuine Salesforce authentication. If release shrinking is enabled later, repeat this verification on that configuration. Shrinker name-retention inspection alone does not establish that a packaged app runs successfully.

## Independent SDK release acceptance

The existing SDK CI instrumentation lane builds the default debug Android test APK. AuthFlowTester also deliberately selects SDK debug for both app build types. Neither lane alone establishes that the published release SDK excludes test hooks or retains ordinary authentication behavior.

Verify the release SDK independently:

- Inspect the actual release AAR, including nested JAR entries and Kotlin metadata, for App Attestation test controllers, installers, callback interfaces, debug reservations and warm-up observation state. These must be absent; verify their presence in SDK debug as a positive control.
- Inspect the sources JAR selected by the release publication metadata, together with its POM and module metadata. Confirm that artifact hashes match the built release outputs and that debug-only sources and dependencies are absent.
- Check Java consumer compilation and reflection class lookup against both SDK artifacts. The App Attestation hook type must resolve with SDK debug and be unavailable with SDK release. Ordinary Kotlin-internal SDK implementation helpers are a separate JVM visibility boundary.
- Run hook-independent authorization, OAuth token and DPoP regressions against SDK release. Keep hook-dependent cases in their debug lane and record any excluded test files explicitly. A debuggable instrumentation host required by a mocking tool does not make the SDK under test a debug artifact; verify the SDK variant separately.
- Check AuthFlowTester launch behavior independently with the app's `BuildConfig.DEBUG` and installed manifest debuggability. Debug fixtures must activate UI-test mode; non-debuggable apps must ignore launch fault extras while preserving manual controls.

Keep the existing debug coverage when adopting a permanent CI release-artifact guard and a focused release-runtime lane. Those checks require separate CI wiring; local artifact inspection and controlled release-runtime results do not establish that CI already enforces them. Genuine provider acceptance, Play signing and Salesforce authentication remain separate qualification.
