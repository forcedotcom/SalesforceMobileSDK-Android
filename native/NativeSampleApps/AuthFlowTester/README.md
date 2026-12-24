# AuthFlowTester

A native Android sample app for the Salesforce Mobile SDK that serves as the primary vehicle for **UI automation testing** of authentication flows. The app displays OAuth credentials, token details, and user information after login, enabling end-to-end validation of the SDK's authentication infrastructure.

## Request User-Agent evidence (UI tests only)

Launching with `IS_UI_TESTING=true` enables the final-header capture in the SDK HTTP
network interceptor. **User Credentials → Other → Request User Agents** shows the
newest 200 observations as `<path> · <userKey> · <userAgent>`. The existing **Last
Token Request User Agent** and **Captured Token Request Count** rows remain unchanged.
The section and its JSON export field are absent outside UI-test mode or when empty.

The `Other` export includes a `Request User Agents` array. Each object contains only
`path` (URL path), `userKey` (`orgId/userId` or `unknown`), `userAgent` (the final wire
header), and `seq` (a monotonically increasing integer). Capture excludes hosts,
queries, fragments, bodies, authorization headers, tokens, and DPoP proofs. This
privacy constraint applies to the new request evidence, not the existing credentials
export, which intentionally contains credentials and must still be handled securely.

Ownership comes only from the request's account tag, never the mutable current user.
Initial token exchange and pre-account identity traffic remain `unknown`. Capture
resets on UI-test Activity launch, including same-process relaunch. Logout removes
that owner's entries and rejects late completions; a subsequent login re-enables the
owner. Unknown observations remain available for diagnostics.

`AuthFlowTesterPageObject.getCapturedRequestUserAgents()` reads typed entries from
the credentials UI; `getRequestUserAgentHighWaterSequence()` provides an operation
boundary. `AuthFlowTest.assertSentUserAgent(path, user, since)` searches for an exact
path/account/runtime-computed User-Agent tuple with `seq > since`, independently of
list order, and includes the captured entries in failure diagnostics. Shared login,
refresh, switch, and restart helpers validate a user-owned REST request. The first RTR
token request may precede registration of `RT`; its REST replay is checked against
the post-rotation User-Agent, while later token refreshes are checked exactly too.
The retained-client multi-user test proves A's token refresh and REST replay are
attributed to A while B remains current.

`RequestUserAgentPresentationTests` exercises export schema, test-only visibility,
and row semantics without org credentials. Login suites require `ui_test_config.json`
and reachable test orgs. Section semantics are `request_user_agents`; row semantics
are `request_user_agent_<seq>`.

## UI Test Coverage

