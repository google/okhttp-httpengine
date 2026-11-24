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

import android.net.http.HttpEngine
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
 * The interceptor is a plug-and-play replacement for the OkHttp stack for the most part, however,
 * there are some caveats to keep in mind:
 * 1. The entirety of OkHttp core is bypassed. This includes caching configuration and network
 *    interceptors.
 * 2. Some response fields are not being populated due to mismatches between HttpEngine's and
 *    OkHttp's architecture.
 */
class HttpEngineInterceptor internal constructor(builder: Builder) : Interceptor {
  /** Creates an [HttpEngineInterceptor] with default options. */
  constructor() : this(Builder())

  @Throws(IOException::class)
  override fun intercept(chain: Interceptor.Chain): Response =
    RedirectHandler.execute(chain) { request ->
      CookieHandler.execute(request, chain.cookieJar) { requestWithCookies ->
        RequestResponseConverter(globalHttpEngine)
          .convert(
            requestWithCookies,
            chain.readTimeoutMillis(),
            chain.writeTimeoutMillis(),
            chain.call(),
          )
      }
    }

  /** A builder for [HttpEngineInterceptor]. */
  class Builder() {
    /** Builds the interceptor. The same builder can be used to build multiple interceptors. */
    fun build(): HttpEngineInterceptor = HttpEngineInterceptor(this)
  }

  private companion object {
    private val globalHttpEngine: HttpEngine by lazy {
      HttpEngine.Builder(Config.getContext()).build()
    }
  }
}
