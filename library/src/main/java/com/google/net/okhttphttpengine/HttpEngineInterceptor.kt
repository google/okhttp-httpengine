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
import okhttp3.Interceptor
import okhttp3.Response

/**
 * An OkHttp interceptor that redirects HTTP traffic to use HttpEngine instead of using the OkHttp
 * network stack.
 *
 * The interceptor should be used as the last application interceptor to ensure that all other
 * interceptors are visited before sending the request on wire and after a response is returned.
 *
 * If Android's platform `android.net.http.HttpEngine` API is not available on the device (for
 * example, on Android versions before API level 34 without S extension version 7), this interceptor
 * acts as a no-op and transparently falls back to the standard OkHttp stack.
 *
 * Use [Builder.setOnIntercept] to observe or override whether HttpEngine is used on a per-call
 * basis via [Interception].
 *
 * When HttpEngine is used, the interceptor is a plug-and-play replacement for the OkHttp stack for
 * the most part, however, there are some caveats to keep in mind:
 * 1. The entirety of OkHttp core is bypassed. This includes caching configuration and network
 *    interceptors.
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
     * The initial value is `false` if HttpEngine cannot be used (for example, if Android's platform
     * `android.net.http.HttpEngine` API is not available on this device), and `true` otherwise.
     * Callbacks may change this property to override the interceptor's decision; however, setting
     * it to `true` when `HttpEngine` is not available on the device causes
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
  ): Boolean {
    val interception = Interception(chain, httpEngineAvailable)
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
     * If `HttpEngine` is not available on the device, the callback is still invoked with
     * [Interception.useHttpEngine] initially set to `false`.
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