Tests are executed by GitHub Actions via `.github/workflows/reusable-ui-workflow.yaml` and run in [Firebase Test Lab](https://firebase.google.com/docs/test-lab) across all supported API levels using the AndroidX Test Orchestrator. AuthFlowTester Firebase group selection is defined in `.github/test-shards/run-authflowtester-firebase-tests.sh`; the supported groups and CI-only invocation requirements are documented in [`.github/test-shards/README.md`](../../../.github/test-shards/README.md).

- **PR runs** — a representative smoke subset on one API level; AuthFlowTester-changing PRs run the complete inventory in five sequential groups.
- **Nightly runs** — the complete test inventory runs on every supported API level. Regular-auth groups run in parallel against the shared ten-user pool; API-level selection spreads regular logins across configured users. Community and Native Login each run after the regular-auth phase because their multi-user coverage also consumes a regular-auth user. Each job builds its own APK because the test configuration is packaged as an asset; the final `test-android` job collects and validates the Firebase results.

### Test Suites

#### BootConfigLoginTests
Legacy login tests using the default Connected App (CA) opaque configuration from the app's `bootconfig.xml`.

| Test | App Config | Scopes | Flow | Hybrid |
|------|-----------|--------|------|--------|
| `testCAOpaque_DefaultScopes_WebServerFlow` | CA Opaque | Default | Web Server | Yes |
| `testCAOpaque_DefaultScopes_WebServerFlow_NotHybrid` | CA Opaque | Default | Web Server | No |
| `testCAOpaque_DefaultScopes_UserAgentFlow` | CA Opaque | Default | User Agent | Yes |
| `testCAOpaque_DefaultScopes_UserAgentFlow_NotHybrid` | CA Opaque | Default | User Agent | No |

#### LegacyLoginTests
Bearer compatibility tests that explicitly disable DPoP while exercising the legacy Connected App configuration.

| Test | App Config | Scopes | Flow |
|------|-----------|--------|------|
| `testCAOpaque_DefaultScopes_WebServerFlow` | CA Opaque | Default | Web Server |
| `testCAOpaque_SubsetScopes_WebServerFlow` | CA Opaque | Subset | Web Server |
| `testCAOpaque_AllScopes_WebServerFlow` | CA Opaque | All | Web Server |

#### CAScopeSelectionLoginTests
Connected App login tests with explicit scope selection across web server and user agent flows, both hybrid and non-hybrid. Includes in-app WebView variants (`forceAdvancedAuthentication = false`) that exercise the legacy WKWebView path.

| Test | Scopes | Flow | Auth Surface |
|------|--------|------|--------------|
| `testCAOpaque_SubsetScopes_WebServerFlow` | Subset | Web Server | Browser (default) |
| `testCAOpaque_AllScopes_WebServerFlow` | All | Web Server | Browser (default) |
| `testCAOpaque_DefaultScopes_WebServerFlow_InAppWebView` | Default | Web Server | In-App WebView |
| `testCAOpaque_SubsetScopes_WebServerFlow_InAppWebView` | Subset | Web Server | In-App WebView |
| `testCAOpaque_AllScopes_WebServerFlow_InAppWebView` | All | Web Server | In-App WebView |
| `testCAOpaque_SubsetScopes_WebServerFlow_NotHybrid` | Subset | Web Server | Browser (default) |
| `testCAOpaque_AllScopes_WebServerFlow_NotHybrid` | All | Web Server | Browser (default) |
| `testCAOpaque_SubsetScopes_UserAgentFlow` | Subset | User Agent | In-App WebView |
| `testCAOpaque_AllScopes_UserAgentFlow` | All | User Agent | In-App WebView |
| `testCAOpaque_SubsetScopes_UserAgentFlow_NotHybrid` | Subset | User Agent | In-App WebView |
| `testCAOpaque_AllScopes_UserAgentFlow_NotHybrid` | All | User Agent | In-App WebView |

#### ECALoginTests
External Client App (ECA) login tests for both opaque and JWT token formats with scope variations. Also covers pool server login (non-DPoP).

| Test | App Config | Scopes | Notes |
|------|-----------|--------|-------|
| `testECAOpaque_DefaultScopes` | ECA Opaque | Default | |
| `testECAOpaque_SubsetScopes` | ECA Opaque | Subset | |
| `testECAOpaque_AllScopes` | ECA Opaque | All | |
| `testECAOpaque_Hybrid` | ECA Opaque | Default | Hybrid auth token |
| `testECAOpaque_NoHybrid` | ECA Opaque | Default | Non-hybrid auth token |
| `testECAJwt_DefaultScopes` | ECA JWT | Default | |
| `testECAJwt_SubsetScopes_NotHybrid` | ECA JWT | Subset | |
| `testECAJwt_AllScopes` | ECA JWT | All | |
| `testECAOpaque_ViaLoginPoolServer` | ECA Opaque | — | Pool server login without DPoP |
| `testECAJwt_ViaLoginPoolServer` | ECA JWT | — | Pool server login without DPoP |

#### DPoPLoginTests
All DPoP tests live here — basic login, RTR, multi-user, migration, server enforcement, upgrade, restart, pool server, and admin login. Verifies that DPoP-bound access tokens are issued (`token_type: "DPoP"`), API calls succeed with `ath`-bound proofs, the access token refreshes correctly, and the DPoP nonce rotates on every `/token` response. As of Mobile SDK 14, DPoP defaults **on** for new logins (`SalesforceSDKManager.useDPoP` defaults to `true`), so `cleanup()` resets it to `true` after each test; turning it off is the explicit Bearer compatibility path (see `LegacyLoginTests`). Tests that need a specific posture set it via `LoginOptions` before each login. All DPoP tests use the `regular_auth` login host (sdb38) — DPoP is an ECA property, not an org property.

| Test | App Config | Hybrid | Notes |
|------|-----------|--------|-------|
| `testECAJwtDPoP_Hybrid` | ECA JWT DPoP | Yes | |
| `testECAJwtDPoP_NoHybrid` | ECA JWT DPoP | No | |
| `testECAJwtDPoPRtr_Hybrid` | ECA JWT DPoP RTR | Yes | DPoP + refresh token rotation, hybrid auth token |
| `testECAJwtDPoPRtr_NoHybrid` | ECA JWT DPoP RTR | No | DPoP + refresh token rotation |
| `testECAJwtDPoP_MultiUser_UniqueTokens` | ECA JWT DPoP | — | Two users; unique tokens; independent revoke+refresh per user |
| `testECAJwtDPoP_And_NonDPoP_MultiUser_FlagOff_IndependentProofs` | ECA JWT DPoP + ECA JWT | — | DPoP and non-DPoP users coexist; toggling DPoP off for second user does not affect first |
| `testMigrate_ECAJwtDPoP_AddMoreScopes` | ECA JWT DPoP | — | Scope upgrade; DPoP binding preserved |
| `testMigrate_ECAJwtDPoP_To_ECAJwtDPoPRtr` | ECA JWT DPoP → ECA JWT DPoP RTR | — | Migrate from DPoP to DPoP+RTR |
| `testLogin_DPoP_ECA_Without_DPoP_Fails` | ECA JWT DPoP | — | Server enforcement: DPoP-enforced ECA rejects login without DPoP (`useDPoP=false`); no account created |
| `testUpgrade_NonDPoP_InPlace_ToDPoP` | ECA JWT → ECA JWT DPoP | — | Bearer → DPoP in-place upgrade; global `useDPoP` flag remains off; per-call `dpopOverride` triggers upgrade |
| `testDowngrade_DPoP_InPlace_ToBearer` | ECA JWT | — | DPoP → Bearer in-place downgrade; session is established on the DPoP-optional ECA via per-call `useDPoP=true` (global flag stays on the whole time); downgrade deletes the obsolete DPoP key pair and nonce cache entry on success |
| `testECAJwtDPoP_WithRestart` | ECA JWT DPoP | — | DPoP EC key pair (AndroidKeyStore) still binds the session after an Activity relaunch |
| `testECAJwtDPoP_ViaLoginPoolServer` | ECA JWT DPoP | — | Pool server login with DPoP; `dpop_jkt` accepted; L1 (production) marker in UA |
| `testECAJwtDPoP_ViaLoginPoolServer_Rtr` | ECA JWT DPoP RTR | — | Pool server + DPoP + RTR; safety net: refresh token must survive the post-login identity fetch |
| `testLoginForAdmin_DPoP` | ECA JWT DPoP | — | Login for Admins hand-off to Custom Tab works with DPoP |
| `testECAJwtDPoP_RevokeWhenInFlight_PreservesBindingAndRecovers` | ECA JWT DPoP | — | Concurrent mixed batch; automatic in-flight revoke; follow-up refresh preserves DPoP binding |
| `testECAJwtDPoPRtr_RevokedBeforeManyRequests_RotatesAndPreservesBinding` | ECA JWT DPoP RTR | — | Twenty concurrent 401s share one refresh; access and refresh tokens rotate while DPoP binding remains valid |
| `testECAJwtDPoPRtr_AfterRestart_ManyRequestNonceRecoverySucceeds` | ECA JWT DPoP RTR | — | Concurrent refresh after an Activity relaunch; at most one nonce challenge/retry; key binding survives the relaunch |

After a DPoP login (`testECAJwtDPoP_Hybrid`), the **Tokens** card shows **OAuth Token Type** `DPoP`, and the user agent carries the `DP` marker in `ftr_`:

| DPoP session tokens | User agent with the `DP` marker |
|---|---|
| <img src="Screenshots/dpop-session-tokens.png" alt="Tokens card of a DPoP session" width="300"> | <img src="Screenshots/dpop-session-user-agent.png" alt="User agent of a DPoP session with the DP marker" width="300"> |

(Token values and the device ID are redacted.)

#### CommunityLoginTests
Tests for login against a community (Experience Cloud) login host, using the `community_auth` login host and the existing ECAs (no dedicated community app config — the community in the AuthFlowTester test org is set up so the existing apps' consumer keys/redirect URIs work unchanged for the community user; see `CommunityLoginTests`' class doc for the app chosen per scenario). Follows up on the DPoP + community investigation: community sites route through an Experience Cloud front door rather than a plain My Domain host, so these tests confirm the existing login/DPoP/multi-user/restart/migration helpers behave the same way against that front door as they do against `regular_auth`. `community_auth` requires a dedicated Experience Cloud site and is not provisioned in every environment — every test skips cleanly (`Assume.assumeTrue`) when the host is absent from `ui_test_config.json`. Community users rotate by API level; cross-host multi-user coverage pairs the selected community user with the API-selected `regular_auth` DPoP user. Each refresh-based test also asserts that the stored community URL equals the configured `community_auth` URL (host and path) and that every `/services/oauth2/token` request goes to that community host and path, including after an Activity relaunch.


After a community login (`testCommunityJwt_Hybrid`), the **Community** card shows the community ID and URL stored for the user (redacted here):

<img src="Screenshots/community-session.png" alt="Community card after a community login" width="300">

| Test | App Config | DPoP | Hybrid | Notes |
|------|-----------|------|--------|-------|
| `testCommunity_Hybrid` | ECA Opaque | No | Yes | Basic login; revoke+refresh works |
| `testCommunity_NoHybrid` | ECA Opaque | No | No | |
| `testCommunity_WithRestart` | ECA Opaque | No | Yes | Session survives an Activity relaunch; revoke+refresh still targets the community |
| `testCommunityJwt_Hybrid` | ECA JWT | No | Yes | JWT access token, Bearer; revoke+refresh works |
| `testCommunityJwt_NoHybrid` | ECA JWT | No | No | |
| `testCommunity_ViaAlternateAuthSurface_WebView` | ECA Opaque | No | Yes | Login via the in-app WebView instead of the default Chrome Custom Tab |
| `testCommunityDPoP_Hybrid` | ECA JWT DPoP | Yes | Yes | |
| `testCommunityDPoP_NoHybrid` | ECA JWT DPoP | Yes | No | |
| `testCommunityDPoP_ViaAlternateAuthSurface_WebView` | ECA JWT DPoP | Yes | Yes | DPoP login via the in-app WebView |
| `testCommunityDPoP_RefreshRotatesTokenAndPreservesBinding` | ECA JWT DPoP RTR | Yes | Yes | Two consecutive revoke+refresh cycles must each rotate the refresh token while the DPoP key thumbprint and binding hold across both |
| `testCommunityDPoP_WithRestart` | ECA JWT DPoP | Yes | Yes | DPoP EC key pair (AndroidKeyStore) still binds the session after an Activity relaunch |
| `testCommunityUpgradeToDPoP_InPlace` | ECA JWT | — | Yes | Bearer → DPoP in-place upgrade, same consumer key |
| `testCommunityDowngradeFromDPoP_InPlace` | ECA JWT | — | Yes | DPoP → Bearer in-place downgrade, same consumer key |
| `testCommunity_BearerLogoutThenReloginWithDPoP` | ECA JWT | — | Yes | Bearer login, full logout (not just revoke), then DPoP login; token type is DPoP and tokens and DPoP key pair are new |
| `testCommunityDPoP_And_RegularAuthDPoP_MultiHost_UniqueTokensAndIsolatedNonces` | ECA JWT DPoP | Yes | Yes | Community user + `regular_auth` ECA JWT DPoP user; unique tokens/keys, independent revoke+refresh and nonce rotation per user/host |

#### NativeLoginTests
Covers Native Login (`NativeLoginManager`) against the dedicated `native_login` host, with the SDK's debug Native Login form (`DebugNativeLoginActivity`: username, password, Cancel, Login Options and **Log In with Browser** fallback). Native Login talks to the configured headless login endpoints directly, so these tests use two headless ECAs: `eca_jwt_headless` accepts DPoP, and `eca_jwt_dpop_headless` requires it.

Native Login is an SDK debug feature, not AuthFlowTester code: the **Authentication Mode** picker (Browser / Native) at the top of the SDK's Login Options screen (when developer support is enabled, which is the default in debug builds, and the app registers no Native Login activity of its own) selects it, with its own client settings (Client ID, Native Callback URL, Community Login URL, Use DPoP, Use Hybrid Authentication). In Native mode the browser-only options are hidden. The Native Login settings are stored apart from the browser settings. Tests select Native mode before the activity launches through `SalesforceSDKManager.debugLoginSettings` (see [Launch extras](#launch-extras)), or drive Login Options through `NativeLoginDebugTestTags`. They check the redacted OAuth trace shown by the form: stage, HTTP status, OAuth error, whether a DPoP proof was sent and whether a nonce was received; never tokens or passwords.

The four-case matrix has explicit expectations, independent of the ECA name:

| ECA | Client DPoP | Expected |
|-----|-------------|----------|
| `eca_jwt_headless` | off | Bearer |
| `eca_jwt_headless` | on | DPoP-bound |
| `eca_jwt_dpop_headless` | off | Rejected (`InvalidCredentials`), failure shown on the form, no account created |
| `eca_jwt_dpop_headless` | on | DPoP-bound |

Native Login sessions carry the `NL` and `A5` markers in `ftr_` (plus `DP` for DPoP) and no `B` marker. Like iOS, they carry exactly one `L` marker, chosen from the Native Login URL: a community URL gives `L5`. `AuthenticationUtilities.onAuthFlowComplete` registers it, because Native Login never starts `LoginActivity`.

| Test | App Config | DPoP | Notes |
|------|-----------|------|-------|
| `testECAJwtHeadless_DPoPOff_Bearer` | `eca_jwt_headless` | Off | Form login; Bearer session; revoke+refresh works |
| `testECAJwtHeadless_DPoPOn_DPoP` | `eca_jwt_headless` | On | DPoP-bound session; thumbprint matches the stored key; revoke+refresh preserves binding |
| `testECAJwtDPoPHeadless_DPoPOff_RejectedNoAccount` | `eca_jwt_dpop_headless` | Off | Login returns `InvalidCredentials`; authorize is rejected with 400 `invalid_request` (missing `dpop_jkt`), never `invalid_grant`, and no proof sent; error shown on the form; no account created |
| `testECAJwtDPoPHeadless_DPoPOn_DPoP` | `eca_jwt_dpop_headless` | On | DPoP-bound session |
| `testECAJwtHeadless_DPoPOff_Relaunch_Bearer` | `eca_jwt_headless` | Off | After an Activity relaunch in the same process (not a cold restart), the session is restored without the form, tokens are unchanged, and revoke+refresh works |
| `testECAJwtDPoPHeadless_DPoPOn_Relaunch_DPoP` | `eca_jwt_dpop_headless` | On | Same relaunch; the DPoP binding survives and revoke+refresh preserves it |
| `testNativeLogin_CancelDuringLogin_NoNewAccount` | `eca_jwt_headless` | Off | Cancel, idle or with a successful (HTTP 200) token response held until after it, leaves the existing session, tokens and feature markers unchanged and adds no account |
| `testNativeLogin_BrowserFallback_UsesBrowserConfig` | `eca_jwt_headless`, then the boot config (CA Opaque) | - | The fallback button hands off to the browser login with the browser-mode boot config |
| `testNativeLogin_SameUserDPoPToBearerReauth` | `eca_jwt_headless` | On, then Off | Same user logs in again with DPoP off; the session downgrades to Bearer |
| `testNativeLogin_ActivityRecreation` | `eca_jwt_headless` | Off | The typed username survives Activity recreation and the form still logs in. The form keeps the password in memory only (retained across recreation, cleared on process death); the test checks only the username |
| `testNativeLogin_MultiUser_Isolation` | `eca_jwt_headless` | Mixed | Native user and a second user keep separate tokens and DPoP state |
| `UITestConfigNativeLoginTest.testNativeLoginConfigIsValid` | Both | - | Both apps, the `native_login` host and its user resolve, and the two consumer keys differ |
| `NativeLoginConfigRulesTest` | Placeholders | - | The skip and failure rules below, on in-memory configs |

**Configuration.** The tests look up the apps `eca_jwt_headless` and `eca_jwt_dpop_headless` in `apps`, and the `native_login` host in `loginHosts`, of `ui_test_config.json`; there is no separate Native Login block. The selected user rotates by API level across the host's configured users. When neither app is present, every test skips (`Assume.assumeTrue`), so CI without them stays green. When only one app is present, or `native_login` is missing or has no users while an app is present, the tests fail with a message naming what is missing. They also fail when either app has an empty `consumerKey` or a `redirectUri` that is not `https://`. The lookup is lazy, so a bad Native Login entry never affects the browser suites.

| Native Login form | Login Options (Native) | Login Options (Browser) | `eca_jwt_dpop_headless` without DPoP |
|---|---|---|---|
| ![Native Login form](Screenshots/native-login-screen.png) | ![Login Options, Native selected](Screenshots/native-login-options.png) | ![Login Options, Browser selected](Screenshots/login-options-browser-mode.png) | ![Native Login rejected by eca_jwt_dpop_headless](Screenshots/native-login-rejected.png) |

Run them with `ANDROID_SERIAL` set if several devices are attached:

```
./gradlew :native:NativeSampleApps:AuthFlowTester:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.salesforce.samples.authflowtester.NativeLoginTests
```

#### RTRLoginTests
Tests for ECA configurations with Refresh Token Rotation (RTR) enabled. Verifies that the refresh token rotates on each token refresh cycle. The `assertRevokeAndRefreshWorks` check asserts the refresh token **changes** after a revoke/refresh cycle for RTR apps. The restart regression also observes the final outbound token-request User-Agent and verifies its request-scoped RT, auth-flow, and token-format markers. DPoP+RTR tests live in `DPoPLoginTests`. The expected `RT` user-agent marker is tracked per user (`AuthFlowTest.expectedRtMarker`), seeded at login from `lastTokenRotationTime`, because the login-time identity fetch can refresh and rotate on an RTR app, so `RT` may already be present on the first screen.

| Test | App Config | Hybrid | Notes |
|------|-----------|--------|-------|
| `testECAJwtRtr_Hybrid` | ECA JWT RTR | Yes | |
| `testECAJwtRtr_NoHybrid` | ECA JWT RTR | No | |
| `testECAOpaqueRtr_Hybrid` | ECA Opaque RTR | Yes | |
| `testECAOpaqueRtr_NoHybrid` | ECA Opaque RTR | No | |
| `testECAOpaqueRtr_Hybrid_WithRestart` | ECA Opaque RTR | Yes | After restart, the first refresh request sends RT + A2 + OT in its final User-Agent |
| `testECAJwtRtr_RevokedBeforeManyRequests_OneRefreshAndAllSucceed` | ECA JWT RTR | Yes | Twenty concurrent 401s share exactly one token refresh and all replay successfully |
| `testECAJwtRtr_RevokeWhenInFlight_BatchAndFollowUpRecover` | ECA JWT RTR | Yes | Automatic in-flight revoke; terminal accounting and follow-up refresh recovery |

#### ConcurrentRestRequestTests
Concurrent REST stress-harness tests. The card defaults to twenty read-only requests in a
API Resources / API Resources / Describe Global weighted mix. It can interrupt a live batch with revoke or
logout and exposes stable Compose semantics for each request and aggregate count.

| Test | App Config | Notes |
|------|------------|-------|
| `testECAJwtRtr_ManyMixedRequests_DefaultsAndSuccess` | ECA JWT RTR | Validates collapsed defaults, 20 successful terminal results, request mix, and app liveness |
| `testFailedRequest_TappingSquareShowsErrorDetails` | ECA JWT RTR | DEBUG/UI-test-only invalid endpoint; verifies one isolated failure, diagnostic dialog, and copy action |
| `testECAJwtRtr_LogoutWhenInFlight_RemainsLoggedOutAfterRestart` | ECA JWT RTR | Logs out after requests enter flight; verifies login navigation and no session resurrection after an Activity relaunch |

#### BeaconLoginTests
Beacon app login tests for lightweight authentication use cases, covering both opaque and JWT token formats.

| Test | App Config | Scopes |
|------|-----------|--------|
| `testBeaconOpaque_DefaultScopes` | Beacon Opaque | Default |
| `testBeaconOpaque_SubsetScopes` | Beacon Opaque | Subset |
| `testBeaconOpaque_AllScopes` | Beacon Opaque | All |
| `testBeaconJwt_DefaultScopes` | Beacon JWT | Default |
| `testBeaconJwt_SubsetScopes` | Beacon JWT | Subset |
| `testBeaconJwt_AllScopes` | Beacon JWT | All |

#### AdvancedAuthBeaconLoginTests
Temporary compatibility coverage for a server that requires Chrome Custom Tab login when the deprecated `forceAdvancedAuthentication` opt-out is disabled. Remove this suite with WebView login and the opt-out in SDK 15.0.

| Test | App Config | Login Host | Expected browser marker |
|------|------------|------------|-------------------------|
| `test_givenServerRequiresBrowserLogin_whenForceAdvancedAuthDisabled_thenUsesCustomTabWithB1` | Beacon Opaque | Advanced Auth | B1 (server auth configuration) |

#### LoginForAdminTests
Tests for the "Login for Admins" menu flow, which launches OAuth in a Chrome Custom Tab while the in-app WebView remains loaded. Intended for orgs requiring browser-based admin sign-in (client certificates, SSO) even when the app uses the in-app WebView. Always uses Web Server Flow + PKCE. The DPoP variant lives in `DPoPLoginTests`.

| Test | WebView Flow | Description |
|------|-------------|-------------|
| `testLoginForAdmin_WebServerFlowEnabled` | Web Server | Custom tab URL matches WebView URL |
| `testLoginForAdmin_WebServerFlowDisabled` | User Agent | Custom tab forces Web Server Flow despite WebView config |

#### NegativeLoginTests
Negative-path tests for runtime consumer-key/dynamic-config selection. Covers invalid consumer keys, invalid scopes, and dynamic-config changes that the user does not commit by logging in.

| Test | Description |
|------|-------------|
| `testInvalidConsumerKey_loginFails` | Dynamic config with invalid consumer key; login must fail and no account created |
| `testInvalidScope_loginFails` | Dynamic config with invalid scope; login must fail and no account created |
| `testChangeDynamicConfigWithoutLogin_existingUserUnaffected` | Change dynamic config without login; existing user's tokens and config remain intact |

#### RefreshTokenMigrationTests
Tests the SDK's refresh token migration flow, which exchanges tokens when an app's OAuth configuration changes (e.g., scope upgrades or connected app changes). Validates that tokens are replaced and the new tokens are functional.

| Test | Description |
|------|-------------|
| `testMigrate_CA_AddMoreScopes` | Scope upgrade within the same CA JWT app |
| `testMigrate_ECA_AddMoreScopes` | Scope upgrade within the same ECA JWT app |
| `testMigrate_Beacon_AddMoreScopes` | Scope upgrade within the same Beacon JWT app |
| `testMigrate_CA_To_Beacon` | Migrate from CA Opaque to Beacon Opaque |
| `testMigrateBeacon_To_CA` | Migrate from Beacon Opaque to CA Opaque |
| `testMigrateCA_To_ECA` | Migrate CA → ECA → CA (with rollback) |
| `testMigrateCA_To_BeaconAndBack` | Migrate CA → Beacon → CA (with rollback) |
| `testMigrateBeaconOpaque_To_JWTAndBack` | Migrate Beacon Opaque → JWT → Opaque (with rollback) |
| `testMigrateCAUserAgent_To_ECAExtendedWebServer` | Migrate CA (user agent flow) → ECA with extended scopes; migration always uses web server flow internally |
| `testMigrateCAUserAgent_To_BeaconExtendedWebServer` | Migrate CA (user agent flow) → Beacon with extended scopes; migration always uses web server flow internally |

#### MultiUserLoginTests
End-to-end tests for multi-user scenarios: logging in two users, switching between them, and validating that each user's tokens and OAuth configuration are preserved independently.

| Test | Description |
|------|-------------|
| `testSameApp_SameScopes_uniqueTokens` | Two users on CA Opaque; validates unique tokens, user switching, and token refresh per user |
| `testSameApp_ECA_DifferentScopes` | Two users on ECA JWT with different scopes; validates scope isolation after switching |
| `testSameApp_Beacon_DifferentScopes` | Two users on Beacon Opaque with different scopes |
| `testRetainedUserClient_refreshesWhileOtherUserCurrent` | Retains User A's SDK client while User B is current; validates User A's 401, refresh, and request retry without switching users |
| `testFirstStatic_SecondDynamic_DifferentApps` | First user on boot config (CA), second on dynamic config (Beacon JWT) |
| `testFirstDynamic_SecondStatic_DifferentApps` | First user on dynamic config (ECA JWT), second on boot config (CA) |
| `testDifferentApps_differentScopes` | Two users on different apps with different scopes |
| `testMultiUser_tokenMigration` | Migrate one user's tokens while the other remains unaffected |
| `testMultiUser_tokenMigration_backgroundUser` | Migrate a background user's tokens; validate foreground user is unaffected and refresh works correctly post-switch |
| `testMultiUser_revokeOtherUserRefreshToken` | Revoke secondary user's refresh token server-side; SDK logs that user out on next refresh, primary user unaffected |
| `testAdvancedAuthUser_HasBWFlag_RegularAuthUser_DoesNot` | One user on advanced auth (BW flag set), one on regular auth; validates per-user BW flag isolation after switching |
| `testFlagDiversity_NonHybridOpaqueVsHybridJwt` | User A: non-hybrid+OT; User B: hybrid+JT. Validates A-marker and token-format isolation across user switches and after User B logout. |
| `testFlagDiversity_BeaconNonHybridJwtVsHybridOpaque` | User A: beacon+non-hybrid+JT; User B: hybrid+OT, no beacon. Three flags differ; any single per-user flag leak is detectable on at least two axes. |
| `testFlagDiversity_WebServerNonHybridOpaque_vs_WebServerHybridJwt` | User A: A1+OT; User B: A2+JT. Detects A-marker and token-format leakage across user switches. |
| `testFlagDiversity_WebServerHybridBeaconJwt_vs_WebServerNonHybridOpaque` | User A: A2+JT+BN (beacon); User B: A1+OT. Maximum orthogonality — all three axes (A-marker, token format, beacon) differ. |
| `testFlagDiversity_WebServerHybridBeaconOpaque_vs_WebServerNonHybridOpaque` | User A: A2+OT+BN (beacon); User B: A1+OT. Tests A-marker and BN leakage; both users use web server flow. |
| `testMultiUser_TM_isolation` | Migrates one user and verifies the TM, token-format, and beacon flags remain isolated from the other user |
| `testRtrAndDPoPRtrUsers_LogoutCurrentDuringManyRequests_OtherUserRemainsUsable` | User A uses RTR; User B uses DPoP+RTR and logs out under concurrent load; User A's tokens remain unchanged and usable before and after restart. |

### Multi-user flag leakage detection tests

These tests exist to catch bugs where a feature flag registered for one user bleeds into another user's `ftr_` segment. They are designed so that any single leaked flag produces a detectable mismatch on at least one assertion axis (A-marker, token format, or beacon child key).

#### How per-user flag storage works

The SDK stores feature flags keyed by `orgId/userId` in `SalesforceSDKManager.perUserFeatures`. On each user switch the user-agent string is recomputed as `global features + perUserFeatures[orgId/userId]` for the now-current user. A leak can occur if:

- A flag is registered without a user argument (goes to global `features` instead of per-user).
- The `perUserFeatures` key for two test accounts resolves to the same string (same Salesforce user reached via different auth domains).
- A Login Options toggle (web server flow, hybrid auth token) is not explicitly reset between sequential `loginAndValidate` calls.

#### Test details

##### `testFlagDiversity_NonHybridOpaqueVsHybridJwt`

| | User A | User B |
|---|---|---|
| **App config** | CA Opaque | ECA JWT |
| **Flow** | Web server, non-hybrid | Web server, hybrid (default) |
| **Expected A-marker** | A1 (`WEB_SERVER_NON_HYBRID`) | A2 (`WEB_SERVER_HYBRID`) |
| **Token format** | OT (opaque) | JT (JWT) |
| **Beacon child** | No | No |

After User B logs out, User A is re-validated alone (no MU flag) to confirm multi-user removal does not corrupt the remaining user's flags.

##### `testFlagDiversity_BeaconNonHybridJwtVsHybridOpaque`

| | User A | User B |
|---|---|---|
| **App config** | Beacon JWT | ECA Opaque |
| **Flow** | Web server, non-hybrid | Web server, hybrid (default) |
| **Expected A-marker** | A1 (`WEB_SERVER_NON_HYBRID`) | A2 (`WEB_SERVER_HYBRID`) |
| **Token format** | JT (JWT) | OT (opaque) |
| **Beacon child** | Yes (BN) | No |

> **Why ECA Opaque and not CA Opaque for User B?** `CA_OPAQUE` is the boot-config app; `needsLoginOptions` is `false` for it, so Login Options are skipped and the HybridAuthToken toggle (left off by User A's non-hybrid login) is never re-enabled. Using `ECA_OPAQUE` forces `needsLoginOptions = true`, which explicitly re-enables the toggle before User B logs in.

After User B logs out, User A is re-validated alone to confirm A1+JT+BN and no MU flag.

##### `testFlagDiversity_WebServerNonHybridOpaque_vs_WebServerHybridJwt`

| | User A | User B |
|---|---|---|
| **App config** | ECA Opaque | ECA JWT |
| **Flow** | Web server, non-hybrid | Web server, hybrid (default) |
| **Expected A-marker** | A1 (`WEB_SERVER_NON_HYBRID`) | A2 (`WEB_SERVER_HYBRID`) |
| **Token format** | OT (opaque) | JT (JWT) |
| **Beacon child** | No | No |

##### `testFlagDiversity_WebServerHybridBeaconJwt_vs_WebServerNonHybridOpaque`

| | User A | User B |
|---|---|---|
| **App config** | Beacon JWT | ECA Opaque |
| **Flow** | Web server, hybrid (default) | Web server, non-hybrid |
| **Expected A-marker** | A2 (`WEB_SERVER_HYBRID`) | A1 (`WEB_SERVER_NON_HYBRID`) |
| **Token format** | JT (JWT) | OT (opaque) |
| **Beacon child** | Yes (BN) | No |

Maximum orthogonality — A-marker, token format, and beacon all differ simultaneously.

##### `testFlagDiversity_WebServerHybridBeaconOpaque_vs_WebServerNonHybridOpaque`

| | User A | User B |
|---|---|---|
| **App config** | Beacon Opaque | ECA Opaque |
| **Flow** | Web server, hybrid (default) | Web server, non-hybrid |
| **Expected A-marker** | A2 (`WEB_SERVER_HYBRID`) | A1 (`WEB_SERVER_NON_HYBRID`) |
| **Token format** | OT (opaque) | OT (opaque) |
| **Beacon child** | Yes (BN) | No |

Both users use web server flow; the beacon vs non-beacon dimension is what generates the detectable BN/A-marker difference.

#### WelcomeLoginTests
Tests for the Welcome Discovery login flow. Uses the SDK's Login Options "Discovery Result Editor" to inject a simulated discovery result (login hint + My Domain), then drives the same code path the real callback URL would have produced.

| Test | Login Host | App Config |
|------|-----------|-----------|
| `testWelcomeDiscovery_RegularAuthLoginHost` | Regular Auth | ECA Opaque |
| `testWelcomeDiscovery_AdvancedAuthLoginHost` | Advanced Auth | Beacon Opaque |

#### LoginWithRestartTests
Tests that user sessions and per-user feature flags survive an app restart. The Android restart tests relaunch the Activity in the same process; they are not a cold restart. The instrumentation runs in the app's process, so `restartApp()` cannot kill it: it relaunches the Activity with a cleared task and the process, its memory and its caches survive. Each test logs in, relaunches the app, and verifies that the session credentials and user-agent feature flags are still correct. Feature flags tested here include BW (browser-based / advanced auth) and WD (welcome discovery). The RTR restart test lives in `RTRLoginTests`; it verifies the actual token-request User-Agent. The DPoP restart test lives in `DPoPLoginTests`.

| Test | App Config | Scopes | Config Type | Feature Flag |
|------|-----------|--------|-------------|--------------|
| `testCAOpaque_DefaultScopes_WithRestart` | CA Opaque | Default | Static | — |
| `testECAOpaque_DefaultScopes_WithRestart` | ECA Opaque | Default | Static | — |
| `testBeaconOpaque_DefaultScopes_WithRestart` | Beacon Opaque | Default | Static | — |
| `testECAJwt_DefaultScopes_DynamicConfiguration_WithRestart` | ECA JWT | Default | Dynamic | — |
| `testECAJwt_SubsetScopes_DynamicConfiguration_WithRestart` | ECA JWT | Subset | Dynamic | — |
| `testBeaconJwt_DefaultScopes_DynamicConfiguration_WithRestart` | Beacon JWT | Default | Dynamic | — |
| `testBeaconJwt_SubsetScopes_DynamicConfiguration_WithRestart` | Beacon JWT | Subset | Dynamic | — |
| `testAdvancedAuth_WithRestart` | Beacon Opaque | Default | Static | BW |
| `testWelcomeDiscovery_WithRestart` | ECA Opaque | Default | Static | WD |
| `testMultiUserRestart` | ECA Opaque + ECA JWT | Default | Mixed | — |

### Launch extras

`AuthFlowTesterActivity` reads these extras only when `IS_UI_TESTING` is true, in debug builds:

| Extra | Description |
|-------|-------------|
| `IS_UI_TESTING` | Boolean. Shows UI-test-only affordances and installs the test HTTP client. |
| `NATIVE_LOGIN_CONFIG` | JSON applied to `SalesforceSDKManager.debugLoginSettings` with `apply(json)`, using the keys shared with iOS and the Login Options import: `authenticationMode` (`native` or `browser`), `consumerKey`, `redirectUri`, `communityUrl`, `useDPoP`, `useHybridFlow`. Absent keys keep their saved value; an invalid configuration is rejected and nothing is saved: the activity logs the error and starts with the saved settings. |
| `AUTHENTICATION_MODE` | `native` or `browser`, applied after `NATIVE_LOGIN_CONFIG`; `native` needs a complete saved configuration. |

Without either Native Login extra the settings saved from Login Options are used. `NativeLoginTests` applies the configuration directly through `debugLoginSettings` before the activity launches, and `AuthFlowTest` calls `debugLoginSettings.reset()` after each test.

### Validation Per Test

Each `loginAndValidate` call performs the following checks:
1. **User identity** — username matches the expected test user
2. **OAuth values** — consumer key, scopes granted, and token format (opaque vs JWT) match the app configuration
3. **Token format** — opaque tokens are exactly 112 characters; JWT tokens exceed that length; refresh tokens are 87 characters
4. **API request** — a REST API call succeeds with the issued tokens
5. **DPoP (DPoP apps only)** — `OAuth Token Type` is `"DPoP"` and the DPoP nonce is non-empty after login
6. **Browser-login B-marker** — the `ftr_` segment of the user-agent string contains exactly one B-marker (B1–B4) when browser-based login was used, and none when it was not. See [B-marker semantics](#b-and-l-markers-in-ftr_) below.
7. **Login-server L-marker** — the `ftr_` segment contains exactly one L-marker (L1–L5) on every non-refresh login. See [L-marker semantics](#b-and-l-markers-in-ftr_) below.

`assertRevokeAndRefreshWorks` additionally verifies for DPoP apps:
- **Token type preserved** — `OAuth Token Type` remains `"DPoP"` after refresh
- **Nonce rotated** — the DPoP nonce changes after each token refresh cycle (server issues a new nonce with each `/token` response), proving the server processed the DPoP proof and did not silently ignore the header

Migration tests additionally verify:
- Access and refresh tokens are **replaced** (not reused)
- A **token refresh** succeeds after revoking the new access token

Multi-user tests additionally verify:
- Tokens are **unique** across users
- **User switching** preserves each user's tokens and OAuth configuration
- **Token refresh** targets the correct user's app after switching

Restart tests additionally verify:
- Session credentials are still present after the Activity relaunch (same process; not a cold restart)
- Per-user feature flags (BW, WD, B-markers, L-markers) encoded in the user agent string are still present after the relaunch
- The RTR restart regression captures the final `/services/oauth2/token` request after the SDK User-Agent interceptor and verifies that its `ftr_` segment contains **RT + A2 + OT** for the owning account
- DPoP EC key pairs stored in **AndroidKeyStore** still bind the session after the relaunch

### B- and L-markers in `ftr_`

The `ftr_` user-agent segment encodes per-user telemetry codes. Two code families are validated by `validateUserAgent`:

#### B-markers — why browser login was used

Registered once per user alongside the BW (browser-windows) flag. Exactly one is set when browser-based login occurred; none are set for in-app WebView login.

| Code | Constant | Meaning | Priority |
|------|----------|---------|----------|
| B1 | `FEATURE_BROWSER_LOGIN_SERVER_AUTH_CONFIG` | Server auth-config required browser login | Lowest |
| B3 | `FEATURE_BROWSER_LOGIN_FOR_ADMIN` | "Login for Admin" flow used | Highest |
| B4 | `FEATURE_BROWSER_LOGIN_FORCE_FLAG` | `SalesforceSDKManager.forceAdvancedAuthentication` was set | — |

> **Note:** B2 (MDM-required browser auth) is iOS-only and is never registered on Android.

Priority order when multiple reasons apply: **B3 > B4 > B1**.

#### L-markers — which login server type was used

Registered on every non-refresh login, browser or Native Login. Exactly one is set per login. Native Login picks it from the Native Login URL, so a community URL gives L5.

| Code | Constant | Meaning |
|------|----------|---------|
| L1 | `FEATURE_LOGIN_SERVER_PRODUCTION` | Production pool server (`login.salesforce.com` and internal pool equivalents) |
| L2 | `FEATURE_LOGIN_SERVER_SANDBOX` | Sandbox (`test.salesforce.com`) |
| L3 | `FEATURE_LOGIN_SERVER_WELCOME_DISCOVERY` | Welcome Discovery flow was used |
| L4 | `FEATURE_LOGIN_SERVER_MY_DOMAIN` | My Domain org (`.my.` in the host) |
| L5 | `FEATURE_LOGIN_SERVER_OTHER` | Any other login server |

L3 takes priority over the resolved domain: even if Welcome Discovery resolves to a My Domain org, the final L-marker is L3 (captured before the WD global flag is cleared).

## Architecture

### Test Infrastructure

| Component | Description |
|-----------|-------------|
| `AuthFlowTest` | Abstract base class providing `loginAndValidate`, `migrateAndValidate`, and `restartAndValidateUser` orchestration. Also exposes `restartApp()` (an Activity relaunch in the same process, not a cold restart: the kill skips the runner's own PID, which is the app's, so in practice it kills nothing and only relaunches the Activity with a cleared task), `addOtherUserAndValidate()`, and `switchToUserAndValidateUser()` helpers for restart and multi-user flows. Uses `ActivityScenarioRule` + `ComposeTestRule`. Assigns users based on API level to spread credential usage across Firebase Test Lab devices. |
| `UITestConfig` | Deserializes `ui_test_config.json` (from `shared/test/`) into typed enums: `KnownAppConfig`, `KnownLoginHostConfig`, `KnownUserConfig`, `ScopeSelection`. |
| `RecordingHttpAccess` | Test-only `HttpAccess` wrapper private to `CommunityLoginTests`. Installed as `HttpAccess.DEFAULT` and records the URL of every request made through the SDK's OkHttp client (its network interceptors are preserved), so the tests can assert that each `/services/oauth2/token` refresh goes to the configured community host and path rather than the instance URL, including after an Activity relaunch. The original `HttpAccess` is restored after each test. |

### Page Objects

| Page Object | Scope | Technology |
|------------|-------|------------|
| `BasePageObject` | Shared context and string resolution | Compose Test |
| `LoginPageObject` | Salesforce login WebView (username, password, login button, server picker, login options) | Espresso Web + Compose Test |
| `ChromeCustomTabPageObject` | Advanced auth login in Chrome Custom Tab (extends `LoginPageObject`) | UIAutomator |
| `LoginOptionsPageObject` | SDK Login Options screen (toggle web server flow, hybrid token, DPoP, override boot config) | Compose Test |
| `NativeLoginPageObject` | SDK debug Native Login form and the Login Options **Authentication Mode** section (mode, native settings, JSON import, credentials, Cancel, browser fallback, result and diagnostics), located by `NativeLoginDebugTestTags` | Compose Test |
| `AuthorizationPageObject` | OAuth "Allow" button handling after login or migration | UIAutomator |
| `AuthFlowTesterPageObject` | Main app screen (credentials, tokens, user switching, migration, single/concurrent API requests, revocation, batch status/error details) | Compose Test + UIAutomator |

### Configuration

- **App configs** (`KnownAppConfig`): `ECA_OPAQUE`, `ECA_JWT`, `ECA_OPAQUE_RTR`, `ECA_JWT_RTR`, `ECA_JWT_DPOP`, `ECA_JWT_DPOP_RTR`, `ECA_JWT_HEADLESS`, `ECA_JWT_DPOP_HEADLESS`, `BEACON_OPAQUE`, `BEACON_JWT`, `CA_OPAQUE`, `CA_JWT`
- **Login hosts** (`KnownLoginHostConfig`): `REGULAR_AUTH` (in-app WebView), `ADVANCED_AUTH` (Chrome Custom Tab), `COMMUNITY_AUTH` (Experience Cloud community site; optional — see `CommunityLoginTests`), `NATIVE_LOGIN` (headless Experience Cloud endpoint for `NativeLoginTests`)
- **Login pool host** (`loginPoolHost`, top-level string in `ui_test_config.json`): the login pool server URL used by the `*_ViaLoginPoolServer` tests (`useLoginPoolHost = true`). Tests that need it fail with a clear error if it is missing.
- **Scope options** (`ScopeSelection`): `EMPTY` (default/boot config scopes), `SUBSET` (all minus `sfap_api`), `ALL`
- **Users** (`KnownUserConfig`): `FIRST` through `TENTH`, assigned per API level from each host's configured users
- **Community login host** (`community_auth`): a `loginHosts` entry whose `url` is the community site (`https://<your-community>.my.site.com/<path>`). It is optional: when it is absent every `CommunityLoginTests` test is skipped (`Assume.assumeTrue`), so CI without it stays green. The selected community user rotates by API level. No community app entry is needed; the tests reuse the existing apps.
- **Native Login**: the optional `eca_jwt_headless` and `eca_jwt_dpop_headless` entries in `apps`, used with the `native_login` host. Both need an `https://` redirect URI on the site. Credentials are not duplicated; the selected user rotates by API level. See `NativeLoginTests` for the skip and failure rules.

> **Note:** A valid `shared/test/ui_test_config.json` file with login host URLs, user credentials, and app configurations is required. See `shared/test/ui_test_config.json.sample` for the expected format.

### Identity fetch attempts in logcat

After each login the SDK fetches the user's identity. The identity service can briefly reject a fresh token with 401 or 403 (`Wrong_Org`, `Bad_OAuth_Token`), and the SDK then refreshes and retries (uncapped, same as iOS). Each login logs one summary line, and each rejected attempt logs one line, under the `AuthenticationUtilities` tag:

```
adb logcat -s AuthenticationUtilities | grep -E "IDENTITY_ATTEMPTS|Identity request returned"
IDENTITY_ATTEMPTS attempts=N refreshes=M status=<200|code|error|refresh_failed> elapsedMs=T dpop=<bool> community=<bool> pool=<bool> host=<host only>
```

Only the host is logged, never tokens or user data. To tabulate a run, pass a saved `adb logcat -d -v threadtime` dump to `tmp/dpop-community-investigation/collect_identity_attempts_android.sh` in the Workspace repo. See `docs/auth/token-lifecycle.md` ("Identity fetch at login").

## Manual Testing

The app is also useful for hands-on exploration and debugging of the SDK's authentication flows. After logging in, the main screen exposes several interactive features.

### Login Options

Accessible from the login screen before authenticating:

1. Tap the **three-dot menu** (More Options) in the top bar
2. Tap **"Developer Support"**
3. Tap **"Login Options"**

The Login Options screen allows you to override the default boot config for the current login attempt:

- **Web Server Flow toggle** — enable or disable the web server OAuth flow (default: on). When off, the user agent flow is used.
- **Hybrid Auth Token toggle** — enable or disable hybrid authentication tokens (default: on).
- **Override Boot Config toggle** — when enabled, exposes fields to enter a custom **Consumer Key**, **Redirect URI**, and **Scopes** (space-separated). Tap **Save** to apply. This lets you test different app configurations (CA, ECA, Beacon) without rebuilding the app.
- **Use DPoP toggle** — enable or disable DPoP (Demonstrating Proof of Possession) for the current login attempt. As of Mobile SDK 14 this defaults **on** (the toggle initializes from `SalesforceSDKManager.useDPoP`, which now defaults to `true`); turn it off for the Bearer compatibility path. When on, the SDK generates an EC P-256 key pair in AndroidKeyStore and attaches DPoP proof JWTs at token exchange and on every API call. Only meaningful when logging in with a DPoP-enabled ECA.
- **Discovery Result Editor toggle** — when enabled, exposes fields to simulate a Welcome Discovery result by entering a **Login Host** and **Username**. Tap **Save** to arm the simulated discovery result for the next login attempt. This simulates receiving a discovery callback without requiring email verification.

### Native Login

AuthFlowTester has no Native Login code of its own: it uses the SDK's debug Native Login mode, available in any app with developer support enabled (the default in debug builds) that does not register its own Native Login activity. Browser login stays the default.

To switch modes, use the SDK's **Login Options** screen, reachable only when developer support is enabled (the default in debug builds), through the Developer Support menu:

1. Launch the debug app. The login screen appears (in Browser mode, the Chrome custom tab; press Back to close it if needed) and shows the **Login Server Picker** sheet.
2. Tap the **Developer Support** icon (top right of the sheet), or close the sheet and use the **three-dot menu** → **Developer Support**, then choose **Login Options**.
3. At the top, tap **Native** under **Authentication Mode**.
4. Fill in **Client ID**, **Native Callback URL** and **Community Login URL** (the Experience Cloud site URL, including its path), or tap **Import JSON Configuration** and paste a JSON object (`consumerKey`, `redirectUri`, `communityUrl`, `useDPoP`, `useHybridFlow`). Use the **Use DPoP** and **Use Hybrid Authentication** toggles as needed.
5. Press Back. Login restarts and shows the Native Login form.

To return to Browser mode, open Login Options the same way (or tap **Login Options** on the Native Login screen) and tap **Browser**. In Native mode the browser-only options are hidden. The Native Login settings persist across launches and are stored apart from the browser settings: the browser login, including the Native Login browser fallback, keeps using the boot config and the browser DPoP and hybrid options. Switching back to Browser unregisters the Native Login feature markers.

For UI tests, the same settings can be set with launch extras (see [Launch extras](#launch-extras)).

The Native Login screen has username and password fields, **Log In**, **Log In with Browser** (the SDK's fallback to the web login) and **Cancel** (shown while a login is in progress, or when an account already exists). Rejections, such as `eca_jwt_dpop_headless` refusing an unbound authorize request, are shown on the form with the HTTP status, the OAuth error and its description, and a redacted OAuth trace.

See [NativeLoginTests](#nativelogintests) for screenshots of Login Options in both modes, the Native Login form and a rejection (the Login Options values are placeholders).

After a Native Login, the **User Credentials** card shows the session's **OAuth Token Type**: `DPoP` when **Use DPoP** is on, `Bearer` when it is off. With `eca_jwt_dpop_headless` and **Use DPoP** off, login returns `InvalidCredentials`, the form shows the authorize rejection (`400 invalid_request`, missing `dpop_jkt`) and no account is created.

| Native session (DPoP) | Native session (Bearer) |
|---|---|
| ![Native Login session with DPoP token type](Screenshots/native-session-dpop.png) | ![Native Login session with Bearer token type](Screenshots/native-session-bearer.png) |

(Identifying values are redacted.)

### Change Server

From the login screen:

1. Tap the **three-dot menu** → **"Change Server"**
2. Select a login host from the server picker bottom sheet

This switches between regular authentication (in-app WebView) and advanced authentication (Custom Tab) depending on the `.well-known` auth config of the host.

### Main Screen

The main screen shows expandable cards for the current user's data:

- **User Credentials** — expand to inspect identity (username, user ID, org ID), OAuth client configuration (client ID, login domain), tokens (access token, refresh token, format, OAuth token type, scopes), URLs, community info, domains/SIDs, cookies/security, beacon fields, and a **DPoP** section (shown only for DPoP sessions) with the current server-issued DPoP nonce. Sensitive values are masked by default; tap a row to reveal the full value. Long-press any row to copy its value to the clipboard. Tap the share icon on a card header to export the full section as JSON.
- **JWT Details** — appears only when the current user has a JWT access token. Shows decoded header (algorithm, key ID, token type, version) and payload (audience, expiration, issuer, subject, scopes, client ID).
- **OAuth Configuration** — displays the currently configured boot config values: consumer key, callback URL, and scopes.

<img src="Screenshots/session-details.png" alt="Main screen after login with collapsed cards" width="240">

### Bottom Bar Actions

The bottom bar provides three actions:

- **Migrate Access Token** (key icon) — opens the token migration bottom sheet (see below).
- **Switch User** (person-add icon) — opens the SDK's account picker. Select an existing user to switch, or tap "Add New Account" to log in as a second user.
- **Logout** (logout icon) — presents a confirmation dialog, then logs out the current user via `SalesforceSDKManager.logout()`.

### Revoke Access Token

Tap **"Revoke Access Token"** to POST to `/services/oauth2/revoke` with the current access token. A dialog confirms success or failure. After revoking, make a REST API request to trigger the SDK's automatic token refresh.

### Make REST API Request

Tap **"Make REST API Request"** to send a lightweight REST request using the current tokens. A dialog shows success or failure, and an expandable "Response Details" section displays the full JSON response.

### Concurrent REST Requests

The separate **Concurrent REST Requests** card launches a read-only mixed batch without changing
the existing single-request workflow. Its options are collapsed initially:

- **Request count:** 5, 10, 20, or 50 (default 20)
- **Request mix:** fixed weighted cycle of two API Resources requests and one Describe Global request
- **Interruption:** Manual (default), Revoke when requests are in flight, or Logout when requests
  are in flight

Each square represents one request: gray is queued, blue is in flight, green is successful, and red
is failed. Text below the grid reports completed, successful, failed, in-flight, and queued counts. Tap a
red square to inspect and copy its request type, endpoint, HTTP status, error, and response body.
Automatic interruption begins after up to five requests have been submitted to OkHttp and reports its state
inline; it does not show a modal confirmation that would block the race being exercised.

#### Screenshots

| Expanded options | Completed request grid | Tappable error details |
|------------------|------------------------|------------------------|
| ![Concurrent REST request options](Screenshots/concurrent-rest-options.png) | ![Twenty completed concurrent REST requests](Screenshots/concurrent-rest-completed.png) | ![Concurrent REST request error details](Screenshots/concurrent-rest-error-details.png) |

### Token Migration

The token migration sheet allows you to exchange a user's refresh token for a new one under a different connected app configuration.

1. Tap the **key icon** in the bottom bar
2. If multiple users are logged in, select the target user via the radio buttons
3. Enter the new app's **Consumer Key**, **Callback URL**, and optionally **Scopes**
   - Alternatively, tap the **JSON import icon** (top-right of the sheet) to paste a JSON object with keys `remoteConsumerKey`, `oauthRedirectURI`, and `oauthScopes`. The dialog auto-populates from the clipboard.
4. Tap **"Migrate Refresh Token"**
5. If the server requires authorization, tap **Allow** on the OAuth approval page
6. On success, the sheet dismisses and the main screen refreshes with the new tokens

After migration, verify the new configuration by expanding the User Credentials card to check the updated client ID, scopes, and token format.

App Attestation runtime controls, appAttestationEnabled capture timing, Google Cloud project number configuration and redacted App Attestation/OAuth reports are described in [APP_ATTESTATION_CONTROLS.md](APP_ATTESTATION_CONTROLS.md).
