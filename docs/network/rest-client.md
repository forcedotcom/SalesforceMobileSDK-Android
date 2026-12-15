# RestClient, RestRequest and RestResponse

Package: `com.salesforce.androidsdk.rest` (`libs/SalesforceSDK`).

## Overview

| Class | Role |
|---|---|
| `RestClient` | Sends requests to Salesforce for one user. Holds the user's `ClientInfo` (instance URL, org and user ids, community URL), the current access token and the OkHttp client. |
| `RestRequest` | Immutable description of a request: HTTP method, path, optional body and extra headers. |
| `RestResponse` | Wrapper around the OkHttp `Response` with convenience accessors for the body. |

## Obtaining a RestClient

- **Authenticated user:** `SalesforceSDKManager.getInstance().clientManager?.peekRestClient()` returns
  a client for the current user, or `null` if there is no valid user. Activities derived from the SDK
  base activities also receive a client when the app is ready.
- **Unauthenticated:** `SalesforceSDKManager.getInstance().getUnauthenticatedRestClient()` returns a
  client with `UnauthenticatedClientInfo` that sends no user credentials. The SDK uses it for calls made
  before login.

Do not create `OkHttpClient` instances of your own for Salesforce calls: a `RestClient` adds the
authorization header, refreshes expired tokens and sets the SDK user agent.

## Building requests

`RestRequest` has factory methods for common REST API calls. All take the API version, for example
`ApiVersionStrings.getVersionNumber(context)`:

| Area | Factory methods |
|---|---|
| Metadata and discovery | `getRequestForUserInfo`, `getRequestForVersions`, `getRequestForResources`, `getRequestForDescribeGlobal`, `getRequestForMetadata`, `getRequestForDescribe`, `getRequestForLimits` |
| Records | `getRequestForCreate`, `getRequestForRetrieve`, `getRequestForUpdate`, `getRequestForUpsert`, `getRequestForDelete` |
| Queries | `getRequestForQuery` (optionally with a batch size), `getRequestForQueryAll`, `getRequestForSearch` |
| Search and layouts | `getRequestForSearchScopeAndOrder`, `getRequestForSearchResultLayout`, `getRequestForObjectLayout` |
| Collections and trees | `getRequestForCollectionCreate/Retrieve/Update/Upsert/Delete`, `getRequestForSObjectTree` |
| Notifications and priming | `getRequestForNotificationsStatus`, `getRequestForNotification(s)`, `getRequestForNotificationUpdate`, `getRequestForNotificationsUpdate`, `getRequestForPrimingRecords` |

Any other endpoint can be called with a constructor:

```kotlin
val request = RestRequest(
    RestRequest.RestMethod.POST,
    "/services/apexrest/my-endpoint",
    JSONObject().put("name", "value"),
)
```

- `path` is resolved against the user's instance URL. Use the `RestEndpoint` overloads to target the
  login URL (`LOGIN`) instead of the instance (`INSTANCE`, the default).
- The constructors accept a JSON body, an OkHttp `RequestBody`, and additional HTTP headers.

### Batch and composite

`BatchRequest` and `CompositeRequest` (both subclasses of `RestRequest`) bundle several requests into one
round trip, using their builders (`BatchRequestBuilder.addRequest`, `CompositeRequestBuilder.addRequest`
with a reference id, then `build(apiVersion)`). Their responses are `BatchResponse` and
`CompositeResponse`. Batch requests only accept sub-requests whose path starts with
`/services/data/`.

## Sending requests

```kotlin
val client = SalesforceSDKManager.getInstance().clientManager?.peekRestClient() ?: return
val request = RestRequest.getRequestForQuery(apiVersion, "SELECT Id, Name FROM Account LIMIT 10")

// Asynchronous (callbacks run on an OkHttp thread):
client.sendAsync(request, object : RestClient.AsyncRequestCallback {
    override fun onSuccess(request: RestRequest, response: RestResponse) {
        response.consumeQuietly()
    }
    override fun onError(exception: Exception) { }
})

// Synchronous (never on the main thread):
val response = client.sendSync(request)
```

- `sendAsync` returns the OkHttp `Call`, which can be cancelled.
- `sendSync(request, vararg interceptors)` adds network interceptors for one call, on a client that
  shares the connection pool and configuration of the original.
- `buildRequest(restRequest)` returns the OkHttp `Request` without sending it. It resolves the URL
  and applies the additional headers.
- `newWebSocket(request, listener)` opens a WebSocket on the same OkHttp client.

## RestResponse

- `getStatusCode()` and `isSuccess()` (2xx).
- Body accessors: `asString()`, `asJSONObject()`, `asJSONArray()`, `asBytes()`, `asInputStream()`.
- `consume()` / `consumeQuietly()` read the body fully and close the underlying response. Call one of
  them (or one of the body accessors, which consume) before handing control to the UI thread, and always
  for responses whose body you do not read.
- `getRawResponse()` exposes the OkHttp `Response`.

## Authentication and token refresh

Each `RestClient` is created with the user's access token and an `AuthTokenProvider`.

- `OAuthRefreshInterceptor` adds the authorization header (Bearer or DPoP, depending on the token
  type) and, when the server answers 401 (or 403 with `Bad_OAuth_Token` on OAuth and identity
  endpoints), asks the `AuthTokenProvider` for a new access token and retries the request once. Without a
  provider the 401 response is returned.
- If the refresh token is no longer valid, `RestClient.RefreshTokenRevokedException` (an `IOException`)
  is thrown and the SDK logs the user out.
- `refreshAccessToken()` triggers the same serialized refresh path directly.
- See [`docs/auth/token-lifecycle.md`](../auth/token-lifecycle.md) for refresh concurrency, DPoP and
  nonce handling.

## Per-user caches

The OkHttp client builder, client and `OAuthRefreshInterceptor` are cached per `orgId-userId` (one shared
entry for unauthenticated clients), so account switches reuse connection pools and threads.

- `RestClient.clearCaches()` / `clearCaches(UserAccount)` drop the cached entries (the SDK calls them
  at logout).
- `setOkHttpClient(okHttpClient)` replaces the cached client for the user; see below.

## Customization points

| Need | How |
|---|---|
| Use your own `OkHttpClient` for a user | `restClient.setOkHttpClient(client)`. Build it from `restClient.getOkHttpClientBuilder()` or `HttpAccess.createNewClientBuilder()` so the user agent and TLS settings are kept. Note the client is cached for the user and not rebuilt, so a client set here replaces the interceptors the SDK would add. |
| Extra interceptors for one call | `sendSync(request, interceptors...)` |
| Different `HttpAccess` | Pass it to the `RestClient` constructor, or assign `HttpAccess.DEFAULT`. |
| TLS behavior | See `HttpAccess` (TLS versions, the bundled Conscrypt provider). |
