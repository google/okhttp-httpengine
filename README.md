# HttpEngine Transport for OkHttp

This library lets Android apps using
[OkHttp](https://github.com/lysine-dev/okhttp) (or libraries built on top of
OkHttp, such as [Retrofit](https://github.com/lysine-dev/retrofit)) send HTTP
requests through Android's built-in
[`HttpEngine`](https://developer.android.com/reference/android/net/http/HttpEngine)
networking stack instead of OkHttp's own network stack — without rewriting your
app's networking code.

`HttpEngine` is a modern HTTP client built directly into the Android platform.
On standard Android devices, it is powered by
[Cronet](https://developer.android.com/develop/connectivity/cronet), the same
battle-tested networking stack that powers Chrome.

> **Early Preview (`1.0.0-alpha01`):** This library is currently in alpha. APIs
> and behavior may change before `1.0.0`. See
> [Alpha preview status](#alpha-preview-status) for known alpha limitations.

**[API reference docs](https://developer.android.com/develop/connectivity/cronet/okhttp-httpengine/reference/com/google/net/okhttphttpengine/package-summary)**

## Why use HttpEngine?

-   **HTTP/3 (QUIC) support out of the box:** Standard OkHttp supports HTTP/1.1
    and HTTP/2, but does not support HTTP/3. Routing requests through
    `HttpEngine` enables HTTP/3 over QUIC automatically (alongside HTTP/2 and
    HTTP/1.1), delivering faster connection setup, eliminating TCP head-of-line
    blocking, and improving latency and reliability on lossy or high-latency
    mobile networks.
-   **Battle-tested Chromium networking stack:** On standard Android devices,
    your OkHttp traffic benefits from Chromium's production-hardened networking
    implementation via Cronet.
-   **Negligible app size impact:** Unlike bundling Cronet directly into your
    app (which adds several megabytes of native libraries), `HttpEngine` is
    provided by the Android platform, so this library adds only a small
    Kotlin/Java bridge.
-   **Automatic platform updates:** Because `HttpEngine` is delivered through
    Android's
    [Mainline modular system components](https://source.android.com/docs/core/ota/modular-system)
    (see [Device availability](#device-availability)), your app automatically
    receives protocol improvements, performance optimizations, and security
    fixes via Mainline updates without shipping a new app release.
-   **Low-friction adoption with automatic fallback:** Add a single interceptor
    to your existing `OkHttpClient`. On devices where `HttpEngine` is
    unavailable — or for requests using detectable unsupported OkHttp features —
    the library transparently disables itself and falls back to the standard
    OkHttp stack (note that
    [some OkHttp features are silently bypassed instead of triggering fallback](#okhttp-features-that-are-silently-bypassed)).

## Device availability

This library supports apps with **`minSdk` 24 (Android 7.0) or higher** using
**OkHttp 5.5.0 or higher**.

However, Android's platform `HttpEngine` API (`android.net.http.HttpEngine`) is
only available on:

-   **Android 14 (API level 34) and higher**, and
-   **Android 12 and 13 (API levels 31–33)** with **Android 12 (S) SDK
    Extensions version 7 or higher** (delivered via Android Mainline updates).

**On all other devices**, `HttpEngineInterceptor` automatically disables itself
and acts as a no-op, **transparently falling back to the standard OkHttp
stack**. You do not need to add OS version checks or maintain separate
`OkHttpClient` configurations for older devices.

## Alpha preview status

`1.0.0-alpha01` is an early preview release intended for testing and feedback.
If you encounter bugs or unexpected fallbacks, please report them on the
[GitHub issue tracker](https://github.com/google/okhttp-httpengine/issues)
(include your device's Android API level, S Extensions version, OkHttp version,
and any logged `UnsupportedReason` values).

In addition to general API evolution before `1.0.0`, we are hoping to address
the following limitations before `1.0.0`:

-   **`Config.setContext()` will be removed:** Currently, you must call
    `Config.setContext(context)` before making requests. Once OkHttp releases
    with [OkHttp PR #9913](https://github.com/lysine-dev/okhttp/pull/9913), this
    library will obtain the `Context` directly from OkHttp and remove
    `Config.setContext()`.
-   **HTTP response caching is not supported yet:** Configuring a `Cache` on an
    `OkHttpClient` causes **all** calls on that client to fall back to standard
    OkHttp — not only cacheable requests (and requests using
    `Cache-Control: only-if-cached` also fall back). Supporting OkHttp caching
    in `HttpEngine` mode is blocked on OkHttp releasing
    [OkHttp PR #9763](https://github.com/lysine-dev/okhttp/pull/9763).
-   **Network interceptors are not supported yet:** OkHttp network interceptors
    — including production APM/RUM SDKs as well as debugging tools such as
    Android Studio's Network Inspector — are currently bypassed in `HttpEngine`
    mode. We are hoping to implement partial support for network interceptors
    depending on the outcome of
    [OkHttp PR #9764](https://github.com/lysine-dev/okhttp/pull/9764).
-   **Partial `EventListener` support is not implemented yet:** Most
    intermediate `EventListener` callbacks (such as request/response header and
    body events) are not emitted in `1.0.0-alpha01`. We plan to add partial
    `EventListener` support before `1.0.0` (see
    [Detailed behavioral differences](#detailed-behavioral-differences)).
-   **OkHttp-compatible HTTP retries (`408` / `503`) are not implemented yet:**
    `408` and `503` (`Retry-After: 0`) responses are not automatically retried
    in `1.0.0-alpha01` (see
    [Detailed behavioral differences](#detailed-behavioral-differences)). We
    plan to implement OkHttp-compatible HTTP retries before `1.0.0`.
-   **`Content-Encoding` response-header edge cases:** `1.0.0-alpha01` has some
    edge cases when stripping `Content-Encoding` / `Content-Length` headers on
    decompressed or bodyless responses (see
    [Detailed behavioral differences](#detailed-behavioral-differences)) that we
    plan to fix before `1.0.0`.

## Getting started

### Installation

Add the library from the
[Google Maven Repository](https://maven.google.com/web/index.html#com.google.net:okhttp-httpengine)
in your module's `build.gradle.kts` (make sure `google()` is included in your
Gradle repositories):

```kotlin
dependencies {
    implementation("com.google.net:okhttp-httpengine:1.0.0-alpha01")
}
```

Or in Groovy (`build.gradle`):

```groovy
dependencies {
    implementation 'com.google.net:okhttp-httpengine:1.0.0-alpha01'
}
```

This library requires **OkHttp 5.5.0 or higher** (pulled in as a dependency if
you don't already declare it).

### Setting up the library

First, pass an Android `Context` to `Config.setContext()` (for example, in
`Application.onCreate()` or wherever you initialize your `OkHttpClient`) before
making any requests:

```kotlin
import com.google.net.okhttphttpengine.Config

// Call before making requests (temporary in 1.0.0-alpha01).
Config.setContext(context)
```

> **Note:** `Config.setContext()` is temporary and will be removed once OkHttp
> exposes its application `Context` (see
> [Alpha preview status](#alpha-preview-status)).

Then add `HttpEngineInterceptor` to your `OkHttpClient.Builder` as the **last**
application interceptor:

```kotlin
import com.google.net.okhttphttpengine.HttpEngineInterceptor
import okhttp3.OkHttpClient

val client = OkHttpClient.Builder()
    // Register any other application interceptors before HttpEngineInterceptor.
    .addInterceptor(HttpEngineInterceptor())
    .build()
```

> **Note:** Always add `HttpEngineInterceptor` **last** among your application
> interceptors. Any application interceptors added after it are skipped when a
> request runs through `HttpEngine`.

After adding the interceptor, use OkHttp as usual:

```kotlin
val request = Request.Builder()
    .url("https://example.com/")
    .build()

client.newCall(request).execute().use { response ->
    val body = response.body.string()
}
```

It works the same way with Retrofit:

```kotlin
val retrofit = Retrofit.Builder()
    .baseUrl("https://api.example.com/")
    .client(client)
    .build()
```

### Verifying that requests use HttpEngine

Because `HttpEngineInterceptor` falls back silently to standard OkHttp whenever
`HttpEngine` is unavailable or a call uses an unsupported feature (for example,
if your `OkHttpClient` has a `Cache` or custom `Dns` configured), we recommend
temporarily attaching `InterceptionLogger::logToLogcat` during local development
and early testing to verify your traffic is actually flowing through
`HttpEngine`:

```kotlin
import com.google.net.okhttphttpengine.HttpEngineInterceptor
import com.google.net.okhttphttpengine.InterceptionLogger

val interceptor = HttpEngineInterceptor.Builder()
    .apply {
        if (BuildConfig.DEBUG) {
            setOnIntercept(InterceptionLogger::logToLogcat)
        }
    }
    .build()
```

This writes an `INFO` entry to logcat (tag `HttpEngineTransportForOkHttp`) when
a call uses `HttpEngine`, or a `WARNING` entry listing the detected fallback
reasons when it falls back to OkHttp.

> **Warning:** **Do not use `InterceptionLogger.logToLogcat` in production.** It
> logs **every** intercepted request's full URL (which may contain sensitive
> query parameters or tokens) and captures a stack trace on every call.

### Configuration and per-call control

`HttpEngineInterceptor` creates and manages its internal `HttpEngine` instance
automatically; direct `HttpEngine` / `HttpEngine.Builder` configuration is not
exposed.

Instead, configure networking behavior through your existing `OkHttpClient`
options (including `connectTimeout`, `readTimeout`, `writeTimeout`,
`callTimeout`, `followRedirects`, `followSslRedirects`, `cookieJar`, and
`authenticator`).

To observe why calls fall back, record telemetry, or override whether
`HttpEngine` is used on a per-call basis, register a callback with
`HttpEngineInterceptor.Builder.setOnIntercept`:

```kotlin
val interceptor = HttpEngineInterceptor.Builder()
    .setOnIntercept { interception ->
        // Inspect the request via interception.chain (do not call proceed()).
        // Inspect interception.unsupportedReasons for any detected reasons why
        // HttpEngine will not be used by default (e.g. UnsupportedReason.CustomDns).
        if (interception.chain.request().url.host == "fallback.example") {
            interception.useHttpEngine = false
        }
    }
    .build()
```

## When this library falls back to standard OkHttp

When `HttpEngineInterceptor` detects that `HttpEngine` cannot or should not
handle a call, it acts as a no-op and transparently passes the call through to
the standard OkHttp network stack.

Automatic fallback occurs under any of the following conditions (each
corresponding to an `UnsupportedReason` subclass reported via
`interception.unsupportedReasons` and `InterceptionLogger`):

-   **Device lacks `HttpEngine`** (`HttpEngineUnavailable`): The device runs
    Android 11 (API level 30) or lower, or Android 12–13 (API levels 31–33)
    without S Extensions version 7+. Unlike other reasons, this cannot be
    overridden.
-   **HTTP cache configured** (`CacheConfigured`): An OkHttp `Cache` is
    configured on the client via `OkHttpClient.Builder.cache(...)`. This
    triggers fallback for **all** calls on that client (including `POST` and
    `Cache-Control: no-store` requests, not only cacheable requests). See
    [Alpha preview status](#alpha-preview-status).
-   **Cache-only request** (`OnlyIfCachedRequest`): The request specifies
    `Cache-Control: only-if-cached`.
-   **Custom DNS** (`CustomDns`): A custom `Dns` implementation (other than
    `Dns.SYSTEM`) is configured.
-   **Custom `SocketFactory`** (`CustomSocketFactory`): A custom `SocketFactory`
    (other than the default platform factory) is configured — common triggers
    include `Network.getSocketFactory()` (multi-network binding) and
    `TrafficStats`-tagging socket factory wrappers.
-   **TLS disabled** (`TlsDisabled`): TLS is disabled on the client or call (for
    example, via cleartext-only `ConnectionSpec`s or clearing the SSL socket
    factory / trust manager).
-   **Custom `HostnameVerifier`** (`CustomHostnameVerifier`): A custom
    `HostnameVerifier` is configured.
-   **Certificate pinning** (`CertificatePinning`): One or more pins are
    configured on `CertificatePinner`. This triggers fallback for all calls on
    that client (not only calls whose initial host matches a pin) so redirects
    to pinned hosts are also covered. As a platform-native alternative,
    `HttpEngine` enforces `<pin-set>` entries in Android's
    `network_security_config.xml`.
-   **Explicit proxy** (`ExplicitProxy`): An explicit `Proxy` (including
    `Proxy.NO_PROXY`, which bypasses the system proxy) is configured.
-   **Custom `ProxySelector`** (`CustomProxySelector`): A custom `ProxySelector`
    (other than `ProxySelector.getDefault()`) is configured on the client, or
    the default selector cannot be determined.
-   **Custom proxy authenticator** (`CustomProxyAuthenticator`): A custom
    `proxyAuthenticator` (other than `Authenticator.NONE`) is configured.
-   **Connection-failure retries disabled**
    (`RetryOnConnectionFailureDisabled`): `retryOnConnectionFailure(false)` is
    set. `HttpEngine` performs internal connection retries that cannot be
    disabled.
-   **Explicit `Accept-Encoding` header** (`ExplicitAcceptEncodingHeader`): The
    request explicitly sets an `Accept-Encoding` header (`HttpEngine` manages
    `Accept-Encoding` and decompression itself). Common triggers include
    `okhttp-brotli` (`BrotliInterceptor`) and callers explicitly setting
    `Accept-Encoding: identity` (such as Media3 `OkHttpDataSource`), which
    silently fall back all affected requests.
-   **Duplex request body** (`DuplexRequestBody`): The request uses a duplex
    (bidirectional streaming) `RequestBody` (`isDuplex() == true`).

Two additional cases run on standard OkHttp without reporting an
`UnsupportedReason`:

-   **WebSockets (`OkHttpClient.newWebSocket`):** OkHttp does not run
    application interceptors for WebSockets, so WebSocket connections
    automatically bypass `HttpEngineInterceptor` and always use standard OkHttp.
-   **Manual per-call override:** Setting `interception.useHttpEngine = false`
    inside a `setOnIntercept` callback forces that call to fall back to standard
    OkHttp.

**Notes on fallback:**

-   **Separate connection pools:** Calls that fall back to standard OkHttp use
    OkHttp's connection pool and cannot share TCP/TLS connections with calls
    handled by `HttpEngine`.
-   **Forcing `HttpEngine` (`useHttpEngine = true`):** If your `setOnIntercept`
    callback overrides `interception.useHttpEngine = true` when an
    `UnsupportedReason` is present, the unsupported OkHttp option is ignored for
    that call.

## Behavioral differences in HttpEngine mode

When a call executes through `HttpEngine` (rather than falling back), this
library aims to match standard OkHttp's behavior as closely as possible.
However, due to architectural differences between `HttpEngine` and OkHttp — and
current limitations in OkHttp's `Interceptor` API — there are behavioral
differences to keep in mind.

### OkHttp features that are silently bypassed

> **Important:** Because OkHttp's current `Interceptor` API does not let
> `HttpEngineInterceptor` inspect the settings below, **they do not trigger
> automatic fallback**. Instead, they are **silently ignored** when a request
> runs in `HttpEngine` mode. If your app depends on any of them, force fallback
> via `setOnIntercept` (or omit `HttpEngineInterceptor` from that
> `OkHttpClient`).

-   **Custom `SSLSocketFactory` and `X509TrustManager`:** Custom TLS
    configurations (such as custom trust anchors, self-signed test certificates,
    or mutual TLS / client certificates) are silently ignored. `HttpEngine` uses
    its own TLS stack (BoringSSL via Cronet on standard Android devices) with
    Android's platform trust store and
    [Network Security Config](https://developer.android.com/privacy-and-security/security-config),
    bypassing JCA/Conscrypt security providers. *(Disabling TLS altogether does
    trigger automatic fallback.)*
-   **Custom TLS `ConnectionSpec`s:** Custom TLS versions, cipher suites, and
    TLS-only specs intended to block cleartext HTTP are silently ignored.
    `HttpEngine` uses its own TLS defaults and follows Android's Network
    Security Config for cleartext traffic. *(Cleartext-only specs do trigger
    automatic fallback.)*
-   **Custom `protocols`:** Protocol restrictions (such as forcing `HTTP_1_1`
    only or `H2_PRIOR_KNOWLEDGE`) are silently ignored; `HttpEngine` always
    negotiates HTTP/3, HTTP/2, or HTTP/1.1 automatically.
-   **Network interceptors:** Network interceptors
    (`addNetworkInterceptor(...)`) are not invoked in `HttpEngine` mode.
    Production APM, RUM, and logging SDKs that rely on network interceptors — as
    well as debugging tools such as Android Studio's Network Inspector — will
    not see requests handled by `HttpEngine`. *(See
    [Alpha preview status](#alpha-preview-status).)*
-   **Application interceptors added after `HttpEngineInterceptor`:** Any
    application interceptor registered after `HttpEngineInterceptor` is skipped.
    Always add `HttpEngineInterceptor` last.
-   **Global `ProxySelector.setDefault(...)`:** Calling
    `ProxySelector.setDefault(...)` globally before building an `OkHttpClient`
    cannot be detected, so `HttpEngine` continues using Android's system proxy.
    *(Passing a custom `ProxySelector` directly to
    `OkHttpClient.Builder.proxySelector(...)` does trigger automatic fallback.)*
-   **`ConnectionPool`, HTTP/2 `pingInterval`, and `fastFallback`:**
    `HttpEngine` manages its own internal connection pool, keep-alives, and
    connection racing (Happy Eyeballs). Custom `ConnectionPool` settings,
    `pingInterval`, and `fastFallback` are ignored. Calling
    `client.connectionPool.evictAll()` does not close `HttpEngine` connections,
    and `connectionCount()` / `idleConnectionCount()` do not include
    `HttpEngine` connections.

### Detailed behavioral differences

<details>

<summary><strong>Expand for full details on other behavioral differences in
<code>HttpEngine</code> mode</strong> (errors and exceptions, timeouts, requests
and headers, responses/redirects/retries/auth, <code>EventListener</code>
callbacks, and standalone <code>HttpEngine</code> usage)</summary>

#### Errors and exceptions

-   **Exception subclasses and error messages:** Error messages differ from
    standard OkHttp. Unambiguous `HttpEngine` network errors are mapped to
    standard `IOException` subclasses — `UnknownHostException`,
    `ConnectException`, `SocketTimeoutException`, `SocketException`, and
    `NoRouteToHostException` — preserving the original
    `android.net.http.HttpException` as the `cause`. However, Android's public
    `NetworkException` API does not expose internal error codes and collapses
    many other errors into `ERROR_OTHER` (including TLS/SSL certificate,
    hostname, and handshake errors, malformed HTTP responses, truncated bodies,
    and content-decoding errors). Those failures — along with
    `ERROR_INTERNET_DISCONNECTED`, `ERROR_NETWORK_CHANGED`,
    `ERROR_CONNECTION_CLOSED`, `ERROR_QUIC_PROTOCOL_FAILED`, and
    `CallbackException` — are surfaced as plain `IOException` (with the original
    `HttpException` as `cause`) rather than more specific subclasses such as
    `SSLHandshakeException`, `SSLPeerUnverifiedException`, `SSLException`, or
    `ProtocolException`. Audit any `catch (SSLException)`,
    `catch (SSLHandshakeException)`, or `catch (ProtocolException)` blocks
    (especially retry classifiers that intentionally suppress retries on TLS
    errors), since `ERROR_OTHER` failures will no longer match those handlers.

#### Timeouts and cancellation

-   **Approximate `connectTimeout` across all pre-request stages:** Standard
    OkHttp applies `connectTimeout` strictly to establishing a TCP socket
    (excluding DNS lookup and TLS handshake). Because `HttpEngine` does not
    expose a native per-request connect timeout, this library emulates it by
    periodically checking request progress (`UrlRequest.getStatus()`) when a
    wait interval elapses:
    -   Every pre-request stage (socket-pool waits, proxy resolution, DNS
        lookup, TCP/QUIC connection establishment, and TLS handshake) is
        individually bounded by `connectTimeout`, rather than only TCP socket
        setup.
    -   Because stage progress is checked when waits elapse rather than at the
        exact instant a stage changes, a request stalled in a single stage from
        the start can take up to
        `connectTimeout + min(connectTimeout, read/write timeout)` (at most
        ~`2x` `connectTimeout`) to time out, multiple consecutive slow stages
        each get a fresh `connectTimeout`, and a stall immediately after
        connecting can take up to ~`2x` the read/write timeout.
    -   Individual Happy Eyeballs connection attempts are not timed separately.
-   **`Call.timeout().cancel()` is not observed after headers arrive:**
    Long-lived streaming clients (such as `okhttp-sse`) sometimes configure a
    client-wide `callTimeout` and cancel it via `call.timeout().cancel()` once
    response headers arrive. Due to OkHttp and Okio API limitations (see
    [OkHttp #9889](https://github.com/lysine-dev/okhttp/issues/9889)), this
    library cannot detect `call.timeout().cancel()` after response headers are
    returned, so the configured `callTimeout` remains active while reading the
    response body. As a workaround, omit `callTimeout` on clients used for
    long-lived streams, or force fallback to standard OkHttp for streaming calls
    via `setOnIntercept`.
-   **Relative `callTimeout` start time after headers:** When using a relative
    `callTimeout(...)` (rather than an absolute `Call.timeout().deadline(...)`),
    time spent in upstream application interceptors before
    `HttpEngineInterceptor` runs is not deducted from the post-headers
    response-body timeout budget.
-   **`readTimeout` and `writeTimeout` granularity:** Timeouts are enforced
    around `HttpEngine` buffer callbacks rather than individual OS socket
    syscalls, which can behave slightly differently on very slow, trickling
    streams.
-   **Thread interruption:** Interrupting a thread executing a call in
    `HttpEngine` mode promptly cancels the `HttpEngine` request, preserves the
    thread's interrupt status, and throws `InterruptedIOException` (whereas
    standard OkHttp's blocking socket I/O is not reliably interruptible).

#### Requests, headers, and protocols

-   **Default `User-Agent` header:** If a request does not specify a
    `User-Agent` header, standard OkHttp sends `okhttp/<version>`, whereas
    `HttpEngine` sends `Cronet/<version>`. Set `User-Agent` explicitly if your
    server depends on a specific value.
-   **Duplicate request header names:** `HttpEngine` does not support sending
    multiple values for the same header name on outgoing requests. If you add
    multiple headers with the same key via `Request.Builder.addHeader(...)`,
    only the last value is sent.
-   **Missing or blank `Content-Type` on non-empty request bodies:**
    `HttpEngine` requires a non-empty `Content-Type` header on uploads. If a
    non-zero-length (including unknown-length) `RequestBody` has a `null`
    `contentType()` and the request has no non-blank `Content-Type` header, this
    library overrides `Content-Type` to `application/octet-stream` and logs a
    warning to logcat.
-   **Framing headers on bodyless requests:** Caller-supplied `Content-Length`
    or `Transfer-Encoding` headers on requests without a body are stripped
    before sending to avoid HTTP framing issues in `HttpEngine`.
-   **Compression and `Range` requests:** Standard OkHttp only advertises and
    transparently decompresses `gzip`. `HttpEngine` transparently decompresses
    `gzip`, `deflate`, `br`, and (on devices where enabled) `zstd`. In
    `1.0.0-alpha01`, the library only recognizes lowercase `gzip`, `x-gzip`,
    `deflate`, and `br` when stripping `Content-Encoding` and `Content-Length`
    after decompression: non-lowercase values (such as `GZIP`) and `zstd` leave
    `Content-Encoding` and the compressed `Content-Length` intact (which can
    cause a length mismatch when reading the body), malformed comma-separated
    values with empty tokens (such as `gzip,`) strip headers despite
    `HttpEngine` passing raw bytes through, and bodyless responses (`HEAD`,
    `1xx`, `204`, `304`) with a known `Content-Encoding` have those headers
    stripped (and `204`/`205` with both `Content-Encoding` and a positive
    `Content-Length` are not rejected with `ProtocolException`) — planned to be
    fixed before `1.0.0`. For requests with a `Range` header (and no explicit
    `Accept-Encoding`), standard OkHttp omits `Accept-Encoding` and returns any
    compressed response undecoded, whereas `HttpEngine` sends
    `Accept-Encoding: identity` and fails the request if a server ignores it and
    still responds with a compressed encoding such as `gzip`.
-   **No `Expect: 100-continue` gating:** Unlike standard OkHttp, `HttpEngine`
    does not pause before uploading a request body to wait for a `100 Continue`
    response.
-   **No HTTP `101 Switching Protocols` upgrades:** Raw connection upgrades
    (`Connection: Upgrade` / `Response.socket`) are not supported;
    `Response.socket` is always `null`.
-   **Early server responses during upload:** If the server replies (for
    example, with an error or redirect) before a request body upload finishes,
    `HttpEngine` stops the upload early and delivers the response rather than
    continuing to write into the socket until an I/O error occurs. In addition,
    if `RequestBody.writeTo()` catches and swallows a sink error, the upload
    still fails and aborts the request.
-   **`TrafficStats` tagging and connection sharing:** Active thread-local
    `TrafficStats` tags and UIDs (`TrafficStats.setThreadStatsTag()` /
    `TrafficStats.setThreadStatsUid()`) are forwarded to `HttpEngine`. However,
    unlike standard OkHttp, `HttpEngine` prevents concurrent HTTP/2 multiplexing
    and never shares QUIC/HTTP/3 sessions across different tags or UIDs — avoid
    high-cardinality tags (such as thread IDs). Mixing tagged and untagged
    requests to the same host can also leave a prior tag or UID on a reused idle
    socket.

#### Responses, redirects, retries, and authentication

-   **Unpopulated `Response` fields:** The following `Response` fields are not
    populated in `HttpEngine` mode:
    -   `handshake` (`null`)
    -   `networkResponse` (`null`) — note that code checking
        `response.networkResponse != null` to verify a response came from the
        network will get `false`
    -   `cacheResponse` (`null`)
    -   `socket` (`null`)
    -   `sentRequestAtMillis` and `receivedResponseAtMillis` (`0L`)
-   **`Response.request`:** Reflects the final request after any redirects or
    `401` authentication follow-ups (not necessarily the initial request passed
    into `HttpEngineInterceptor`), but omits cookies added from `CookieJar` and
    internal headers added by `HttpEngine`.
-   **HTTP trailers (breaks gRPC / ConnectRPC over OkHttp):** `HttpEngine`'s
    `UrlRequest` API does not expose HTTP trailers. Any server-sent trailers are
    dropped, and `Response.trailers()` / `Response.peekTrailers()` immediately
    return empty `Headers` without draining the body or checking whether it is
    closed. Unary or server-streaming gRPC and ConnectRPC clients over OkHttp
    rely on trailers and will silently break in `HttpEngine` mode without
    falling back — force fallback for those calls via `setOnIntercept`.
-   **Unreadable redirect bodies:** When a redirect (`301`, `302`, `303`, `307`,
    `308` with a non-empty `Location` header) is *not* followed (for example,
    `followRedirects(false)`, `followSslRedirects(false)` on a cross-scheme
    redirect, or a `307`/`308` redirect with a one-shot request body),
    `HttpEngine` does not provide the redirect's response body, and attempting
    to read `response.body` throws `IllegalStateException`. *(HTTP `300` is an
    exception and its body remains readable when not followed.)*
-   **Origin authentication (`401 Unauthorized`):** `OkHttpClient.authenticator`
    is supported for `401` challenges with two caveats:
    -   `Authenticator.authenticate(route, response)` is always invoked with
        `route = null`, because `HttpEngine` does not expose route or
        destination IP information.
    -   `HttpEngine` does not guarantee that the authenticated follow-up request
        is sent to the same destination IP address as the original request.
    -   If your `Authenticator` needs non-null `Route` information or same-IP
        connection affinity, force fallback to standard OkHttp for those calls
        via `setOnIntercept`.
-   **Proxy authentication (`407 Proxy Authentication Required`):** Clients with
    a custom proxy or `proxyAuthenticator` automatically fall back to standard
    OkHttp. When running in `HttpEngine` mode without a custom proxy, a `407`
    from an Android system proxy is returned as-is without calling
    `proxyAuthenticator` for plaintext HTTP requests, whereas an HTTPS `CONNECT`
    tunnel `407` (as well as a stray `407` from an origin server) fails with a
    plain `IOException` rather than `ProtocolException`.
-   **HTTP and connection-level retries:** In `1.0.0-alpha01`, OkHttp's
    HTTP-level retries (`408 Request Timeout` and `503 Service Unavailable` with
    `Retry-After: 0`) are not yet implemented — those responses are returned
    as-is rather than retried (planned before `1.0.0`; see
    [Alpha preview status](#alpha-preview-status)). Lower-level connection
    recovery (stale socket recovery, multi-IP / Happy Eyeballs fallback, HTTP/2
    `GOAWAY`/`REFUSED_STREAM`, HTTP `421`, and QUIC-to-TCP fallback) is
    performed internally by `HttpEngine` using Chromium's retry rules, so those
    internal retries do not emit `EventListener.retryDecision`, do not populate
    `Response.priorResponse` (for `421`), and are not attached as suppressed
    exceptions on terminal failures.
-   **Lenient parsing and HTTP/1.0 protocol reporting:** `HttpEngine` is
    generally more lenient than OkHttp when parsing malformed response headers
    or status lines (silently normalizing or dropping values where OkHttp might
    throw `ProtocolException`). In addition, cleartext HTTP/1.0 responses report
    `Protocol.HTTP_1_1` because `HttpEngine` does not expose the response
    status-line HTTP version when ALPN is not negotiated.
-   **Closing unread response bodies:** Closing an unread non-empty response
    body immediately cancels the underlying `HttpEngine` request instead of
    attempting to drain the stream to reuse an HTTP/1.1 connection. (Partial
    response chunks for streaming or SSE responses are delivered as they arrive
    without waiting to fill an internal read buffer.)

#### `EventListener` callbacks

-   **Most intermediate events are not emitted:** In `1.0.0-alpha01`, only
    top-level call events (`callStart`, `callEnd`, `callFailed`, `canceled`) and
    `followUpDecision` callbacks are emitted (`retryDecision` is not yet
    emitted; see [Alpha preview status](#alpha-preview-status)). Intermediate
    stages are not invoked:
    -   High-level request/response header and body callbacks (such as
        `requestBody*`, `responseHeaders*`, and `responseBody*`) are not yet
        implemented in `1.0.0-alpha01`; partial support for these callbacks is
        planned before `1.0.0` (see
        [Alpha preview status](#alpha-preview-status)).
    -   Low-level connection and wire callbacks (such as `dns*`, `connect*`,
        `secureConnect*`, `proxySelect*`, `connectionAcquired`/`Released`, and
        `requestHeaders*`) are not emitted because `HttpEngine` does not expose
        those hooks.
-   **Early `callEnd` and missing `callFailed` on body read errors:** Because
    `HttpEngineInterceptor` handles the request in an application interceptor,
    OkHttp invokes `EventListener.callEnd` as soon as response headers are
    returned (before `response.body` is read or closed), and does not invoke
    `EventListener.callFailed` if reading the response body throws an
    `IOException`. Metrics flushed in `callEnd` will therefore reflect
    time-to-first-byte rather than full body download time. *(This is an
    existing limitation in OkHttp itself that also occurs during a cache hit;
    see [OkHttp #9889](https://github.com/lysine-dev/okhttp/issues/9889).)*

#### Standalone `HttpEngine` usage

-   **No shared `HttpEngine` instance:** Apps that also use Android's
    `HttpEngine` API directly cannot share an `HttpEngine` instance with this
    library, so each maintains its own separate connection pool.

</details>

## Comparison with `cronet-transport-for-okhttp`

This library is based on the older
[Cronet Transport for OkHttp](https://github.com/google/cronet-transport-for-okhttp)
(`com.google.net.cronet:cronet-okhttp`). The main differences are:

-   **Uses Android's platform `HttpEngine` directly (no Cronet dependency):**
    This library calls Android's built-in `HttpEngine` API (Cronet in the
    Android platform) directly rather than the Cronet API. It cannot use
    embedded Cronet or Google Play services Cronet. This also keeps the
    dependency tree much smaller: besides OkHttp (and the Kotlin standard
    library), this library has no dependencies — in particular, it does not
    depend on Cronet.
-   **Automatic fallback to standard OkHttp:** Whenever `HttpEngine` cannot be
    used (either because it is unavailable on the device or because a call uses
    an unsupported OkHttp feature), this library automatically falls back to
    standard OkHttp (see
    [When this library falls back to standard OkHttp](#when-this-library-falls-back-to-standard-okhttp)).
-   **Managed `HttpEngine` configured via OkHttp options:** In
    `cronet-transport-for-okhttp`, you create, configure, and pass in a
    `CronetEngine` yourself (and most `OkHttpClient` options are bypassed). In
    this library, you cannot pass, configure, or access `HttpEngine` directly;
    instead, the library automatically instantiates and configures an internal
    `HttpEngine` based on your `OkHttpClient` options.
-   **`Interceptor`-only entry point (no `Call.Factory`):** This library focuses
    solely on the OkHttp `Interceptor` entry point (`HttpEngineInterceptor`);
    the separate `Call.Factory` entry point (`CronetCallFactory`) has been
    removed. Callers migrating from `Call.Factory` can simply configure an
    `OkHttpClient` with `HttpEngineInterceptor` and use that `OkHttpClient` as
    their `Call.Factory`.
-   **Additional OkHttp parity and edge-case fixes:** This library includes many
    fixes for OkHttp compatibility and edge cases compared to
    `cronet-transport-for-okhttp` (such as timeout enforcement, redirects,
    cookies, `401` authentication, prompt call cancellation, and mapping network
    errors to standard `IOException` subclasses).
-   **Kotlin-first:** This library is Kotlin-first and written entirely in
    Kotlin (rather than Java), while remaining usable from Java.
-   **Requires the latest OkHttp:** This library requires OkHttp 5.5.0 or higher
    because it relies on OkHttp `Interceptor` APIs that were added recently for
    this project.
-   **Built with Gradle:** This library can be built directly using Gradle —
    there is no need to use Bazel.

## For contributors

Please see [CONTRIBUTING.md](CONTRIBUTING.md).

## License

This library is licensed under Apache License Version 2.0.

## Security

Eligibility for the
[Google Open Source Software Vulnerability Rewards Program](https://bughunters.google.com/open-source-security)
is determined by the
[Google Open Source Software Vulnerability Reward Program Rules](https://bughunters.google.com/about/rules/open-source/google-open-source-software-vulnerability-reward-program-rules).
