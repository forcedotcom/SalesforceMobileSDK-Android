# App Attestation controls

This internal AuthFlowTester variant exercises the SDK's shared App Attestation client during OAuth authorization code exchange and OAuth token refresh. Native Login wiring is separate. App Attestation controls are available at runtime, including non-debug builds; `IS_UI_TESTING` is not required.

## Google Cloud Project ID and appAttestationEnabled

Supply `app_attestation_config.json` in the existing `shared/test` asset input before building AuthFlowTester. Supply the Google Cloud Project ID for App Attestation as a positive JSON integer in the existing `googleCloudProjectNumber` field, for example:

```json
{"googleCloudProjectNumber": 123456789}
```

The example is synthetic. Use the fixture owner's Google Cloud Project ID for an actual run. The loader rejects JSON strings, fractional numbers and nonpositive numbers. Without the asset file, AuthFlowTester uses the SDK initializer without a Google Cloud Project ID and App Attestation is disabled. AuthFlowTester retains the SDK manager singleton and its shared App Attestation client. Changing the Google Cloud Project ID requires a newly initialized app process; repeated SDK initializer calls and changes to `appAttestationEnabled` retain the original Google Cloud Project ID.

The consumer API is `SalesforceSDKManager.appAttestationEnabled` in Kotlin (`getAppAttestationEnabled()` / `setAppAttestationEnabled(boolean)` in Java). The default is true when a Google Cloud Project ID is configured for App Attestation, otherwise false. Assigning true without a Google Cloud Project ID leaves `appAttestationEnabled` false and logs a configuration warning.

SDK initialization with a Google Cloud Project ID constructs the shared App Attestation client and starts asynchronous Google Play Integrity Token Provider preparation after SDK manager singleton and HTTP initialization. SDK initialization does not wait for Google Play Integrity Token Provider preparation to complete. Assigning false to `appAttestationEnabled` does not cancel Google Play Integrity Token Provider preparation, and assigning true again reuses the App Attestation client. Existing recovery from an invalid Google Play Integrity Token Provider remains separate from SDK initialization.

Reading the OAuth browser-flow decision or redacted App Attestation report does not request a Salesforce Challenge, request a Google Play Integrity Token or generate App Attestation. `warmupRequested` records that SDK initialization requested Google Play Integrity Token Provider preparation; it does not establish that the preparation task started or completed, or that Google Play Integrity or Salesforce accepted an Attestation. Changing `appAttestationEnabled` does not schedule another Google Play Integrity Token Provider preparation attempt.

`appAttestationClient` returns the shared cached App Attestation client independently of `appAttestationEnabled`. `appAttestationClientIfEnabled` returns the same App Attestation client only when `appAttestationEnabled` is currently true. Both properties return null without a Google Cloud Project ID. An available App Attestation client does not establish successful Google Play Integrity Token Provider preparation. OAuth token operations confirm their captured `appAttestationEnabled` value is true before reading `appAttestationClient`; later `appAttestationEnabled` changes therefore cannot mix enabled and disabled App Attestation behavior within that OAuth token operation. SDK calls that depend on the current `appAttestationEnabled` value use `appAttestationClientIfEnabled`. Both App Attestation client properties are Kotlin-internal to the SalesforceSDK module.

OAuth browser authorization captures `appAttestationEnabled` in the browser attempt's LoginViewModel. That captured value selects the OAuth authorization flow and governs App Attestation during OAuth authorization code exchange, including when `appAttestationEnabled` changes while the OAuth authorization URL is being built. OAuth token refresh and direct OAuth token calls capture `appAttestationEnabled` at OAuth token operation entry. Changes to `appAttestationEnabled` affect the next OAuth token operation and do not cancel an in-flight OAuth token operation. Independent browser, OAuth web-server flow, custom-tab and front-door bridge settings retain their existing behavior. Assigning false to `appAttestationEnabled` removes App Attestation's requirement to select OAuth web-server flow. Existing front-door bridge precedence remains. A bridge code exchange without a locally generated browser authorization attempt captures `appAttestationEnabled` when the OAuth token operation starts.

The OAuth token request's server hostname and OAuth client ID supply the Salesforce Challenge context, independently of the selected login server. Salesforce login-pool hosts, including production login variants, sandbox login and Welcome, and non-HTTPS or hostless OAuth endpoints are excluded before Salesforce Challenge requests, Google Play Integrity Token requests and App Attestation generation. These endpoint exclusions do not suppress Google Play Integrity Token Provider preparation during SDK initialization. A missing OAuth client ID prevents Salesforce Challenge requests and App Attestation generation. Ordinary OAuth token handling without App Attestation remains in the SDK.

## Browser and OAuth token refresh controls

