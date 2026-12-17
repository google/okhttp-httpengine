/*
 * Copyright 2022 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.net.okhttphttpengine

import androidx.annotation.VisibleForTesting
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.util.Collections
import javax.net.SocketFactory
import javax.net.ssl.HostnameVerifier
import okhttp3.Authenticator
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * An OkHttp [Interceptor] that routes HTTP traffic through Android's platform
 * [HttpEngine][android.net.http.HttpEngine] instead of the standard OkHttp network stack.
 *
 * ## Setup and lifecycle
 *
 * Call [Config.setContext] once before any call is executed through HttpEngine; otherwise,
 * [intercept] throws [IllegalStateException][java.lang.IllegalStateException] on the first call
 * that uses HttpEngine (fallback calls to standard OkHttp do not initialize HttpEngine).
 *
 * Register this interceptor as an **application interceptor** via
 * [OkHttpClient.Builder.addInterceptor] (not [OkHttpClient.Builder.addNetworkInterceptor]). Add it
 * as the **last** application interceptor so all upstream application interceptors run before the
 * request is sent and after the response is returned; any application interceptors registered after
 * `HttpEngineInterceptor` are bypassed when HttpEngine is used.
 *
 * Kotlin:
 * ```kotlin
 * Config.setContext(applicationContext)
 * val client = OkHttpClient.Builder()
 *     .addInterceptor(HttpEngineInterceptor())
 *     .build()
 * ```
 *
 * Java:
 * ```java
 * Config.setContext(applicationContext);
 * OkHttpClient client = new OkHttpClient.Builder()
 *     .addInterceptor(new HttpEngineInterceptor())
 *     .build();
 * ```
 *
 * `HttpEngineInterceptor` instances are immutable and thread-safe (provided any callback passed to
 * [Builder.setOnIntercept] is thread-safe) and may be shared across concurrent calls and multiple
 * [OkHttpClient] instances. All `HttpEngineInterceptor` instances in the process share a single
 * lazily initialized global [HttpEngine][android.net.http.HttpEngine].
 *
 * ## Availability and automatic fallback
 *
 * Android's platform [HttpEngine][android.net.http.HttpEngine] API is available on devices running
 * Android 14 (API level 34) or higher, or Android 12–13 (API levels 31–33) with S extension version
 * 7 or higher. If HttpEngine is not available on the device, or if the intercepted call uses an
 * OkHttp feature that this library can detect is not yet supported (see [UnsupportedReason]), this
 * interceptor acts as a no-op and transparently falls back to the standard OkHttp stack.
 *
 * Use [Builder.setOnIntercept] to observe detected [UnsupportedReason]s or override whether
 * HttpEngine is used on a per-call basis via [Interception].
 *
 * ## Caveats when HttpEngine is used
 *
 * When a call executes through HttpEngine, this interceptor is largely a drop-in replacement for
 * the OkHttp stack, with the following caveats:
 * 1. **Undetectable OkHttp options are bypassed.** The entirety of OkHttp core is bypassed, and
 *    unsupported features that cannot be inspected via [Interceptor.Chain] will be silently
 *    bypassed rather than triggering automatic fallback. This includes network interceptors,
 *    downstream application interceptors, custom non-null
 *    [SSLSocketFactory][javax.net.ssl.SSLSocketFactory] /
 *    [X509TrustManager][javax.net.ssl.X509TrustManager] instances, custom TLS [ConnectionSpec]s
 *    (such as `RESTRICTED_TLS` or disabling cleartext), custom `protocols`, `pingInterval`,
 *    `fastFallback`, custom [ConnectionPool][okhttp3.ConnectionPool] settings, a global
 *    [ProxySelector.setDefault] configured before building the [OkHttpClient], and intermediate
 *    [EventListener][okhttp3.EventListener] callbacks (other than
 *    [EventListener.followUpDecision][okhttp3.EventListener.followUpDecision]).
 * 2. **Unpopulated [Response] fields.** Due to architectural differences between HttpEngine and
 *    OkHttp, the following fields on returned [Response] objects are not populated: `handshake`,
 *    `networkResponse`, and `cacheResponse` are `null`, and `sentRequestAtMillis` and
 *    `receivedResponseAtMillis` are `0`.
 * 3. **[EventListener][okhttp3.EventListener] completion timing.** Because this application
 *    interceptor short-circuits [Interceptor.Chain.proceed], OkHttp's internal `RealCall` sees no
 *    open `Exchange` and invokes [EventListener.callEnd][okhttp3.EventListener.callEnd] as soon as
 *    response headers are returned (before the response body is read or closed), and
 *    [EventListener.callFailed][okhttp3.EventListener.callFailed] is not invoked if reading the
 *    response body throws an [IOException]. Note that this is an existing OkHttp limitation that
 *    also occurs in standard OkHttp during a cache hit (see
 *    [OkHttp issue #9889](https://github.com/lysine-dev/okhttp/issues/9889)).
 * 4. **Origin and proxy authentication.** Origin request authentication ([Authenticator] on `401
 *    Unauthorized` responses) is supported with two caveats: [Authenticator.authenticate] is always
 *    invoked with a `null` [Route][okhttp3.Route], and HttpEngine does not guarantee that the
 *    authenticated follow-up request will be sent to the same destination IP address as the
 *    original request. Callers whose [Authenticator] requires non-null route information or IP
 *    affinity can force fallback to standard OkHttp via [Builder.setOnIntercept]. Calls with a
 *    custom proxy or `proxyAuthenticator` fall back automatically, but if a system proxy responds
 *    with `407 Proxy Authentication Required`, the `407` response is returned as-is.
 * 5. **Unfollowed redirect response bodies.** HttpEngine does not expose response bodies for
 *    redirects. If a redirect is not followed (for example, because `followRedirects` or
 *    `followSslRedirects` is `false`, `Location` is missing, or the request body is one-shot),
 *    attempting to read the returned [ResponseBody][okhttp3.ResponseBody] throws
 *    [IllegalStateException][java.lang.IllegalStateException] (inspecting headers, `contentType()`,
 *    `contentLength()`, and closing the body remain safe). The sole exception is HTTP `300 Multiple
 *    Choices`, whose body is readable when not followed.
 * 6. **Request headers.** Duplicate header names on outgoing requests are not supported by
 *    HttpEngine; only the last value for a given header name is sent. Caller-supplied framing
 *    headers (`Transfer-Encoding` and `Content-Length`) are stripped before sending; for requests
 *    with a body whose [RequestBody.contentLength][okhttp3.RequestBody.contentLength] is known (not
 *    `-1`), `Content-Length` is set from the body, while unknown-length bodies use HttpEngine's
 *    upload framing.
 * 7. **Upload request bodies.** If a non-zero-length request body has a `null`
 *    [RequestBody.contentType][okhttp3.RequestBody.contentType] and the request has no non-blank
 *    `Content-Type` header, `Content-Type` defaults to `application/octet-stream` and a warning is
 *    logged to logcat (HttpEngine requires a non-empty `Content-Type` for uploads).
 * 8. **Compression and `Range` requests.** HttpEngine manages `Accept-Encoding` automatically and
 *    transparently decodes `br` in addition to `gzip`, `x-gzip`, and `deflate` (stripping
 *    `Content-Encoding` and `Content-Length` on decoded responses). Requests with a `Range` header
 *    and no explicit `Accept-Encoding` stay on HttpEngine, which sends `Accept-Encoding: identity`
 *    and fails the request if a server ignores it and still returns a known compression encoding
 *    such as `gzip`. Requests with an explicit `Accept-Encoding` header fall back automatically
 *    ([UnsupportedReason.ExplicitAcceptEncodingHeader]).
 * 9. **Timeouts.** Call (`callTimeout` / [Call.timeout][okhttp3.Call.timeout]), connect
 *    (`connectTimeout`), read (`readTimeout`), and write (`writeTimeout`) timeouts are enforced
 *    with two caveats:
 *     - `connectTimeout` is emulated via
 *       [UrlRequest.getStatus][android.net.http.UrlRequest.getStatus] because `HttpEngine` does not
 *       expose a native per-request connect timeout or status-change notifications. Pre-request
 *       stages (`IDLE` through `SSL_HANDSHAKE`, including DNS, proxy/PAC resolution, TCP/QUIC
 *       connection establishment, and TLS handshake) are each bounded by `connectTimeout` (never
 *       aborted by a shorter read/write timeout). Because timeouts reset when status is polled
 *       rather than at the exact instant a stage changes, a request stalled in a single pre-request
 *       stage times out after `connectTimeout + min(connectTimeout, read/write timeout)` (at most
 *       ~`2x` `connectTimeout`), consecutive slow pre-request stages each receive a fresh
 *       `connectTimeout`, and a post-connect stall can take up to ~`2x` the read/write timeout
 *       after the transition. Individual Happy Eyeballs connection attempts are not tracked
 *       separately.
 *     - Canceling a call timeout via `Call.timeout().cancel()` (for example in `okhttp-sse` or
 *       other long-lived streaming clients) cannot be observed via public OkHttp/Okio APIs because
 *       Okio's [Timeout.cancel][okio.Timeout.cancel] does not clear `timeoutNanos()` or
 *       `deadlineNanoTime()`, so the captured call deadline continues to be enforced while reading
 *       the response body. As a workaround, omit `callTimeout` on clients used for long-lived
 *       streams or force fallback to standard OkHttp via [Builder.setOnIntercept].
 * 10. **Error exceptions.** HttpEngine failures ([HttpException][android.net.http.HttpException])
 *     with unambiguous [NetworkException][android.net.http.NetworkException] error codes are mapped
 *     to standard `java.net` [IOException] subclasses —
 *     [UnknownHostException][java.net.UnknownHostException] (`ERROR_HOSTNAME_NOT_RESOLVED`),
 *     [ConnectException][java.net.ConnectException] (`ERROR_CONNECTION_REFUSED`),
 *     [SocketTimeoutException][java.net.SocketTimeoutException] (`ERROR_TIMED_OUT`,
 *     `ERROR_CONNECTION_TIMED_OUT`), [SocketException][java.net.SocketException]
 *     (`ERROR_CONNECTION_RESET`), and [NoRouteToHostException][java.net.NoRouteToHostException]
 *     (`ERROR_ADDRESS_UNREACHABLE`) — preserving the original `HttpException` as `cause` and its
 *     message. Other failures (`ERROR_OTHER` — including TLS/SSL certificate, hostname, and
 *     handshake errors, malformed responses, truncated bodies, and content decoding errors — as
 *     well as `ERROR_INTERNET_DISCONNECTED`, `ERROR_NETWORK_CHANGED`, `ERROR_CONNECTION_CLOSED`,
 *     `ERROR_QUIC_PROTOCOL_FAILED`, [CallbackException][android.net.http.CallbackException], and
 *     other `HttpException`s) are thrown as plain [IOException] (with the original `HttpException`
 *     as `cause`) rather than subclasses such as `SSLHandshakeException`,
 *     `SSLPeerUnverifiedException`, `SSLException`, or `ProtocolException`. Cancellations also
 *     throw a plain [IOException], connect, read, and write timeouts throw
 *     [SocketTimeoutException][java.net.SocketTimeoutException], call timeouts and thread
 *     interruptions throw [InterruptedIOException][java.io.InterruptedIOException], and
 *     interceptor-detected protocol/redirect-limit violations throw
 *     [ProtocolException][java.net.ProtocolException].
 * 11. **[TrafficStats][android.net.TrafficStats] tagging and connection sharing.** Active
 *     thread-local tags and UIDs
 *     ([TrafficStats.getThreadStatsTag][android.net.TrafficStats.getThreadStatsTag] and
 *     [TrafficStats.getThreadStatsUid][android.net.TrafficStats.getThreadStatsUid] when not
 *     [TrafficStats.UNSUPPORTED][android.net.TrafficStats.UNSUPPORTED]) are forwarded to
 *     [UrlRequest.Builder.setTrafficStatsTag][android.net.http.UrlRequest.Builder.setTrafficStatsTag]
 *     and
 *     [UrlRequest.Builder.setTrafficStatsUid][android.net.http.UrlRequest.Builder.setTrafficStatsUid]
 *     on the thread executing [intercept] (covering synchronous
 *     [Call.execute][okhttp3.Call.execute] calls, upstream interceptors, and follow-up requests).
 *     Unlike standard OkHttp, which ignores socket tags when pooling connections, HttpEngine
 *     prevents concurrent HTTP/2 multiplexing across different tags or UIDs and never shares
 *     QUIC/HTTP/3 sessions across different tags or UIDs — avoid high-cardinality tags (such as
 *     thread IDs). Additionally, mixing tagged and untagged requests to the same host on the shared
 *     global HttpEngine can cause reused idle sockets to retain the previous tag and UID or trigger
 *     [StrictMode.VmPolicy.Builder.detectUntaggedSockets][android.os.StrictMode.VmPolicy.Builder.detectUntaggedSockets].
 */
