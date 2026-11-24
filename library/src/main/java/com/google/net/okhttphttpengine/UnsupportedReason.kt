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
 * A reason why [HttpEngineInterceptor] does not support executing an intercepted [okhttp3.Call] via
 * `HttpEngine` and defaults to falling back to standard OkHttp.
 *
 * This class is intentionally not `sealed` so that new subclasses can be added in future library
 * versions without breaking source or binary compatibility for existing callers. Callers matching
 * on subtypes **must** handle unknown future types (e.g. an `else` branch in Kotlin `when`
 * expressions or a `default` branch in Java `switch` statements), and should use type checks (`is`
 * in Kotlin, `instanceof` in Java) rather than exact class equality (`::class == ...`).
 *
 * Future versions of this library may also deprecate existing subclasses if the underlying feature
 * becomes supported, in which case those subclasses will no longer be produced.
 */
abstract class UnsupportedReason private constructor(private val name: String) {
  override fun equals(other: Any?): Boolean =
    this === other || (other != null && javaClass == other.javaClass)

  override fun hashCode(): Int = javaClass.hashCode()

  override fun toString(): String = name

  /**
   * Android's platform `android.net.http.HttpEngine` API is not available on this device (for
   * example, on Android versions prior to API level 34 without S extension version 7).
   *
   * Unlike other reasons, this cannot be overridden: setting
   * [HttpEngineInterceptor.Interception.useHttpEngine] to `true` when this reason is present causes
   * [HttpEngineInterceptor.intercept] to throw [UnsupportedOperationException].
   */
  class HttpEngineUnavailable internal constructor() : UnsupportedReason("HttpEngineUnavailable")

  /** A custom [okhttp3.Dns] implementation (other than [okhttp3.Dns.SYSTEM]) is configured. */
  class CustomDns internal constructor() : UnsupportedReason("CustomDns")

  /** A custom [javax.net.SocketFactory] (other than the default platform factory) is configured. */
  class CustomSocketFactory internal constructor() : UnsupportedReason("CustomSocketFactory")

  /**
   * TLS is disabled or cleared on the call (`sslSocketFactoryOrNull == null` or
   * `x509TrustManagerOrNull == null`), for example via cleartext-only [okhttp3.ConnectionSpec]s or
   * [okhttp3.Interceptor.Chain.withSslSocketFactory].
   */
  class TlsDisabled internal constructor() : UnsupportedReason("TlsDisabled")

  /** A custom [javax.net.ssl.HostnameVerifier] is configured. */
  class CustomHostnameVerifier internal constructor() : UnsupportedReason("CustomHostnameVerifier")

  /** One or more certificate pins are configured on [okhttp3.CertificatePinner]. */
  class CertificatePinning internal constructor() : UnsupportedReason("CertificatePinning")

  /** A call timeout or deadline is configured on [okhttp3.Call.timeout]. */
  class CallTimeout internal constructor() : UnsupportedReason("CallTimeout")

  /** A non-default connect timeout is configured on the call. */
  class CustomConnectTimeout internal constructor() : UnsupportedReason("CustomConnectTimeout")

  /**
   * A custom [okhttp3.Authenticator] (other than [okhttp3.Authenticator.NONE]) is configured for
   * server authentication challenges.
   */
  class CustomAuthenticator internal constructor() : UnsupportedReason("CustomAuthenticator")

  /** Automatic retries on connection failure are disabled (`retryOnConnectionFailure == false`). */
  class RetryOnConnectionFailureDisabled internal constructor() :
    UnsupportedReason("RetryOnConnectionFailureDisabled")

  /** The request explicitly specifies an `Accept-Encoding` header. */
  class ExplicitAcceptEncodingHeader internal constructor() :
    UnsupportedReason("ExplicitAcceptEncodingHeader")

  /** An HTTP response [okhttp3.Cache] is configured on the client or chain. */
  class CacheConfigured internal constructor() : UnsupportedReason("CacheConfigured")

  /** The request includes the `Cache-Control: only-if-cached` directive. */
  class OnlyIfCachedRequest internal constructor() : UnsupportedReason("OnlyIfCachedRequest")

  /** An explicit [java.net.Proxy] (including [java.net.Proxy.NO_PROXY]) is configured. */
  class ExplicitProxy internal constructor() : UnsupportedReason("ExplicitProxy")

  /**
   * A custom [java.net.ProxySelector] (other than [java.net.ProxySelector.getDefault]) is
   * configured, or the default selector could not be determined.
   */
  class CustomProxySelector internal constructor() : UnsupportedReason("CustomProxySelector")

  /**
   * A custom proxy [okhttp3.Authenticator] (other than [okhttp3.Authenticator.NONE]) is configured.
   */
  class CustomProxyAuthenticator internal constructor() :
    UnsupportedReason("CustomProxyAuthenticator")

  /** The request has a duplex (bidirectional streaming) [okhttp3.RequestBody]. */
  class DuplexRequestBody internal constructor() : UnsupportedReason("DuplexRequestBody")
}
