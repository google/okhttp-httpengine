/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.net.okhttphttpengine

/**
 * A reason why [HttpEngineInterceptor] does not support executing an intercepted
 * [Call][okhttp3.Call] via [HttpEngine][android.net.http.HttpEngine] and defaults to falling back
 * to standard OkHttp.
 *
 * This class is intentionally not `sealed` so that new subclasses can be added in future library
 * versions without breaking source or binary compatibility for existing callers. Callers matching
 * on subtypes **must** handle unknown future types (for example, an `else` branch in Kotlin `when`
 * expressions or a `default` branch in Java `switch` statements), and should use type checks (`is`
 * in Kotlin, `instanceof` in Java) rather than exact class equality (`::class == ...` in Kotlin or
 * `getClass() == ...` in Java).
 *
 * Future versions of this library may also deprecate existing subclasses if the underlying feature
 * becomes supported, in which case those subclasses will no longer be produced.
 */
abstract class UnsupportedReason private constructor(private val name: String) {
  /**
   * Returns `true` if `other` is an [UnsupportedReason] of the same runtime class as this instance.
   *
   * Future library versions or future subclasses may also consider additional properties when
   * determining equality.
   */
  override fun equals(other: Any?): Boolean =
    this === other || (other != null && javaClass == other.javaClass)

  /**
   * Returns a hash code consistent with [equals], currently based on this instance's runtime class.
   *
   * Future library versions or future subclasses may also incorporate additional properties.
   */
  override fun hashCode(): Int = javaClass.hashCode()

  /**
   * Returns a human-readable diagnostic name for this reason, intended for logging and debugging.
   *
   * The exact format and value are not guaranteed as a stable API contract and may change in future
   * versions. Use runtime type checks (`is` in Kotlin, `instanceof` in Java) rather than comparing
   * or parsing `toString()` output.
   */
  override fun toString(): String = name

  /**
   * Android's platform [HttpEngine][android.net.http.HttpEngine] API is not available on this
   * device.
   *
   * HttpEngine requires Android 14 (API level 34) or higher, or Android 12-13 (API levels 31-33)
   * with S extension version 7 or higher.
   *
   * Unlike other reasons, this cannot be overridden: setting
   * [HttpEngineInterceptor.Interception.useHttpEngine] to `true` when this reason is present causes
   * [HttpEngineInterceptor.intercept] to throw
   * [UnsupportedOperationException][java.lang.UnsupportedOperationException].
   */
  class HttpEngineUnavailable internal constructor() : UnsupportedReason("HttpEngineUnavailable")

  /**
   * A custom [Dns][okhttp3.Dns] implementation (other than [Dns.SYSTEM][okhttp3.Dns.SYSTEM]) is
   * configured on the client or chain.
   *
   * [HttpEngine][android.net.http.HttpEngine] uses the platform DNS resolver and does not support
   * custom OkHttp [Dns][okhttp3.Dns] implementations.
   */
  class CustomDns internal constructor() : UnsupportedReason("CustomDns")

  /**
   * A custom [SocketFactory][javax.net.SocketFactory] (other than the default platform factory) is
   * configured on the client or chain.
   *
   * [HttpEngine][android.net.http.HttpEngine] manages its own native network stack and sockets and
   * does not support custom [SocketFactory][javax.net.SocketFactory] implementations.
   */
  class CustomSocketFactory internal constructor() : UnsupportedReason("CustomSocketFactory")

  /**
   * TLS is disabled or cleared on the client or chain.
   *
   * This triggers when the [Interceptor.Chain][okhttp3.Interceptor.Chain] has a `null`
   * [SSLSocketFactory][javax.net.ssl.SSLSocketFactory] or
   * [X509TrustManager][javax.net.ssl.X509TrustManager] (`sslSocketFactoryOrNull` /
   * `getSslSocketFactoryOrNull()` or `x509TrustManagerOrNull` / `getX509TrustManagerOrNull()`), for
   * example when configured with cleartext-only [ConnectionSpec][okhttp3.ConnectionSpec]s (such as
   * [ConnectionSpec.CLEARTEXT][okhttp3.ConnectionSpec.CLEARTEXT]) or via
   * [Interceptor.Chain.withSslSocketFactory][okhttp3.Interceptor.Chain.withSslSocketFactory].
   * [HttpEngine][android.net.http.HttpEngine] does not support disabling TLS per client, so the
   * interceptor falls back to standard OkHttp to enforce the restriction.
   *
   * Note that custom non-null [SSLSocketFactory][javax.net.ssl.SSLSocketFactory] or
   * [X509TrustManager][javax.net.ssl.X509TrustManager] instances and custom TLS
   * [ConnectionSpec][okhttp3.ConnectionSpec] configurations (such as
   * [ConnectionSpec.RESTRICTED_TLS][okhttp3.ConnectionSpec.RESTRICTED_TLS] or disabling cleartext
   * traffic) cannot currently be detected and do not trigger this reason.
   */
  class TlsDisabled internal constructor() : UnsupportedReason("TlsDisabled")

