# TLS configuration (HttpAccess)

Package: `com.salesforce.androidsdk.auth` (`libs/SalesforceSDK`).

Every OkHttp client the SDK creates (`RestClient`, OAuth/token calls, WebSocket, push registration) starts
from `HttpAccess.createNewClientBuilder()`, so this is the one place where the SDK's TLS behavior is set.
Web views and Custom Tabs use Chromium's own TLS stack and are not affected.

## TLS versions

The client uses OkHttp's `ConnectionSpec.MODERN_TLS` as is, with no explicit TLS version list: it offers
TLS 1.3 and falls back to TLS 1.2 (cipher suites are the `MODERN_TLS` ones). Versions are deliberately not
pinned. Before MSDK 14.0.2 the spec was pinned to TLS 1.2, which prevented TLS 1.3 and therefore hybrid ML-KEM
key exchange; `HttpAccessTlsTest` fails if a version is pinned again.

## Hybrid post-quantum key exchange (ML-KEM)

Salesforce is rolling out TLS 1.3 with hybrid ML-KEM (`X25519MLKEM768`). The device's TLS provider does not
offer it on any Android version tested (API 31 to 37, including a Pixel 8 Pro on Android 17). Conscrypt 2.7.0
and later does. The SDK therefore bundles `org.conscrypt:conscrypt-android` and, by default, uses it for its own
clients and installs it process-wide:

