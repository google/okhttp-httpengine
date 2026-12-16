/*
 * Copyright 2026 Google LLC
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

import java.io.IOException
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response

/**
 * Handles HTTP cookies by loading request cookies from and saving response cookies to a
 * [CookieJar].
 *
 * Logic is designed to emulate OkHttp's - see OkHttp's internal BridgeInterceptor and HttpHeaders.
 */
internal object CookieHandler {
  @Throws(IOException::class)
  fun execute(request: Request, cookieJar: CookieJar, proceed: (Request) -> Response): Response {
    val requestBuilder = request.newBuilder()
    val cookies = cookieJar.loadForRequest(request.url)
    if (cookies.isNotEmpty()) {
      requestBuilder.header("Cookie", cookieHeader(cookies))
    }

    val networkRequest = requestBuilder.build()
    val networkResponse = proceed(networkRequest)

    return networkResponse.body.closeQuietlyOnThrow {
      cookieJar.receiveHeaders(networkRequest.url, networkResponse.headers)

      // Clear out the Cookie header we added so that it does not appear on response.request or leak
      // to follow-up requests on redirects or authentication challenges (emulating
      // RetryAndFollowUpInterceptor).
      networkResponse.newBuilder().request(request).build()
    }
  }

  /** Returns a 'Cookie' HTTP request header with all cookies, like `a=b; c=d`. */
  private fun cookieHeader(cookies: List<Cookie>): String = buildString {
    cookies.forEachIndexed { index, cookie ->
      if (index > 0) append("; ")
      append(cookie.name).append('=').append(cookie.value)
    }
  }

  private fun CookieJar.receiveHeaders(url: HttpUrl, headers: Headers) {
    if (this === CookieJar.NO_COOKIES) return

    val cookies = Cookie.parseAll(url, headers)
    if (cookies.isEmpty()) return

    saveFromResponse(url, cookies)
  }
}