  /**
   * A custom [HostnameVerifier][javax.net.ssl.HostnameVerifier] (other than OkHttp's default
   * verifier) is configured on the client or chain.
   *
   * [HttpEngine][android.net.http.HttpEngine] performs its own TLS hostname verification; custom
   * [HostnameVerifier][javax.net.ssl.HostnameVerifier] implementations are not currently supported.
   */
  class CustomHostnameVerifier internal constructor() : UnsupportedReason("CustomHostnameVerifier")

  /**
   * One or more certificate pins are configured on [CertificatePinner][okhttp3.CertificatePinner].
   *
   * OkHttp certificate pinning is not currently applied to
   * [HttpEngine][android.net.http.HttpEngine] connections, so the interceptor falls back to
   * standard OkHttp whenever *any* pin is present on the configured
   * [CertificatePinner][okhttp3.CertificatePinner], even if the pin is for a host other than the
   * initial request URL (intentionally, so that redirects to a pinned host cannot bypass
   * certificate pinning).
   */
  class CertificatePinning internal constructor() : UnsupportedReason("CertificatePinning")

  /**
   * A call timeout or deadline is configured via
   * [OkHttpClient.Builder.callTimeout][okhttp3.OkHttpClient.Builder.callTimeout] or
   * [Call.timeout][okhttp3.Call.timeout].
   *
   * Because [HttpEngineInterceptor] short-circuits OkHttp's core exchange, OkHttp stops enforcing
   * the call timeout once response headers are returned and does not enforce it while reading the
   * response body. The interceptor therefore falls back to standard OkHttp when a non-zero call
   * timeout or deadline is active.
   */
  class CallTimeout internal constructor() : UnsupportedReason("CallTimeout")

  /**
   * A non-default connect timeout is configured on the client or chain.
   *
   * Connect timeouts are not currently enforced by this [HttpEngine][android.net.http.HttpEngine]
   * transport. OkHttp's default connect timeout is 10 seconds; any other value (including `0`,
   * which disables the connect timeout) configured via
   * [OkHttpClient.Builder.connectTimeout][okhttp3.OkHttpClient.Builder.connectTimeout] or
   * [Interceptor.Chain.withConnectTimeout][okhttp3.Interceptor.Chain.withConnectTimeout] triggers
   * this reason. Note that explicitly setting the connect timeout to 10 seconds cannot be
   * distinguished from leaving it unset and does not trigger this reason.
   */
  class CustomConnectTimeout internal constructor() : UnsupportedReason("CustomConnectTimeout")

  /**
   * Automatic retries on connection failure are disabled on the client or chain (via
   * [OkHttpClient.Builder.retryOnConnectionFailure][okhttp3.OkHttpClient.Builder.retryOnConnectionFailure]
   * or
   * [Interceptor.Chain.withRetryOnConnectionFailure][okhttp3.Interceptor.Chain.withRetryOnConnectionFailure]
   * set to `false`).
   *
   * [HttpEngine][android.net.http.HttpEngine] performs some internal connection retries that cannot
   * be disabled, so the interceptor falls back to standard OkHttp when automatic retries are
   * disabled.
   */
  class RetryOnConnectionFailureDisabled internal constructor() :
    UnsupportedReason("RetryOnConnectionFailureDisabled")

  /**
   * The request explicitly specifies an `Accept-Encoding` header.
   *
   * [HttpEngine][android.net.http.HttpEngine] overrides any caller-supplied `Accept-Encoding`
   * header and transparently decodes supported compression encodings, so the interceptor falls back
   * to standard OkHttp when the request explicitly sets `Accept-Encoding`.
   */
  class ExplicitAcceptEncodingHeader internal constructor() :
    UnsupportedReason("ExplicitAcceptEncodingHeader")

