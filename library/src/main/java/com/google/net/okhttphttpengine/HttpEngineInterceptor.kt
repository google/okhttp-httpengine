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
 */
class HttpEngineInterceptor internal constructor(builder: Builder) : Interceptor {
  private val onIntercept: (Interception) -> Unit = builder.onIntercept

  /** Creates an [HttpEngineInterceptor] with default options. */
  constructor() : this(Builder())

  /**
   * Information and per-call configuration for a single intercepted [okhttp3.Call], passed to the
   * callback registered with [Builder.setOnIntercept].
   */
  class Interception internal constructor(chain: Interceptor.Chain, useHttpEngine: Boolean) {
    /**
     * The [Interceptor.Chain] for the specific [okhttp3.Call] being intercepted.
     *
     * Use this to inspect which request this interception applies to and the effective client
     * options. Callers **must not** call [Interceptor.Chain.proceed] on this object themselves.
     */
    val chain: Interceptor.Chain = chain

    /**
     * Whether HttpEngine will be used for this [okhttp3.Call].
     *
     * If `false`, HttpEngine will not be used for this call and this interceptor turns into a
     * no-op, falling back to standard OkHttp (`chain.proceed(chain.request())`).
     *
     * The initial value is `false` if Android's platform `android.net.http.HttpEngine` API is not
     * available on this device, or if the interceptor detects that the call uses an unsupported
     * OkHttp feature (such as custom DNS, socket factory, hostname verifier, certificate pinning,
     * authentication, caching, proxy configuration, call or connect timeout, disabled retry on
     * connection failure, explicit `Accept-Encoding` header, `only-if-cached` request directive, or
     * a duplex request body). Otherwise, the initial value is `true`.
     *
     * Callbacks may change this property to override the interceptor's decision. Overriding it to
     * `true` when `HttpEngine` is available forces execution through `HttpEngine` even if an
     * unsupported OkHttp feature is configured (at the caller's own risk). However, setting it to
     * `true` when `HttpEngine` is not available on the device causes
     * [HttpEngineInterceptor.intercept] to throw [UnsupportedOperationException].
     */
    var useHttpEngine: Boolean = useHttpEngine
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
    return RedirectHandler.execute(chain) { request ->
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
    val useHttpEngineByDefault =
      httpEngineAvailable && isCallSupported(chain, getDefaultProxySelector)
    val interception = Interception(chain, useHttpEngineByDefault)
    onIntercept(interception)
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
    internal var onIntercept: (Interception) -> Unit = {}
      private set

    /**
     * Sets a callback to be called on every [okhttp3.Call] intercepted by the built
     * [HttpEngineInterceptor].
     *
     * This callback is called once per initial call — it is not called again on retries or
     * redirects. It runs synchronously on the thread executing [HttpEngineInterceptor.intercept]
     * and may be invoked concurrently from multiple threads when calls are executed concurrently.
     *
     * If `HttpEngine` is not available on the device, or if the call uses an unsupported OkHttp
     * feature, the callback is still invoked with [Interception.useHttpEngine] initially set to
     * `false`.
     *
     * Calling this method multiple times replaces any previously registered callback. Calling the
     * zero-argument [setOnIntercept] overload resets the callback to a no-op.
     *
     * Exceptions thrown from the callback are propagated from [HttpEngineInterceptor.intercept].
     *
     * @param onIntercept callback invoked before executing each intercepted call
     * @return this builder for chaining
     */
    fun setOnIntercept(onIntercept: (Interception) -> Unit): Builder = apply {
      this.onIntercept = onIntercept
    }

    /**
     * Clears any previously registered callback, resetting it to a no-op.
     *
     * @return this builder for chaining
     */
    // Use an explicit overload rather than a default parameter so Kotlin callers invoke a regular
    // public method instead of a synthetic `$default` helper that ProGuard/R8 keeplists may omit.
    fun setOnIntercept(): Builder = setOnIntercept {}

    /** Builds the interceptor. The same builder can be used to build multiple interceptors. */
    fun build(): HttpEngineInterceptor = HttpEngineInterceptor(this)
  }
}

private class DefaultOkHttpClientValues(
  val hostnameVerifier: HostnameVerifier,
  val connectTimeoutMillis: Int,
  val socketFactory: SocketFactory,
)

private val defaultOkHttpClientValues: DefaultOkHttpClientValues by lazy {
  // Pass Proxy.NO_PROXY and ConnectionSpec.CLEARTEXT so building this reference client avoids
  // calling ProxySelector.getDefault() (which may change at runtime or throw SecurityException)
  // and avoids initializing the platform TLS stack (which triggers StrictMode slow-call notices
  // on Android).
  val defaultClient =
    OkHttpClient.Builder()
      .proxy(Proxy.NO_PROXY)
      .connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
      .build()
  DefaultOkHttpClientValues(
    hostnameVerifier = defaultClient.hostnameVerifier,
    connectTimeoutMillis = defaultClient.connectTimeoutMillis,
    socketFactory = defaultClient.socketFactory,
  )
}

/**
 * Returns `true` if the current [HttpEngineInterceptor] implementation supports executing [chain]
 * via `HttpEngine`, or `false` if the call uses an unsupported feature and should fall back to
 * standard OkHttp.
 */
private fun isCallSupported(
  chain: Interceptor.Chain,
  getDefaultProxySelector: () -> ProxySelector?,
): Boolean {
  val request = chain.request()
  val defaults = defaultOkHttpClientValues

  // Application interceptors: upstream interceptors have already executed before us.
  // TODO: Detect and fall back if any application interceptors are configured after
  // HttpEngineInterceptor once OkHttp exposes the interceptor list on Interceptor.Chain
  // (https://github.com/square/okhttp/issues/9531).

  // Custom DNS: not supported by HttpEngine.
  if (chain.dns !== Dns.SYSTEM) {
    return false
  }

  // Custom SocketFactory: not supported by HttpEngine.
  if (chain.socketFactory !== defaults.socketFactory) {
    return false
  }

  // SSL SocketFactory / TrustManager (and cleartext-only connection specs):
  // If TLS has been disabled (e.g. ConnectionSpec.CLEARTEXT only) or cleared via
  // chain.withSslSocketFactory(null, null), fall back so OkHttp enforces the restriction.
  if (chain.sslSocketFactoryOrNull == null || chain.x509TrustManagerOrNull == null) {
    return false
  }
  // TODO: Detect and fall back (or support) custom non-null SSLSocketFactory / X509TrustManager
  // once OkHttp makes it possible to distinguish them from the default platform instances
  // (https://github.com/square/okhttp/issues/9744).

  // SSL HostnameVerifier: not yet supported.
  // TODO: Remove this fallback once custom HostnameVerifier support is implemented.
  if (chain.hostnameVerifier !== defaults.hostnameVerifier) {
    return false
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
    return false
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
    return false
  }

  // Connect timeout: not yet implemented.
  // TODO: Remove this fallback once connectTimeout is implemented. Note that OkHttp does not
  // distinguish leaving connectTimeout unset from explicitly setting it to the default (10s).
  if (chain.connectTimeoutMillis() != defaults.connectTimeoutMillis) {
    return false
  }

  // Read / write timeouts: partially supported via RequestRunner and RequestBodyWriter.

  // Request authentication: not supported (HttpEngineInterceptor does not handle 401 challenges).
  // TODO: revisit - we may need to at least partially support this for e.g. OAuth workflows.
  if (chain.authenticator !== Authenticator.NONE) {
    return false
  }

  // Redirects (followRedirects / followSslRedirects): supported via RedirectHandler.

  // Retries: retryOnConnectionFailure defaults to true and HttpEngine handles some connection
  // retries internally without exposing a way to disable them. Fall back when explicitly disabled.
  // TODO: Remove or adjust once OkHttp-compatible retry logic (e.g. 408 / 503 retries) is
  // implemented; with retryOnConnectionFailure == true (the default), we cannot distinguish callers
  // that rely on OkHttp's retry behavior from default clients.
  if (!chain.retryOnConnectionFailure) {
    return false
  }

  // Auto-added headers / cookies (cookieJar): supported via CookieHandler and
  // RequestResponseConverter.

  // Custom compression options: HttpEngine overrides any user-supplied Accept-Encoding header and
  // transparently decodes encodings it supports, so fall back when Accept-Encoding is explicitly
  // set on the request.
  if (request.header("Accept-Encoding") != null) {
    return false
  }

  // Caching: not yet implemented. Also handle Cache-Control: only-if-cached, where standard OkHttp
  // returns a synthetic 504 response without hitting the network even when cache is null.
  // TODO: Remove this fallback once caching is implemented.
  if (chain.cache != null || request.cacheControl.onlyIfCached) {
    return false
  }

  // Network interceptors (including Android Studio Network Inspector):
  // TODO: Detect and fall back (or run them) once OkHttp exposes networkInterceptors on
  // Interceptor.Chain (https://github.com/square/okhttp/issues/9531).

  // Custom proxies: not yet implemented. Checking proxy != null also catches Proxy.NO_PROXY, which
  // bypasses the system proxy (whereas HttpEngine uses the system proxy by default).
  // TODO: Implement proxy support via HttpEngine.Builder.setProxyOptions where possible.
  if (chain.proxy != null) {
    return false
  }
  val defaultProxySelector =
    try {
      getDefaultProxySelector()
    } catch (_: SecurityException) {
      null
    }
  // TODO: It is not possible to detect whether ProxySelector.setDefault(...) was called globally
  // with a custom selector before the OkHttpClient was built, because ProxySelector exposes no API
  // to distinguish the platform default from a custom global default.
  if (chain.proxySelector !== defaultProxySelector) {
    return false
  }
  if (chain.proxyAuthenticator !== Authenticator.NONE) {
    return false
  }

  // Event listeners: intentionally do NOT fall back when an EventListener is installed. Even
  // though intermediate network events are not emitted, falling back unconditionally would also
  // trigger on listeners that only observe top-level/cancellation events (including our own
  // internal cancellation listener on upstream interceptor retries) and OkHttp does not expose
  // which callbacks a listener overrides.
  // TODO: Emit additional EventListener stages where possible.

  // WebSocket: OkHttp bypasses application interceptors for newWebSocket() calls, so WebSockets
  // already fall back to standard OkHttp automatically.

  // Duplex request bodies (bidirectional streaming): not supported via UrlRequest.
  if (request.body?.isDuplex() == true) {
    return false
  }

  // HTTP/2 pings (pingIntervalMillis):
  // TODO: Detect non-zero pingIntervalMillis once OkHttp exposes it on Interceptor.Chain.

  // Fast fallback (Happy Eyeballs):
  // TODO: Detect non-default fastFallback once OkHttp exposes it on Interceptor.Chain.

  return true
}
