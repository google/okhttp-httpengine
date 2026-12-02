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
 * An OkHttp interceptor that redirects HTTP traffic to use HttpEngine instead of using the OkHttp
 * network stack.
 *
 * The interceptor should be used as the last application interceptor to ensure that all other
 * interceptors are visited before sending the request on wire and after a response is returned.
 *
 * If Android's platform `android.net.http.HttpEngine` API is not available on the device (for
 * example, on Android versions before API level 34 without S extension version 7), or if the
 * intercepted call uses an OkHttp feature that this library can detect is not yet supported, this
 * interceptor acts as a no-op and transparently falls back to the standard OkHttp stack.
 *
 * Use [Builder.setOnIntercept] to observe or override whether HttpEngine is used on a per-call
 * basis via [Interception].
 *
 * When HttpEngine is used, the interceptor is a plug-and-play replacement for the OkHttp stack for
 * the most part, however, there are some caveats to keep in mind:
 * 1. The entirety of OkHttp core is bypassed. Some unsupported features that cannot be detected via
 *    the current OkHttp `Interceptor.Chain` API (such as network interceptors, downstream
 *    application interceptors, custom non-null `SSLSocketFactory` / `X509TrustManager`, custom TLS
 *    `connectionSpecs`, and `protocols`) will be bypassed rather than triggering automatic
 *    fallback.
 * 2. Some response fields are not being populated due to mismatches between HttpEngine's and
 *    OkHttp's architecture.
 * 3. Because this application interceptor short-circuits [Interceptor.Chain.proceed], OkHttp's
 *    internal `RealCall` sees no open `Exchange` and invokes [okhttp3.EventListener.callEnd] as
 *    soon as response headers are returned (before `response.body` is read or closed), and
 *    [okhttp3.EventListener.callFailed] is not invoked if reading the response body throws an
 *    [IOException]. Note that this is an existing OkHttp limitation that also occurs in standard
 *    OkHttp during a cache hit (see
 *    [OkHttp issue #9889](https://github.com/lysine-dev/okhttp/issues/9889)).
 * 4. Origin request authentication ([Authenticator] on `401 Unauthorized` responses) is supported
 *    with two caveats: [Authenticator.authenticate] is always invoked with a `null`
 *    [okhttp3.Route], and `HttpEngine` does not guarantee that the authenticated follow-up request
 *    will be sent to the same destination IP address as the original request. Callers whose
 *    [Authenticator] requires non-null route information or IP affinity can force fallback to
 *    standard OkHttp via [Builder.setOnIntercept].
 */
class HttpEngineInterceptor internal constructor(builder: Builder) : Interceptor {
  private val onIntercept: OnInterceptCallback? = builder.onIntercept

  /** Creates an [HttpEngineInterceptor] with default options. */
  constructor() : this(Builder())

  /**
   * Callback invoked on every [okhttp3.Call] intercepted by [HttpEngineInterceptor].
   *
   * Register an instance via [Builder.setOnIntercept].
   */
  fun interface OnInterceptCallback {
    /**
     * Invoked before executing an intercepted [okhttp3.Call].
     *
     * @param interception details and per-call configuration for the intercepted call
     */
    fun onIntercept(interception: Interception)
  }

  /**
   * Information and per-call configuration for a single intercepted [okhttp3.Call], passed to the
   * callback registered with [Builder.setOnIntercept].
   */
  class Interception
  internal constructor(chain: Interceptor.Chain, unsupportedReasons: Set<UnsupportedReason>) {
    /**
     * The [Interceptor.Chain] for the specific [okhttp3.Call] being intercepted.
     *
     * Use this to inspect which request this interception applies to and the effective client
     * options. Callers **must not** call [Interceptor.Chain.proceed] on this object themselves.
     */
    val chain: Interceptor.Chain = chain

    /**
     * An unmodifiable set of reasons why the interceptor does not support executing this
     * [okhttp3.Call] via `HttpEngine`, or empty if no unsupported conditions were detected.
     *
     * All detectable reasons are collected for every call, including when Android's platform
     * `android.net.http.HttpEngine` API itself is not available
     * ([UnsupportedReason.HttpEngineUnavailable]). This reflects the interceptor's initial
     * assessment and is not affected by modifying [useHttpEngine].
     *
     * Note that some unsupported OkHttp features cannot currently be detected via
     * [Interceptor.Chain] and will not appear in this set. Iteration order is unspecified and may
     * change between versions.
     */
    val unsupportedReasons: Set<UnsupportedReason> = Collections.unmodifiableSet(unsupportedReasons)

    /**
     * Whether HttpEngine will be used for this [okhttp3.Call].
     *
     * If `false`, HttpEngine will not be used for this call and this interceptor turns into a
     * no-op, falling back to standard OkHttp (`chain.proceed(chain.request())`).
     *
     * Initially `true` if and only if [unsupportedReasons] is empty.
     *
     * Callbacks may change this property to override the interceptor's decision. Overriding it to
     * `true` when `HttpEngine` is available forces execution through `HttpEngine` even if an
     * unsupported OkHttp feature is configured (at the caller's own risk). However, setting it to
     * `true` when `HttpEngine` is not available on the device
     * ([UnsupportedReason.HttpEngineUnavailable]) causes [HttpEngineInterceptor.intercept] to throw
     * [UnsupportedOperationException].
     */
    var useHttpEngine: Boolean = unsupportedReasons.isEmpty()
  }

  @Throws(IOException::class)
  override fun intercept(chain: Interceptor.Chain): Response {
    if (!HttpEngineAvailability.isAvailable()) {
      check(!shouldUseHttpEngine(chain, httpEngineAvailable = false))
      return chain.proceed(chain.request())
    }
    if (!shouldUseHttpEngine(chain, httpEngineAvailable = true)) {
      return chain.proceed(chain.request())
    }
    return FollowUpHandler.execute(chain) { request ->
      CookieHandler.execute(request, chain.cookieJar) { requestWithCookies ->
        RequestResponseConverter.execute(
          requestWithCookies,
          chain.readTimeoutMillis(),
          chain.writeTimeoutMillis(),
          chain.call(),
        )
      }
    }
  }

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

  /** A builder for [HttpEngineInterceptor]. */
  class Builder() {
    internal var onIntercept: OnInterceptCallback? = null
      private set

    /**
     * Sets a callback to be called on every [okhttp3.Call] intercepted by the built
     * [HttpEngineInterceptor].
     *
     * This callback is called once per initial call — it is not called again on retries, redirects,
     * or authentication challenges. It runs synchronously on the thread executing
     * [HttpEngineInterceptor.intercept] and may be invoked concurrently from multiple threads when
     * calls are executed concurrently.
     *
     * If `HttpEngine` is not available on the device, or if the call uses an unsupported OkHttp
     * feature, the callback is still invoked with [Interception.useHttpEngine] initially set to
     * `false` and [Interception.unsupportedReasons] populated with all detected reasons.
     *
     * Calling this method multiple times replaces any previously registered callback. Passing
     * `null` clears any previously registered callback.
     *
     * During early experimentation and local debugging, consider passing
     * [InterceptionLogger.logToLogcat] (`InterceptionLogger::logToLogcat`) to log whether each
     * request uses `HttpEngine` or falls back to OkHttp. **Do not use `InterceptionLogger` in
     * production** as it spams full URLs to logcat.
     *
     * Exceptions thrown from the callback are propagated from [HttpEngineInterceptor.intercept].
     *
     * @param onIntercept callback invoked before executing each intercepted call, or `null` to
     *   clear any previously registered callback
     * @return this builder for chaining
     */
    fun setOnIntercept(onIntercept: OnInterceptCallback?): Builder = apply {
      this.onIntercept = onIntercept
    }

    /** Builds the interceptor. The same builder can be used to build multiple interceptors. */
    fun build(): HttpEngineInterceptor = HttpEngineInterceptor(this)
  }
}

private class DefaultOkHttpClientValues(
  val hostnameVerifier: HostnameVerifier,
  val connectTimeoutMillis: Int,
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
    connectTimeoutMillis = defaultClient.connectTimeoutMillis,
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

  // Call timeout: OkHttp's RealCall tears down its AsyncTimeout as soon as intercept() returns
  // response headers (since no OkHttp Exchange is open), so a call timeout is not enforced while
  // reading the response body.
  // TODO: Remove this fallback once callTimeout is fully enforced through response body reading.
  val callTimeout = chain.call().timeout()
  if (callTimeout.timeoutNanos() != 0L || callTimeout.hasDeadline()) {
    add(UnsupportedReason.CallTimeout())
  }

  // Connect timeout: not yet implemented.
  // TODO: Remove this fallback once connectTimeout is implemented. Note that OkHttp does not
  // distinguish leaving connectTimeout unset from explicitly setting it to the default (10s).
  if (chain.connectTimeoutMillis() != defaults.connectTimeoutMillis) {
    add(UnsupportedReason.CustomConnectTimeout())
  }

  // Read / write timeouts: partially supported via RequestRunner and RequestBodyWriter.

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
  // requires a new OkHttp public API hook (the same RealCall lifecycle gap as callTimeout above;
  // see https://github.com/lysine-dev/okhttp/issues/9889).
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