- `createNewClientBuilder()` gives the client an `SSLContext` built from the bundled Conscrypt provider.
- By default the provider is also installed as the top security provider (`Security.insertProviderAt`), when
  `HttpAccess.init` runs or the first client builder is created, so other libraries in the process get ML-KEM
  too. See [Process-wide mode](#process-wide-mode) to turn this off.
- Certificate validation still uses the platform's default `X509TrustManager`, so system and user CAs and the
  app's network security configuration apply as before. The trust manager factory is looked up skipping the
  SDK's own bundled provider instance, so installing it at position 1 does not change trust. A provider named
  "Conscrypt" that the app installed itself is not skipped: it is the app's choice. The first eligible provider that
  offers the algorithm is the intended trust policy (the one an unqualified lookup would select); if it cannot
  initialize (or cannot be instantiated), `createNewClientBuilder()` throws `IllegalStateException` and the error is
  logged: there is no fallback to a lower-priority provider, because that would silently switch SDK requests to
  different trust anchors, and no unconfigured builder is returned, because OkHttp's own lookup could then skip the
  broken factory. This is separate from TLS-provider failures, which still fall back to the device's TLS provider. There is also no unqualified retry that could
  select the excluded provider. The
  bundled Conscrypt 2.10.0 provider does not offer a `TrustManagerFactory` on the tested devices, so installing
  it process-wide does not change the default trust manager of independent clients (a test asserts this). The test app's network
  security configuration trusts a test CA for `localhost`; tests verify a server certificate signed by that CA is
  accepted through the production client builder, and a self-signed certificate that no trust store contains (the fixture is a self-signed leaf, not a leaf issued by a separate untrusted CA) is rejected.
- If the bundled provider cannot be initialized, the SDK logs a warning and configures the client explicitly
  with an `SSLContext` from a TLS provider other than its own bundled one, trying each in turn. The fallback does
  not rely on provider order, so it does not pick the bundled provider even if it was already installed
  process-wide. If the bundled provider itself fails after it was installed, the SDK withdraws the process-wide
  install it made. If no other provider can be configured, the SDK removes the bundled provider it installed.
- The bundled provider is installed process-wide only after a trial `SSLContext` built from it succeeded.
- A failure of the scoped setup for a builder skips the process-wide promotion trial for that builder, so a
  provider the failure just withdrew is not installed again while the builder falls back.
- **Non-TLS impact of process-wide mode.** `Security.insertProviderAt` promotes the whole JCA provider, not only TLS,
  so the provider is first for every algorithm it offers (ciphers, signatures, key factories, message digests).
  Tests with the provider at position 1 verify that unqualified `Cipher` (AES/GCM, RSA/PKCS1), `Signature`
  (SHA256withECDSA) and `Mac` (HmacSHA256) lookups still work with Android Keystore keys, on the API 31 to 37
  emulators. They do not cover every algorithm or every library; an app with unusual JCA usage can opt out with
  `setBundledConscryptProcessWide(false)`.
- **A failure withdraws the provider until a scoped setup succeeds.** After a scoped setup failure withdraws the process-wide provider, nothing reinstalls it (not a repeated `HttpAccess.init()`, not a settings change) until a later client builder completes the scoped setup successfully. A factory-only trial would not exercise the step that failed. Covered by a test.
- **Early settings never promote.** `setBundledConscryptEnabled` and `setBundledConscryptProcessWide` do not install the provider before `HttpAccess.init` runs or the first client builder is created (creating any builder counts, even while Conscrypt is disabled or when the scoped setup fails, though a failed builder never promotes by itself; promotion is allowed from then on, and later settings changes apply immediately). An app that opts out of the process-wide install early therefore cannot leave other libraries holding factories from a provider promoted in between. Covered by tests.
- **Independent clients.** Tests with the provider promoted check that a plain `OkHttpClient` and an unqualified
  `SSLContext.getInstance("TLS")` initialized without trust managers accept a certificate from the test app's
  network security configuration and reject a self-signed certificate that no trust store contains.
- **Feature flags are the last observed state.** `CS` and `CP` are refreshed when SDK code runs (settings changes,
  `HttpAccess.init`, client creation). If an app removes or replaces the provider through `java.security.Security`
  while clients are cached, requests keep reporting the last observed state until the SDK refreshes it.
- A server that does not support ML-KEM (or TLS 1.3) still works: the handshake falls back to classical key
  exchange or TLS 1.2.
- Cost: about 3 to 3.5 MB per ABI of native library and classes added to the app.

## App-level settings

All settings are static on `HttpAccess` and apply to clients created afterwards, so set them early, for
example in `Application.onCreate`, before `SalesforceSDKManager` is initialized. What matters is that they run before the
first `HttpAccess.init()` or client builder creation. `Application.onCreate` can be too late if something runs earlier, for
example a startup `ContentProvider` that initializes the SDK or creates an `HttpAccess` builder; in that case set the
settings from that component (or its earlier hook) instead. Opting out afterwards cannot replace factories that other
libraries already obtained from the promoted provider.

| API | Default | Effect |
|---|---|---|
| `HttpAccess.setBundledConscryptEnabled(boolean)` | `true` | `false` opts out completely: SDK clients use the device's TLS provider (no ML-KEM on current Android versions) and the provider is not installed process-wide. |
| `HttpAccess.isBundledConscryptEnabled()` | | The configured setting, not the actual state: it can be `true` before the SDK is initialized or after the bundled provider failed to initialize, and `false` while clients that were cached earlier still use the bundled provider. |
| `HttpAccess.setBundledConscryptProcessWide(boolean)` | `true` | `true` installs the bundled provider as the top security provider (`Security.insertProviderAt(provider, 1)`), so other libraries in the process that talk to Salesforce directly, without going through `RestClient`/`HttpAccess` (for example an AI SDK with its own networking), also get ML-KEM. `false` keeps the bundled provider limited to the SDK's own clients. Has no effect while the bundled provider is disabled. |
| `HttpAccess.isBundledConscryptProcessWide()` | | Current value. |

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Opt out of the bundled TLS provider altogether:
        // HttpAccess.setBundledConscryptEnabled(false)

        // Or keep it limited to the SDK's own clients (not installed process-wide):
        // HttpAccess.setBundledConscryptProcessWide(false)
        SalesforceSDKManager.initNative(applicationContext, MainActivity::class.java)
    }
}
```

### Calling the settings late

The SDK creates `HttpAccess.DEFAULT` when `SalesforceSDKManager` initializes (no client builder is created at that
point; the first one comes from the first `RestClient` or `getOkHttpClient()` call), and `RestClient` caches clients
per user. A setting changed after that point is only partly effective:

- `setBundledConscryptEnabled(false)` affects only builders created afterwards. `RestClient` clients that
  already exist keep the bundled `SSLContext` until `RestClient.clearCaches()` runs for that user (at that user's
  logout; other users' clients are not affected). The SDK's own OAuth client (`HttpAccess.DEFAULT`) is rebuilt on
  its next use.
- `setBundledConscryptProcessWide(false)` removes the provider from `Security`, but sockets, factories and
  `SSLContext` objects that were already obtained through it keep using Conscrypt.

To be sure nothing uses the bundled provider, call the settings before the first `HttpAccess.init()` or builder creation (first thing in `Application.onCreate`, unless a startup `ContentProvider` or similar runs earlier).

### Process-wide mode

- It is on by default. It changes TLS for every library in the process that obtains its TLS implementation
  through the default JSSE providers after the provider is installed, including libraries that have nothing to
  do with Salesforce. Apps that do not want this should call `setBundledConscryptProcessWide(false)`.
- Objects created before the provider is installed keep the provider they were built with, so to affect other
  libraries the provider must be installed before they initialize their networking. Apps that need to opt
  out must do so before the first `HttpAccess.init()` or client builder creation (usually in `Application.onCreate`, but a startup `ContentProvider` that initializes the SDK runs earlier).
- Platform `HttpsURLConnection` may keep a socket factory that was created earlier by the platform. Libraries
  that create their own `SSLContext` or OkHttp client after the call get the bundled provider.
- If another provider named "Conscrypt" is already installed (for example by the app), the SDK leaves it in
  place and does not insert its own. Turning the option off (or opting out) removes only the provider
  instance the SDK installed. The check and the removal run while holding the `Security.class`
  monitor that `Security`'s own writers (`insertProviderAt`, `addProvider`, `removeProvider`) use, so a
  replacement installed through the public `Security` API is never removed. (A custom Android build that
  does not synchronize those methods would reintroduce a narrow check-then-remove window.)
- Apps that bundle their own Conscrypt artifact should check for duplicate classes; this has not been
  verified yet.

## Feature flags (telemetry)

The SDK reports the state of the bundled provider in the `ftr_` segment of the user agent, as two global
flags (see `docs/feature-flags/feature-flags-reference.md` in the Mobile SDK workspace). They reflect the
current state and are not persisted:

| Code | Meaning |
|---|---|
| `CS` | The most recent client builder the SDK created was configured with the bundled Conscrypt provider (scoped install). Absent if that builder fell back to the device's provider (the bundled provider could not be initialized), or after the app opted out. It is a global flag, not a per-client property: cached `RestClient` clients created earlier keep their configuration, so after a late opt-out they can still use the bundled provider while `CS` is absent. |
| `CP` | The SDK installed the bundled provider process-wide. Absent if the app turned it off, opted out, or another provider named "Conscrypt" was already installed. |

With the defaults both are present. `CS` appears once the first client is created. The flags are registered
only after `SalesforceSDKManager` is initialized.

## Testing

`HttpAccessTlsTest` (TLS versions, handshakes with TLS 1.3-only and TLS 1.2-only servers) and
`HttpAccessConscryptTest` (network security configuration trust, no-device-provider fallback, default-on, default process-wide install, opt-out, turning process-wide off, untrusted certificate
rejected with a certificate error, the `CS`/`CP` feature flags, ownership of the process-wide provider (SDK-installed vs app-installed), the fallback when the bundled setup fails, `cloudflare.com/cdn-cgi/trace` reporting `kex=X25519MLKEM768`) in `libs/test/SalesforceSDKTest`. Run
them on an emulator or device with
`./gradlew :libs:SalesforceSDK:connectedAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.salesforce.androidsdk.auth.HttpAccessConscryptTest,com.salesforce.androidsdk.auth.HttpAccessTlsTest` (both classes, comma-separated).