Open **App Attestation controls** from the login screen or authenticated AuthFlowTester screen. The App Attestation controls entry is installed after LoginActivity creation so SDK login content setup cannot remove the entry. Existing REST API, access-token revoke and concurrent-request UI remains available.

Select App Attestation test faults independently for OAuth browser authorization and OAuth token refresh. **Arm next OAuth browser authorization attempt** reserves the selected App Attestation test fault for the next browser authorization attempt. When opened from login, returning to login generates a fresh OAuth authorization URL. The browser attempt's LoginViewModel retains the selected App Attestation test fault and captured `appAttestationEnabled` value. Internal thread context transfers both App Attestation settings to synchronous OAuth authorization code exchange. Another browser authorization attempt cannot consume the reserved App Attestation test fault. There is no global registry keyed by PKCE verifier or credential token. Abandoned LoginViewModels release their App Attestation snapshots normally.

**Arm next OAuth token refresh** targets the selected account's `credentialsIdentifier`, or its org/user identity for legacy account credentials without `credentialsIdentifier`. Switching accounts does not transfer the App Attestation test fault. Each matching OAuth token operation consumes its reserved App Attestation test fault once, before Salesforce Challenge acquisition and App Attestation generation. OAuth token operations without a matching reservation use normal App Attestation behavior. Google Play Integrity Token Provider recovery reuses that OAuth token operation's Salesforce Challenge hash input for the Integrity Token request. A DPoP nonce retry reuses the OAuth request's App Attestation parameter value and generates its ordinary new DPoP header; the DPoP retry cannot consume another App Attestation test fault.

| App Attestation test-fault selector | Behavior |
| --- | --- |
| `normal` | Request a Salesforce Challenge, generate a Google Play Integrity Token and include the App Attestation parameter, with the actual OAuth token response. |
| `omit_parameter` | Generate App Attestation, then omit the entire OAuth `attestation` parameter. An empty App Attestation envelope is not sent. |
| `skip_challenge_acquisition` | Skip Salesforce Challenge requests, Google Play Integrity Token requests and App Attestation generation. This does not establish that Salesforce's Challenge cache is empty. |
| `different_challenge_hash` | Fetch a Salesforce Challenge and alter the Salesforce Challenge input hashed for the Google Play Integrity Token request. |
| `local_provider_failure` | Fetch a Salesforce Challenge, then simulate an unavailable Google Play Integrity Token without generating App Attestation. Continue the ordinary OAuth token request without inventing an OAuth error response. |
| `app_attest_failed` | Return one labelled synthetic terminal OAuth App Attestation error response through the SDK's OAuth response parser. |
| `app_attest_failed_retry` | Return one labelled synthetic retryable OAuth App Attestation error response through the SDK's OAuth response parser. |

Injected OAuth App Attestation error responses do not send an OAuth token HTTP request. Salesforce Challenge requests, Google Play Integrity Token requests and App Attestation generation still precede the injected OAuth response. Synthetic OAuth responses exercise SDK response handling; they do not establish an actual Salesforce or Google Play Integrity outage. Exceptions during App Attestation generation retain the SDK's existing behavior until the separately prepared App Attestation failure-continuation change is reviewed and integrated. App Attestation control results do not qualify another source build or app installation identity.

**Reset App Attestation faults and counters** clears App Attestation test-fault reservations and OAuth token operation observations, including reserved and in-flight test faults. Browser attempts retain their captured `appAttestationEnabled` values. Reset does not restore or delete account credentials, rotate DPoP keys, log an account in or override terminal OAuth error cleanup. Late Google Play Integrity Token Provider and Integrity Token callbacks remain attached to the discarded OAuth token operation observation and cannot republish that observation. Reset cannot withdraw an HTTP request already sent; collect that HTTP response before resetting App Attestation controls.

## Redacted App Attestation and OAuth observations

**Update redacted App Attestation report** reads App Attestation state on demand. The report distinguishes Google Cloud Project ID configuration presence, `appAttestationEnabled`, Google Play Integrity Token Provider preparation, OAuth `attestation` parameter inclusion and parsed OAuth token outcomes. OAuth token operations have per-reset numeric IDs, OAuth grant phases and anonymous account aliases; the selected account's alias is reported separately. The report excludes credentials identifiers, Salesforce Challenge values, raw OAuth errors, App Attestation parameter values, OAuth tokens, Google Play Integrity Tokens and cryptographic keys.