class HttpEngineInterceptor private constructor(private val onIntercept: OnInterceptCallback?) :
  Interceptor {
  /** Creates an [HttpEngineInterceptor] with default options. */
  constructor() : this(onIntercept = null)

  /**
   * Callback invoked before executing a [Call][okhttp3.Call] intercepted by
   * [HttpEngineInterceptor].
   *
   * Register an instance via [Builder.setOnIntercept]. Implementations must be thread-safe if the
   * interceptor is used for concurrent calls.
   */
  fun interface OnInterceptCallback {
    /**
     * Invoked once per [HttpEngineInterceptor.intercept] invocation, before the call is executed
     * through HttpEngine or passed to the downstream OkHttp chain.
     *
     * This callback is not invoked again for internal redirects or authentication challenges
     * handled by [HttpEngineInterceptor]; however, if an upstream application interceptor retries
     * by calling [Interceptor.Chain.proceed] again, each resulting `intercept` call invokes this
     * callback again.
     *
     * This method runs synchronously on the thread executing [HttpEngineInterceptor.intercept] and
     * may be invoked concurrently from multiple threads when calls execute concurrently. It is
     * invoked even when HttpEngine is unavailable on the device or when unsupported OkHttp features
     * are detected (in which case `useHttpEngine` / `getUseHttpEngine()` is initially `false` and
     * `unsupportedReasons` / `getUnsupportedReasons()` contains all detected reasons).
     *
     * Any exception thrown by this method aborts interception and propagates directly from
     * [HttpEngineInterceptor.intercept] without executing the call or invoking downstream
     * interceptors.
     *
     * Implementations **must not** call [Interceptor.Chain.proceed] on `interception.chain`
     * (`interception.getChain()`) and **must not** retain or mutate `interception` after this
     * method returns.
     *
     * @param interception details and per-call configuration for the intercepted call
     */
    fun onIntercept(interception: Interception)
  }

  /**
   * Information and per-call configuration for a single [HttpEngineInterceptor.intercept]
   * invocation, passed to the callback registered with [Builder.setOnIntercept].
   *
   * A fresh `Interception` instance is created for each `intercept` invocation. This class is not
   * thread-safe, and callers **must not** retain or mutate an `Interception` instance after
   * [OnInterceptCallback.onIntercept] returns.
   */
  class Interception
  internal constructor(chain: Interceptor.Chain, unsupportedReasons: Set<UnsupportedReason>) {
    /**
     * The [Interceptor.Chain] for the specific [Call][okhttp3.Call] being intercepted.
     *
     * Use this to inspect the request and effective client options for this call. Callers **must
     * not** call [Interceptor.Chain.proceed] on this object themselves.
     */
    val chain: Interceptor.Chain = chain

    /**
     * An unmodifiable set of reasons why the interceptor does not support executing this
     * [Call][okhttp3.Call] via [HttpEngine][android.net.http.HttpEngine], or empty if no
     * unsupported conditions were detected.
     *
     * All detectable reasons are collected for every call, including when Android's platform
     * [HttpEngine][android.net.http.HttpEngine] API itself is not available
     * ([UnsupportedReason.HttpEngineUnavailable]). This reflects the interceptor's initial
     * assessment and is not affected by changing whether HttpEngine will be used (`useHttpEngine` /
     * `setUseHttpEngine(boolean)`).
     *
     * Note that some unsupported OkHttp features cannot currently be detected via
     * [Interceptor.Chain] and will not appear in this set (see [HttpEngineInterceptor]). Iteration
     * order is unspecified and may change between versions.
     */
    val unsupportedReasons: Set<UnsupportedReason> = Collections.unmodifiableSet(unsupportedReasons)

    /**
     * Whether [HttpEngine][android.net.http.HttpEngine] will be used for this [Call][okhttp3.Call].
     *
     * If `false`, HttpEngine will not be used for this call and this interceptor acts as a no-op,
     * falling back to standard OkHttp (`chain.proceed(chain.request())`).
     *
     * Initially `true` if and only if `unsupportedReasons` (`getUnsupportedReasons()`) is empty.
     *
     * Callbacks may change this property (`useHttpEngine = ...` in Kotlin, `setUseHttpEngine(...)`
     * in Java) before [OnInterceptCallback.onIntercept] returns to override the interceptor's
     * decision. Overriding it to `true` when HttpEngine is available forces execution through
     * HttpEngine at the caller's own risk: most unsupported OkHttp options (such as custom DNS,
     * proxy settings, certificate pinning, HTTP cache, or explicit `Accept-Encoding`) will be
     * silently ignored, and forcing HttpEngine for a duplex request body
     * ([UnsupportedReason.DuplexRequestBody]) may fail or deadlock because HttpEngine does not
     * support bidirectional request streaming. Setting it to `true` when HttpEngine is not
     * available on the device ([UnsupportedReason.HttpEngineUnavailable]) causes
     * [HttpEngineInterceptor.intercept] to throw
     * [UnsupportedOperationException][java.lang.UnsupportedOperationException].
     *
     * Do not mutate this property after [OnInterceptCallback.onIntercept] returns.
     */
    var useHttpEngine: Boolean = unsupportedReasons.isEmpty()
  }

  /**
   * Intercepts an OkHttp call and executes it via [HttpEngine][android.net.http.HttpEngine] when
   * available and supported (or forced via [Builder.setOnIntercept]), or otherwise falls back to
   * the downstream OkHttp chain via [Interceptor.Chain.proceed].
   *
   * Any exception thrown by a callback registered via [Builder.setOnIntercept] propagates directly
   * without executing the call or invoking downstream interceptors.
   *
   * @param chain the OkHttp interceptor chain for the intercepted call
   * @return the HTTP [Response] from HttpEngine, or from the downstream OkHttp chain on fallback
   * @throws IOException if the network request fails, times out, is canceled, or if the downstream
   *   OkHttp chain throws an [IOException] on fallback
   * @throws java.lang.IllegalStateException if [Config.setContext] has not been called before the
   *   first call is executed via HttpEngine
   * @throws java.lang.UnsupportedOperationException if a callback registered via
   *   [Builder.setOnIntercept] forces HttpEngine execution (`useHttpEngine = true` /
   *   `setUseHttpEngine(true)`) while HttpEngine is unavailable on the device
   *   ([UnsupportedReason.HttpEngineUnavailable])
   */
  @Throws(IOException::class)
  override fun intercept(chain: Interceptor.Chain): Response {
    if (!HttpEngineAvailability.isAvailable()) {
      check(!shouldUseHttpEngine(chain, httpEngineAvailable = false))
      return chain.proceed(chain.request())
    }
    if (!shouldUseHttpEngine(chain, httpEngineAvailable = true)) {
      return chain.proceed(chain.request())
    }
    val callTimeout = CallTimeout.from(chain.call())
    return FollowUpHandler.execute(chain, callTimeout) { request ->
      CookieHandler.execute(request, chain.cookieJar) { requestWithCookies ->
        RequestResponseConverter.execute(
          requestWithCookies,
          chain.connectTimeoutMillis().fromOkHttpTimeoutToDuration(),
          chain.readTimeoutMillis().fromOkHttpTimeoutToDuration(),
          chain.writeTimeoutMillis().fromOkHttpTimeoutToDuration(),
          chain.call(),
          callTimeout,
        )
      }
    }
  }

  @JvmSynthetic
  @VisibleForTesting
  internal fun shouldUseHttpEngine(
    chain: Interceptor.Chain,
    httpEngineAvailable: Boolean,
    getDefaultProxySelector: () -> ProxySelector? = ProxySelector::getDefault,
  ): Boolean {
    val unsupportedReasons =
      collectUnsupportedReasons(chain, httpEngineAvailable, getDefaultProxySelector)
    val interception = Interception(chain, unsupportedReasons)
    onIntercept?.onIntercept(interception)
    if (!interception.useHttpEngine) {
      return false
    }
    if (!httpEngineAvailable) {
      throw UnsupportedOperationException(
        "Cannot use HttpEngine because it is not available on this device."
      )
    }
    return true
  }

  /**
   * A builder for [HttpEngineInterceptor].
   *
   * This builder is not thread-safe. The same builder may be reused to build multiple
   * [HttpEngineInterceptor] instances; mutating the builder after calling [build] does not affect
   * previously built interceptors.
   *
   * @constructor Creates a new [Builder] with default options.
   */
  class Builder() {
    private var onIntercept: OnInterceptCallback? = null

    /**
     * Sets a callback to be invoked on every [HttpEngineInterceptor.intercept] invocation of the
     * built [HttpEngineInterceptor].
     *
     * The callback is invoked once per `intercept` invocation—it is not invoked again for internal
     * redirects or authentication challenges handled by [HttpEngineInterceptor], though an upstream
     * application interceptor that retries via [Interceptor.Chain.proceed] triggers another
     * `intercept` invocation and therefore another callback invocation. It runs synchronously on
     * the calling thread, may be invoked concurrently from multiple threads, and any exception it
     * throws propagates from [HttpEngineInterceptor.intercept]. See
     * [OnInterceptCallback.onIntercept] for the full contract.
     *
     * If HttpEngine is not available on the device, or if the call uses an unsupported OkHttp
     * feature, the callback is still invoked with `useHttpEngine` (`getUseHttpEngine()`) initially
     * set to `false` and `unsupportedReasons` (`getUnsupportedReasons()`) populated with all
     * detected reasons.
     *
     * Calling this method multiple times replaces any previously registered callback. Passing
     * `null` clears any previously registered callback.
     *
     * During early experimentation and local debugging, consider passing
     * [InterceptionLogger.logToLogcat] (`InterceptionLogger::logToLogcat`) to log whether each
     * request uses HttpEngine or falls back to OkHttp. **Do not use [InterceptionLogger] in
     * production** as it spams full URLs to logcat.
     *
     * @param onIntercept callback invoked before executing each intercepted call, or `null` to
     *   clear any previously registered callback
     * @return this builder for chaining
     */
    fun setOnIntercept(onIntercept: OnInterceptCallback?): Builder = apply {
      this.onIntercept = onIntercept
    }

    /**
     * Builds a new [HttpEngineInterceptor] with a snapshot of this builder's current configuration.
     *
     * Subsequent modifications to this builder do not affect already-built interceptors.
     *
     * @return a new [HttpEngineInterceptor] instance
     */
    fun build(): HttpEngineInterceptor = HttpEngineInterceptor(onIntercept)
  }
}

