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
clients:

- `createNewClientBuilder()` gives the client an `SSLContext` built from the bundled Conscrypt provider.
  The provider is **not** installed process-wide.
- Certificate validation still uses the platform's default `X509TrustManager`, so system and user CAs and the
  app's network security configuration apply as before.
- If the bundled provider cannot be initialized, the SDK logs a warning and the client uses the device's TLS
  provider.
- A server that does not support ML-KEM (or TLS 1.3) still works: the handshake falls back to classical key
  exchange or TLS 1.2.
- Cost: about 3 to 3.5 MB per ABI of native library and classes added to the app.

## App-level settings

All settings are static on `HttpAccess` and apply to clients created afterwards, so set them early, for
example in `Application.onCreate`, before `SalesforceSDKManager` is initialized.

| API | Default | Effect |
|---|---|---|
| `HttpAccess.setBundledConscryptEnabled(boolean)` | `true` | `false` opts out: SDK clients use the device's TLS provider (no ML-KEM on current Android versions). Also turns the process-wide option off. |
| `HttpAccess.isBundledConscryptEnabled()` | | Current value. |
| `HttpAccess.setBundledConscryptProcessWide(boolean)` | `false` | `true` also installs the bundled provider as the top security provider (`Security.insertProviderAt(provider, 1)`). Other libraries in the process that talk to Salesforce directly, without going through `RestClient`/`HttpAccess` (for example an AI SDK with its own networking), then also get ML-KEM. Has no effect while the bundled provider is disabled. |
| `HttpAccess.isBundledConscryptProcessWide()` | | Current value. |

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Opt out of the bundled TLS provider:
        // HttpAccess.setBundledConscryptEnabled(false)

        // Or: share it with every library in the process.
        HttpAccess.setBundledConscryptProcessWide(true)
        SalesforceSDKManager.initNative(applicationContext, MainActivity::class.java)
    }
}
```

### Process-wide mode

- It changes TLS for every library in the process that obtains its TLS implementation through the default
  JSSE providers after the call, including libraries that have nothing to do with Salesforce. Use it only
  if you need it.
- Objects created before the call keep the provider they were built with, so call it before other
  libraries initialize their networking.
- Platform `HttpsURLConnection` may keep a socket factory that was created earlier by the platform. Libraries
  that create their own `SSLContext` or OkHttp client after the call get the bundled provider.
- If another provider named "Conscrypt" is already installed (for example by the app), the SDK leaves it in
  place and does not insert its own. Turning the option off removes only the provider instance the SDK
  installed.
- Apps that bundle their own Conscrypt artifact should check for duplicate classes; this has not been
  verified yet.

## Testing

`HttpAccessTlsTest` (TLS versions, handshakes with TLS 1.3-only and TLS 1.2-only servers) and
`HttpAccessConscryptTest` (default-on, opt-out, process-wide install and removal, untrusted certificate
rejected, `cloudflare.com/cdn-cgi/trace` reporting `kex=X25519MLKEM768`) in `libs/test/SalesforceSDKTest`. Run
them on an emulator or device with
`./gradlew :libs:SalesforceSDK:connectedAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.salesforce.androidsdk.auth.HttpAccessConscryptTest`.