Counters distinguish Salesforce Challenge requests, Google Play Integrity Token Provider preparation, Google Play Integrity Token requests, Google Play Integrity task callbacks, OAuth token HTTP attempts, synthetic OAuth responses and OAuth token operation completion. Google Play Integrity task callbacks can arrive after OAuth token operation completion. Counters are scoped to the observed OAuth token operation. SDK-initialization Google Play Integrity Token Provider preparation is reported separately through `warmupRequested`, without being counted again in the OAuth token operation. OAuth token operation completion does not count REST callers waiting for token refresh or application callbacks; use the existing concurrent-request UI and SDK tests for those counts. `parameterPresent` indicates that the OAuth `attestation` parameter was attached; it does not establish Google Play Integrity or Salesforce acceptance. `resultOrigin` distinguishes injected OAuth responses from SDK HTTP transport responses; an SDK HTTP response alone does not establish successful App Attestation with a genuine Google Play Integrity Token. Account and refresh-credential presence are read when the report is requested; terminal OAuth error cleanup is observable without displaying account credentials. Reports retain the most recent 50 OAuth token operations.

## Internal App Attestation controls and automation

App Attestation test-fault selection lives in Kotlin-internal `AppAttestationOperations`, outside the consumer SDK API. AuthFlowTester uses an explicitly retained reflection bridge. Bridge installation checks the actual application context package. SDK tests use a separate internal test switch. The AuthFlowTester package check limits test-control access; it does not establish a security boundary against arbitrary code executing in the same process. App Attestation test controls are available in non-debug AuthFlowTester builds. No general consumer SDK App Attestation bypass API is added. `@Keep` retains the reflection bridge when shrinking AuthFlowTester.

Stable App Attestation control accessibility descriptions:

| Purpose | ID |
| --- | --- |
| Open App Attestation controls | `aa_open_controls` |
| `appAttestationEnabled` | `aa_enabled` |
| Browser App Attestation test-fault selector | `aa_code_<choice>` |
| OAuth refresh App Attestation test-fault selector | `aa_refresh_<choice>` |
| Reserve browser / OAuth refresh test fault | `aa_arm_code_exchange` / `aa_arm_refresh` |
| Reset App Attestation controls | `aa_reset` |
| Read/update App Attestation report | `aa_report` / `aa_refresh_report` |
| Return to authentication | `aa_done` |

`AppAttestationControlsPageObject` exposes the App Attestation controls. Optional AuthFlowTesterActivity launch extras are `AA_RESET` (boolean), `AA_CODE_EXCHANGE` and `AA_REFRESH` (App Attestation test-fault selector strings). `AA_REFRESH` requires a current account. Launch extras complement the App Attestation runtime controls without replacing the Google Cloud Project ID or setting `appAttestationEnabled` true without a Google Cloud Project ID.

Focused tests are `AppAttestationControlsTest`, `AppAttestationControlTokenTests`, SDK manager `appAttestationEnabled`/singleton tests, `LoginViewModelTest` OAuth flow-selection regressions and `AppAttestationControlUiTests`. These tests exercise production App Attestation generation and OAuth token success using controlled HTTP transport and Google Play Integrity dependencies. They cover independent App Attestation test faults, account/OAuth-grant isolation, `appAttestationEnabled` capture timing, Salesforce Challenge input retention through Google Play Integrity Token Provider recovery, test-control reset and report redaction. Salesforce login-pool endpoint exclusion is exercised through production OAuth token handling. Native Login wiring, broader OAuth error/DPoP/account-credential assertions and genuine signed-app Google Play Integrity acceptance require separate integration evidence.

Existing SDK initializer signatures and numeric Google Cloud Project ID configuration remain unchanged. Common SDK initialization reads the Kotlin-internal `appAttestationClient` lazy property to serialize App Attestation client construction and start Google Play Integrity Token Provider preparation before the first Google Play Integrity Token request. No new Boolean SDK constructor parameter is introduced.

## App Attestation client construction and hostname updates

The Kotlin-internal `appAttestationClient` property directly uses synchronized lazy construction. SDK initialization explicitly reads `appAttestationClient` after singleton and HTTP setup, so lazy storage does not postpone Google Play Integrity Token Provider preparation until OAuth token use.

Authentication configuration assigns the Salesforce App Attestation API hostname directly to the shared App Attestation client's `apiHostName`, even when `appAttestationEnabled` is false. The SDK manager keeps no duplicate hostname property. Authentication configuration checks coroutine cancellation before assigning the hostname and before invoking completion. Unexpected synchronous App Attestation client construction exceptions propagate during SDK initialization or authentication configuration; no local warning-and-continue fallback is added.

An asynchronous Google Play Integrity Token Provider preparation failure leaves the App Attestation client cached. Ordinary App Attestation generation retains its existing Google Play Integrity Token Provider preparation/recovery behavior. An App Attestation client reference does not establish that Google Play Integrity Token Provider preparation succeeded.