  /**
   * An HTTP response [Cache][okhttp3.Cache] is configured on the client or chain.
   *
   * OkHttp HTTP caching is not currently supported by this
   * [HttpEngine][android.net.http.HttpEngine] transport. This reason triggers whenever a non-null
   * [Cache][okhttp3.Cache] is configured, even for requests that are not cacheable (such as `POST`
   * requests or requests with `Cache-Control: no-store`).
   */
  class CacheConfigured internal constructor() : UnsupportedReason("CacheConfigured")

  /**
   * The request includes the `Cache-Control: only-if-cached` directive.
   *
   * Because HTTP caching is not currently supported by this
   * [HttpEngine][android.net.http.HttpEngine] transport, the interceptor falls back to standard
   * OkHttp. This triggers even when no [Cache][okhttp3.Cache] is configured, because standard
   * OkHttp returns a synthetic HTTP 504 response without hitting the network instead of sending the
   * request over the wire.
   */
  class OnlyIfCachedRequest internal constructor() : UnsupportedReason("OnlyIfCachedRequest")

  /**
   * An explicit [Proxy][java.net.Proxy] (including [Proxy.NO_PROXY][java.net.Proxy.NO_PROXY]) is
   * configured on the client or chain.
   *
   * [HttpEngine][android.net.http.HttpEngine] uses the system proxy configuration by default and
   * does not currently apply OkHttp's per-client or per-chain [Proxy][java.net.Proxy] setting
   * (including bypassing the system proxy via [Proxy.NO_PROXY][java.net.Proxy.NO_PROXY]).
   */
  class ExplicitProxy internal constructor() : UnsupportedReason("ExplicitProxy")

  /**
   * A custom [ProxySelector][java.net.ProxySelector] (other than
   * [ProxySelector.getDefault][java.net.ProxySelector.getDefault]) is configured on the client or
   * chain, or the default selector could not be determined (for example, if
   * [ProxySelector.getDefault][java.net.ProxySelector.getDefault] returns `null` or throws
   * [SecurityException][java.lang.SecurityException]).
   *
   * [HttpEngine][android.net.http.HttpEngine] uses the system proxy configuration and does not
   * support custom [ProxySelector][java.net.ProxySelector] implementations.
   *
   * Note that a global [ProxySelector.setDefault][java.net.ProxySelector.setDefault] override
   * installed *before* building an [OkHttpClient][okhttp3.OkHttpClient] cannot be detected (because
   * [ProxySelector][java.net.ProxySelector] does not distinguish a custom global default from the
   * platform default), whereas changing the global default via
   * [ProxySelector.setDefault][java.net.ProxySelector.setDefault] *after* building a default
   * [OkHttpClient][okhttp3.OkHttpClient] causes calls on that client to trigger this reason.
   * Configuring only an explicit [Proxy][java.net.Proxy] via
   * [OkHttpClient.Builder.proxy][okhttp3.OkHttpClient.Builder.proxy] reports [ExplicitProxy]
   * without a duplicate [CustomProxySelector].
   */
  class CustomProxySelector internal constructor() : UnsupportedReason("CustomProxySelector")

  /**
   * A custom proxy [Authenticator][okhttp3.Authenticator] (other than
   * [Authenticator.NONE][okhttp3.Authenticator.NONE]) is configured on the client or chain.
   *
   * Proxy authentication (`407 Proxy Authentication Required`) is not supported by this
   * [HttpEngine][android.net.http.HttpEngine] transport.
   */
  class CustomProxyAuthenticator internal constructor() :
    UnsupportedReason("CustomProxyAuthenticator")

  /**
   * The request has a duplex (bidirectional streaming) [RequestBody][okhttp3.RequestBody]
   * ([RequestBody.isDuplex][okhttp3.RequestBody.isDuplex] returns `true`).
   *
   * Bidirectional streaming is not supported via [HttpEngine][android.net.http.HttpEngine]'s
   * [UrlRequest][android.net.http.UrlRequest] API.
   */
  class DuplexRequestBody internal constructor() : UnsupportedReason("DuplexRequestBody")
}
