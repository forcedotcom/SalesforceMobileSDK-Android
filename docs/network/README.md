# Networking engineering documentation

This directory describes how the Android Mobile SDK makes HTTP requests. All classes live in
`libs/SalesforceSDK`.

## Documents

| Document | Purpose |
|---|---|
| [`tls.md`](tls.md) | TLS versions, the bundled Conscrypt provider (hybrid ML-KEM), and the app-level settings to opt out or to keep it scoped. Process-wide installation is on by default; an app that wants scoped-only behavior must call `setBundledConscryptProcessWide(false)` before the first `HttpAccess.init()` or builder creation. |
| [`rest-client.md`](rest-client.md) | Overview of `RestClient`, `RestRequest` and `RestResponse`: obtaining a client, building and sending requests, authentication and token refresh, customization points. |

## Layers

```
RestClient / RestRequest / RestResponse   (rest package: Salesforce REST API calls for an authenticated user)
        |  builds its OkHttp client from
        v
HttpAccess                                 (auth package: OkHttp client builder, TLS configuration, user agent)
        |
        v
OkHttp  ->  bundled Conscrypt (default; the platform TLS provider if opted out or unavailable)
```

- `RestClient` is the entry point for calls to Salesforce on behalf of a logged-in (or
  unauthenticated) user. Apps and libraries should use it rather than create their own OkHttp
  clients.
- `HttpAccess` creates the `OkHttpClient.Builder` every SDK client starts from (timeouts, user agent,
  connection spec). `OAuth2` also uses it for the login and token endpoints. See [`tls.md`](tls.md).
