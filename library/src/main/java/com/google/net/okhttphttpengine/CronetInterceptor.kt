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
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.Response

/**
 * An OkHttp interceptor that redirects HTTP traffic to use Cronet instead of using the OkHttp
 * network stack.
 *
 * The interceptor should be used as the last application interceptor to ensure that all other
 * interceptors are visited before sending the request on wire and after a response is returned.
 *
 * The interceptor is a plug-and-play replacement for the OkHttp stack for the most part, however,
 * there are some caveats to keep in mind:
 * 1. The entirety of OkHttp core is bypassed. This includes caching configuration and network
 *    interceptors.
 * 2. Some response fields are not being populated due to mismatches between Cronet's and OkHttp's
 *    architecture.
 */
class CronetInterceptor private constructor(private val converter: RequestResponseConverter) :
  Interceptor {

  @Throws(IOException::class)
  override fun intercept(chain: Interceptor.Chain): Response =
    RedirectHandler.execute(chain) { request ->
      CookieHandler.execute(request, chain.cookieJar) { requestWithCookies ->
        val call = chain.call()
        if (call.isCanceled()) {
          throw IOException("Canceled")
        }

        val requestAndOkHttpResponse =
          converter.convert(
            requestWithCookies,
            chain.readTimeoutMillis(),
            chain.writeTimeoutMillis(),
          )

        val urlRequest = requestAndOkHttpResponse.request
        if (call.isCanceled()) {
          throw IOException("Canceled")
        }
        // Register the cancellation listener only after starting the request because
        // UrlRequest.start() must not be called if cancel() has already been called. Then re-check
        // isCanceled() afterwards so a cancellation racing with start()/addEventListener() is not
        // missed. Note calling UrlRequest.cancel() multiple times is always safe - subsequent calls
        // are no-ops.
        urlRequest.start()
        // Performance optimization opportunity: this code runs on every redirect, which may
        // result in an accumulation of "dead" event listeners as everything is happening on the
        // same `Call`. This is likely benign as the objects involved are lightweight and there is
        // a hard limit on the number of redirects.
        call.addEventListener(
          object : EventListener() {
            override fun canceled(call: Call) {
              urlRequest.cancel()
            }
          }
        )
        if (call.isCanceled()) {
          urlRequest.cancel()
        }
        requestAndOkHttpResponse.getResponse()
      }
    }

  /** A builder for [CronetInterceptor]. */
  class Builder internal constructor(private val cronetEngine: HttpEngine) {
    /** Builds the interceptor. The same builder can be used to build multiple interceptors. */
    fun build(): CronetInterceptor = CronetInterceptor(RequestResponseConverter(cronetEngine))
  }

  companion object {
    /** Creates a [CronetInterceptor] builder. */
    fun newBuilder(cronetEngine: HttpEngine): Builder = Builder(cronetEngine)
  }
}
