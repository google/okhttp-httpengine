# HttpEngine (Cronet) Transport for OkHttp and Retrofit

This package allows OkHttp and Retrofit users to use
[HttpEngine](https://developer.android.com/reference/android/net/http/HttpEngine)
as their transport layer, benefiting from features like QUIC/HTTP3 support and
connection migration. (In standard Android devices, HttpEngine is in turn backed
by [Cronet](https://developer.android.com/guide/topics/connectivity/cronet)
internally.)

**[API reference docs](https://developer.android.com/develop/connectivity/cronet/okhttp-httpengine/reference/com/google/net/okhttphttpengine/package-summary)**

## First steps

### Installation

The easiest way to import this library is to include it as a Gradle dependency
in your app's `build.gradle` file. Simply add the following line and specify the
desired version. The available VERSION can be found in the
[Google Maven Repo](https://maven.google.com/web/index.html#com.google.net:okhttp-httpengine)
eg `0.1.1`.

```
implementation 'com.google.net:okhttp-httpengine:VERSION'
```

You'll also need to specify a dependency on OkHttp (which you likely already
have).

### Setting up the library

To use this library, add the HttpEngine interceptor to your `OkHttpClient`.

> **Note**: Add the HttpEngine interceptor last, otherwise the subsequent
> interceptors will be skipped.

```kotlin
Config.setContext(context)

val client = OkHttpClient.Builder()
    .addInterceptor(HttpEngineInterceptor())
    .build()
```

You must call `Config.setContext(context)` before making requests (calling it
multiple times is safe; subsequent calls are no-ops).

If `HttpEngine` is not available on the device (for example, on Android versions
prior to Android 14 / API level 34 without Android 12 / S extension version 7),
or if an intercepted call uses an OkHttp feature that this library can detect is
not yet supported (such as custom DNS, `SocketFactory`, `HostnameVerifier`,
certificate pinning, caching, `only-if-cached`, custom proxy configuration
including proxy authentication, disabled `retryOnConnectionFailure`, an explicit
`Accept-Encoding` header, cleartext-only connection specs, or duplex request
bodies), `HttpEngineInterceptor` acts as a no-op and transparently falls back to
the standard OkHttp network stack.

And that's it! You can now benefit from the HttpEngine goodies while using
OkHttp APIs as usual:

```java
String run(String url) throws IOException {
  Request request = new Request.Builder()
      .url(url)
      .build();
  try (Response response = client.newCall(request).execute()) {
    return response.body().string();
  }
}
```

It's almost as simple in Retrofit:

```java
Retrofit retrofit = new Retrofit.Builder()
    .baseUrl("https://api.github.com/")
    .callFactory(client)
    .build();
```

### Verifying that requests use HttpEngine

Because `HttpEngineInterceptor` transparently falls back to standard OkHttp when
`HttpEngine` is unavailable or when a call uses an unsupported feature, we
recommend temporarily passing `InterceptionLogger::logToLogcat` to
`setOnIntercept` during early experimentation to confirm your traffic is
actually going through `HttpEngine` and not falling back unexpectedly:

```kotlin
val interceptor = HttpEngineInterceptor.Builder()
    .setOnIntercept(InterceptionLogger::logToLogcat)
    .build()
```

This writes an `INFO` line to logcat (tag `HttpEngineTransportForOkHttp`) when a
call is about to go through HttpEngine, or a `WARNING` line listing the reasons
when it falls back.

> **Warning**: **Do not use `InterceptionLogger.logToLogcat` in production.** It
> spams **every** intercepted request's full URL (which may include sensitive
> query parameters or tokens) and a full stack trace to logcat.

## Configuration

`HttpEngineInterceptor` creates and manages an internal `HttpEngine` instance
using default settings. Direct `HttpEngine` / `HttpEngine.Builder` configuration
is not currently exposed.

Instead, the library is configured through your `OkHttpClient` options
(currently call, connect, read, and write timeouts, `followRedirects`,
`followSslRedirects`, `cookieJar`, and `authenticator`) and
`HttpEngineInterceptor.Builder`. Call `Config.setContext(context)` before making
requests (subsequent calls are no-ops).

To observe why a call falls back or override whether `HttpEngine` is used on a
per-call basis, pass a callback to
`HttpEngineInterceptor.Builder.setOnIntercept`:

```kotlin
val interceptor = HttpEngineInterceptor.Builder()
    .setOnIntercept { interception ->
        // Observe the request via interception.chain (do not call proceed()).
        // Inspect interception.unsupportedReasons for any detected reasons why
        // HttpEngine cannot be used by default (e.g. UnsupportedReason.CustomDns).
        if (interception.chain.request().url.host == "fallback.example") {
            interception.useHttpEngine = false
        }
    }
    .build()
```

For a ready-made debugging helper during early experimentation, see
[Verifying that requests use HttpEngine](#verifying-that-requests-use-httpengine)
(remember to remove `InterceptionLogger.logToLogcat` before shipping to
production).

## Incompatibilities

While our design principle is to implement the full set of OkHttp APIs on top of
HttpEngine, it's not always possible due to limitations and/or fundamental
incompatibilities of the two layers. We are aware of the following list of
limitations and features that are not provided by the bridge:

-   When a call runs via `HttpEngine` (including when forced via
    `setOnIntercept`), the entirety of OkHttp core is bypassed. Supported
    detectable features that are not yet implemented trigger automatic fallback
    to standard OkHttp; however, features that cannot currently be inspected via
    `Interceptor.Chain` (such as network interceptors, downstream application
    interceptors, custom non-null `SSLSocketFactory` / `X509TrustManager`,
    custom TLS `connectionSpecs`, `protocols`, `pingInterval`, and custom
    `ConnectionPool` settings) are bypassed instead of triggering fallback.
-   It's not possible to set multiple values for a single header key in outgoing
    requests, HttpEngine uses the last value provided.
-   `Accept-Encoding` is automatically populated by HttpEngine. Requests that
    explicitly specify `Accept-Encoding` automatically fall back to standard
    OkHttp (if forced to use `HttpEngine` via `setOnIntercept`, custom values
    are ignored).
-   For requests with a `Range` header, HttpEngine disables compression by
    sending `Accept-Encoding: identity` instead of advertising compression
    encodings (overriding any explicit `Accept-Encoding` header if `HttpEngine`
    is forced via `setOnIntercept`). Standard OkHttp instead omits
    `Accept-Encoding` and leaves compressed responses undecoded, whereas
    HttpEngine fails the request if a server ignores `Accept-Encoding: identity`
    and returns a known compression encoding such as `gzip`.
-   The `Response` object doesn't have the following fields set:
    -   `handshake`
    -   `networkResponse`
    -   `cacheResponse`
    -   `sentRequestAtMillis` / `receivedResponseAtMillis`
-   The `Request` field under `Response` is set as seen by the outmost layer and
    doesn't reflect internal HttpEngine transformations.
-   Response parsing logic is different at places. Generally, HttpEngine is more
    lenient and will silently drop headers/fall back to default values where
    OkHttp might throw an exception (for example, parsing status codes). This
    shouldn't be a concern for typical usage patterns.
-   Error messages differ from standard OkHttp. `HttpEngine` failures with
    unambiguous `android.net.http.NetworkException` error codes are mapped to
    standard `IOException` subclasses (`UnknownHostException`,
    `ConnectException`, `SocketTimeoutException`, `SocketException`, and
    `NoRouteToHostException`), preserving the original `HttpException` as
    `cause` and its message. Because Android's public `NetworkException` API
    does not expose internal error codes and collapses other failures into
    `ERROR_OTHER` (including TLS/SSL certificate, hostname, and handshake
    errors, malformed HTTP responses, truncated bodies, and content decoding
    errors), those failures — along with `ERROR_INTERNET_DISCONNECTED`,
    `ERROR_NETWORK_CHANGED`, `ERROR_CONNECTION_CLOSED`,
    `ERROR_QUIC_PROTOCOL_FAILED`, and `CallbackException` — are surfaced as
    plain `IOException` (with the original `HttpException` as `cause`) rather
    than more specific subclasses such as `SSLHandshakeException`,
    `SSLPeerUnverifiedException`, `SSLException`, or `ProtocolException`.
-   When sending a `RequestBody` with null
    [contentType](https://square.github.io/okhttp/3.x/okhttp/okhttp3/RequestBody.html#contentType--)
    and not zero
    [contentLength](https://square.github.io/okhttp/3.x/okhttp/okhttp3/RequestBody.html#contentLength--),
    missing and empty `Content-Type` headers are overridden to
    `application/octet-stream` (with a warning to Logcat). This is because
    HttpEngine requires a non-empty `Content-Type` on upload.
-   The WebSocket protocol is not supported by HttpEngine, and therefore is not
    supported by this library either.
-   If the HttpEngine interceptor isn't the last application interceptor, the
    subsequent interceptors are bypassed.
-   Most `OkHttpClient` network-related configuration handled by OkHttp's core
    network logic (such as custom DNS, `SocketFactory`, `HostnameVerifier`,
    certificate pinning, caching, custom proxies and proxy authentication, and
    disabled `retryOnConnectionFailure`) triggers automatic fallback to standard
    OkHttp unless forced via `setOnIntercept`. Direct `HttpEngine` configuration
    is not currently exposed.
-   Origin request authentication (`Authenticator` for `401 Unauthorized`
    challenges) is supported with two caveats:
    -   `Authenticator.authenticate(route, response)` is always invoked with
        `route = null`, because `HttpEngine` does not expose connection route or
        destination IP information.
    -   `HttpEngine` does not guarantee that the authenticated follow-up request
        is sent to the same destination IP address as the original request.
    -   If your `Authenticator` requires non-null `Route` information or same-IP
        connection affinity, force fallback to standard OkHttp for those calls
        via `HttpEngineInterceptor.Builder.setOnIntercept`.
    -   Proxy authentication (`proxyAuthenticator` /
        `407 Proxy Authentication Required`) is not supported and continues to
        trigger automatic fallback to standard OkHttp.
-   `connectTimeout` is emulated in the bridge using `UrlRequest.getStatus()`
    because `HttpEngine` does not expose a native per-request connect timeout or
    status-change notifications. While waiting for a pre-header event before
    connection completes, each wait is bounded by
    `min(remaining in stage, read/write timeout)` and queries
    `UrlRequest.getStatus()` when it elapses:

    -   Pre-request stages (`IDLE` through `SSL_HANDSHAKE`, including
        socket-pool waits, proxy/PAC resolution, DNS resolution, TCP/QUIC
        connection establishment, and TLS handshake) are bounded only by
        `connectTimeout` (never aborted by a shorter read/write timeout): the
        bridge only aborts if the request stays in the same pre-request stage
        for a full `connectTimeout`, and advancing to a different pre-request
        stage resets the full `connectTimeout`.
    -   Reaching a post-connect request/response stage (`SENDING_REQUEST`,
        `WAITING_FOR_RESPONSE`, or `READING_RESPONSE`) switches permanently to
        the per-phase read/write timeout.

    Compared to standard OkHttp, this means:

    -   Pre-request stages beyond TCP socket establishment (such as DNS, proxy
        resolution, and TLS handshake) are each bounded by `connectTimeout`.
    -   Because timeouts reset when checked rather than at the exact instant a
        stage changes, a request stalled in a single stage from the start times
        out after `connectTimeout + min(connectTimeout, read/write timeout)` (at
        most ~`2x` `connectTimeout`, guaranteeing at least `1x` `connectTimeout`
        in that stage), multiple consecutive slow stages each receive a fresh
        `connectTimeout`, and a post-connect stall can take up to ~`2x` the
        read/write timeout after the transition.
    -   When the read/write timeout is shorter than `connectTimeout`,
        `UrlRequest.getStatus()` is polled at the read/write timeout cadence
        while connection setup exceeds that duration.
    -   Individual Happy Eyeballs connection attempts are not tracked
        separately.
-   Intermediate `EventListener` stages are not being reported. In addition,
    because `HttpEngineInterceptor` is an application interceptor that
    short-circuits OkHttp's core, OkHttp invokes `EventListener.callEnd` as soon
    as response headers are returned (before `response.body` is read or closed),
    and `EventListener.callFailed` is not invoked if reading the response body
    throws an `IOException`. Note that this is an existing limitation in OkHttp
    itself that also occurs during a cache hit (see
    [OkHttp #9889](https://github.com/lysine-dev/okhttp/issues/9889)).
-   Canceling a call timeout via `Call.timeout().cancel()` (used by `okhttp-sse`
    and other long-lived streaming clients that configure a client-wide
    `callTimeout` and cancel it once response headers arrive) is not observed by
    this library, so the configured `callTimeout` continues to be enforced for
    the duration of the response body. Okio's `Timeout.cancel()` does not mutate
    `timeoutNanos()` or `deadlineNanoTime()`, and because OkHttp exits its own
    `AsyncTimeout` when `HttpEngineInterceptor` returns response headers (see
    [OkHttp #9889](https://github.com/lysine-dev/okhttp/issues/9889)), the
    bridge's call-timeout watcher cannot detect `cancel()` via public
    OkHttp/Okio APIs. As a workaround, either omit `callTimeout` on clients used
    for long-lived streams, or force fallback to standard OkHttp for streaming
    calls via `HttpEngineInterceptor.Builder.setOnIntercept`.

## For contributors

Please see [CONTRIBUTING.md](CONTRIBUTING.md).

## License

This library is licensed under Apache License Version 2.0.

## Security

Eligibility for the
[Google Open Source Software Vulnerability Rewards Program](https://bughunters.google.com/open-source-security)
is determined by the
[Google Open Source Software Vulnerability Reward Program Rules](https://bughunters.google.com/about/rules/open-source/google-open-source-software-vulnerability-reward-program-rules).