private class DefaultOkHttpClientValues(
  val hostnameVerifier: HostnameVerifier,
  val socketFactory: SocketFactory,
  val nullProxySelector: ProxySelector,
)

private val defaultOkHttpClientValues: DefaultOkHttpClientValues by lazy {
  // Pass Proxy.NO_PROXY and ConnectionSpec.CLEARTEXT so building this reference client avoids
  // calling ProxySelector.getDefault() (which may change at runtime or throw SecurityException)
  // and avoids initializing the platform TLS stack (which triggers StrictMode slow-call notices
  // on Android). Passing Proxy.NO_PROXY also causes OkHttp to populate `proxySelector` with its
  // internal `NullProxySelector` singleton.
  val defaultClient =
    OkHttpClient.Builder()
      .proxy(Proxy.NO_PROXY)
      .connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
      .build()
  DefaultOkHttpClientValues(
    hostnameVerifier = defaultClient.hostnameVerifier,
    socketFactory = defaultClient.socketFactory,
    nullProxySelector = defaultClient.proxySelector,
  )
}

/**
 * Collects all detectable [UnsupportedReason]s for executing [chain] via `HttpEngine`, or returns
 * an empty set if the call is supported.
 */
private fun collectUnsupportedReasons(
  chain: Interceptor.Chain,
  httpEngineAvailable: Boolean,
  getDefaultProxySelector: () -> ProxySelector?,
): Set<UnsupportedReason> = buildSet {
  val request = chain.request()
  val defaults = defaultOkHttpClientValues

  if (!httpEngineAvailable) {
    add(UnsupportedReason.HttpEngineUnavailable())
  }

  // Application interceptors: upstream interceptors have already executed before us.
  // TODO: Detect and fall back if any application interceptors are configured after
  // HttpEngineInterceptor once OkHttp exposes the interceptor list on Interceptor.Chain
  // (https://github.com/square/okhttp/issues/9531).

  // Custom DNS: not supported by HttpEngine.
  if (chain.dns !== Dns.SYSTEM) {
    add(UnsupportedReason.CustomDns())
  }

  // Custom SocketFactory: not supported by HttpEngine.
  if (chain.socketFactory !== defaults.socketFactory) {
    add(UnsupportedReason.CustomSocketFactory())
  }

  // SSL SocketFactory / TrustManager (and cleartext-only connection specs):
  // If TLS has been disabled (e.g. ConnectionSpec.CLEARTEXT only) or cleared via
  // chain.withSslSocketFactory(null, null), fall back so OkHttp enforces the restriction.
  if (chain.sslSocketFactoryOrNull == null || chain.x509TrustManagerOrNull == null) {
    add(UnsupportedReason.TlsDisabled())
  }
  // TODO: Detect and fall back (or support) custom non-null SSLSocketFactory / X509TrustManager
  // once OkHttp makes it possible to distinguish them from the default platform instances
  // (https://github.com/square/okhttp/issues/9744).

  // SSL HostnameVerifier: not yet supported.
  // TODO: Remove this fallback once custom HostnameVerifier support is implemented.
  if (chain.hostnameVerifier !== defaults.hostnameVerifier) {
    add(UnsupportedReason.CustomHostnameVerifier())
  }

  // SSL Certificate pinning: not yet supported.
  // Check pins.isNotEmpty() instead of comparing against CertificatePinner.DEFAULT, because
  // OkHttpClient wraps the default CertificatePinner with a CertificateChainCleaner when TLS is
  // enabled, so `chain.certificatePinner != CertificatePinner.DEFAULT` even on default clients.
  // Checking across all configured pins (not only pins matching the initial URL's host) also
  // covers redirects to a pinned host, after which we can no longer fall back to OkHttp.
  // TODO: Pass pins through to HttpEngine.Builder.addPublicKeyPins (falling back only for
  // unsupported options like single-wildcard `*.` patterns or SHA-1 pins).
  if (chain.certificatePinner.pins.isNotEmpty()) {
    add(UnsupportedReason.CertificatePinning())
  }

  // SSL Connection specs: cleartext-only clients are detected via sslSocketFactoryOrNull == null
  // above.
  // TODO: Detect custom TLS connectionSpecs (e.g. RESTRICTED_TLS, custom cipher suites, or
  // disabling cleartext) once OkHttp exposes connectionSpecs on Interceptor.Chain
  // (https://github.com/square/okhttp/issues/9741).

  // SSL Handshake info (Response.handshake): impossible to determine in advance whether the caller
  // will inspect Response.handshake after intercept() returns, so this cannot trigger fallback.

  // Protocols:
  // TODO: Detect non-default protocols (and pass them through to HttpEngine.Builder) once OkHttp
  // exposes protocols on Interceptor.Chain (https://github.com/square/okhttp/issues/9742).

  // Connection pool:
  // ConnectionPool creates a distinct instance per OkHttpClient and does not expose its
  // configuration (maxIdleConnections, keepAliveDuration, connectionListener) on the public API,
  // so it is not possible to detect whether a custom ConnectionPool is in use. Even if we could, it
  // seems safe to ignore any customizations as they should not affect correctness.

  // Call timeout: supported via CallTimeout across follow-ups (redirects and 401 authentication),
  // uploads, response headers, and response body reading.

  // Connect, read, and write timeouts: supported via RequestRunner (which emulates connectTimeout
  // using UrlRequest.getStatus) and RequestBodyWriter.

  // Request authentication (401 challenges via chain.authenticator): supported via FollowUpHandler
  // (with route = null and without same-IP connection affinity guarantees). Proxy authentication
  // (chain.proxyAuthenticator) still triggers fallback under custom proxies below.

  // Redirects (followRedirects / followSslRedirects): supported via FollowUpHandler.

  // Retries: retryOnConnectionFailure defaults to true and HttpEngine handles some connection
  // retries internally without exposing a way to disable them. Fall back when explicitly disabled.
  // TODO: Remove or adjust once OkHttp-compatible retry logic (e.g. 408 / 503 retries) is
  // implemented; with retryOnConnectionFailure == true (the default), we cannot distinguish callers
  // that rely on OkHttp's retry behavior from default clients.
  if (!chain.retryOnConnectionFailure) {
    add(UnsupportedReason.RetryOnConnectionFailureDisabled())
  }

  // Auto-added headers / cookies (cookieJar): supported via CookieHandler and
  // RequestResponseConverter.

  // Custom compression options: HttpEngine overrides any user-supplied Accept-Encoding header and
  // transparently decodes encodings it supports, so fall back when Accept-Encoding is explicitly
  // set on the request.
  // Note: Requests with a Range header (and no explicit Accept-Encoding) intentionally stay on
  // HttpEngine rather than falling back, because HttpEngine (Chromium //net) already suppresses
  // compression encodings on Range requests by sending `Accept-Encoding: identity`. (Unlike OkHttp,
  // which omits Accept-Encoding and delivers compressed Range responses undecoded, HttpEngine
  // rejects responses that ignore `Accept-Encoding: identity` and still return a known compression
  // encoding such as `gzip`; callers that explicitly set Accept-Encoding alongside Range still fall
  // back below.)
  if (request.header("Accept-Encoding") != null) {
    add(UnsupportedReason.ExplicitAcceptEncodingHeader())
  }

  // Caching: not yet implemented. Also handle Cache-Control: only-if-cached, where standard OkHttp
  // returns a synthetic 504 response without hitting the network even when cache is null.
  // TODO: Remove these fallbacks once caching is implemented.
  if (chain.cache != null) {
    add(UnsupportedReason.CacheConfigured())
  }
  if (request.cacheControl.onlyIfCached) {
    add(UnsupportedReason.OnlyIfCachedRequest())
  }

  // Network interceptors (including Android Studio Network Inspector):
  // TODO: Detect and fall back (or run them) once OkHttp exposes networkInterceptors on
  // Interceptor.Chain (https://github.com/square/okhttp/issues/9531).

  // Custom proxies: not yet implemented. Checking proxy != null also catches Proxy.NO_PROXY, which
  // bypasses the system proxy (whereas HttpEngine uses the system proxy by default).
  // TODO: Implement proxy support via HttpEngine.Builder.setProxyOptions where possible.
  if (chain.proxy != null) {
    add(UnsupportedReason.ExplicitProxy())
  }
  val defaultProxySelector =
    try {
      getDefaultProxySelector()
    } catch (_: SecurityException) {
      null
    }
  // When OkHttpClient.Builder is configured with an explicit proxy, OkHttp automatically assigns
  // its internal NullProxySelector to proxySelector. Avoid reporting a spurious
  // CustomProxySelector alongside ExplicitProxy in that case.
  val isImplicitNullProxySelector =
    chain.proxy != null && chain.proxySelector === defaults.nullProxySelector
  // TODO: It is not possible to detect whether ProxySelector.setDefault(...) was called globally
  // with a custom selector before the OkHttpClient was built, because ProxySelector exposes no API
  // to distinguish the platform default from a custom global default.
  if (!isImplicitNullProxySelector && chain.proxySelector !== defaultProxySelector) {
    add(UnsupportedReason.CustomProxySelector())
  }
  if (chain.proxyAuthenticator !== Authenticator.NONE) {
    add(UnsupportedReason.CustomProxyAuthenticator())
  }

  // Event listeners: intentionally do NOT fall back when an EventListener is installed. Even
  // though intermediate network events are not emitted, falling back unconditionally would also
  // trigger on listeners that only observe top-level/cancellation events (including our own
  // internal cancellation listener on upstream interceptor retries) and OkHttp does not expose
  // which callbacks a listener overrides.
  // Because this application interceptor short-circuits chain.proceed(), OkHttp's RealCall never
  // creates an internal Exchange, so RealCall invokes EventListener.callEnd() as soon as
  // intercept() returns response headers (before response.body is read or closed) and never invokes
  // EventListener.callFailed() on response body read failures. This is an existing limitation in
  // OkHttp itself, where the same thing happens during a cache hit (CacheInterceptor returns a
  // cached response with no open Exchange, causing RealCall to call noMoreExchanges(null) before
  // the cached body is read or closed). Deferring RealCall completion until response body close
  // requires a new OkHttp public API hook (the same RealCall lifecycle gap that CallTimeout works
  // around for call timeouts; see https://github.com/lysine-dev/okhttp/issues/9889).
  // TODO: Emit additional EventListener stages where possible and defer callEnd/callFailed once
  // OkHttp resolves https://github.com/lysine-dev/okhttp/issues/9889.

  // WebSocket: OkHttp bypasses application interceptors for newWebSocket() calls, so WebSockets
  // already fall back to standard OkHttp automatically.

  // Duplex request bodies (bidirectional streaming): not supported via UrlRequest.
  if (request.body?.isDuplex() == true) {
    add(UnsupportedReason.DuplexRequestBody())
  }

  // HTTP/2 pings (pingIntervalMillis):
  // TODO: Detect non-zero pingIntervalMillis once OkHttp exposes it on Interceptor.Chain.

  // Fast fallback (Happy Eyeballs):
  // TODO: Detect non-default fastFallback once OkHttp exposes it on Interceptor.Chain.
}
