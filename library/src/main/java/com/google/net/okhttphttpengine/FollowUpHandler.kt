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
import java.net.ProtocolException
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer

/**
 * Handles HTTP follow-up requests (redirects and `401 Unauthorized` authentication challenges) by
 * inspecting responses and issuing follow-up requests as necessary.
 *
 * Logic is designed to emulate OkHttp's — see OkHttp's internal `RetryAndFollowUpInterceptor`.
 *
 * Known caveats compared to standard OkHttp:
 * - `Authenticator.authenticate` is always invoked with `route = null`, because `HttpEngine` does
 *   not expose route or destination IP information.
 * - `HttpEngine` does not guarantee that the authenticated follow-up request will be sent to the
 *   same destination IP address as the original request.
 * - `407 Proxy Authentication Required` responses are returned as-is rather than invoking
 *   `proxyAuthenticator` or throwing `ProtocolException`, because `HttpEngine` does not expose
 *   whether a system proxy was used (calls with a custom proxy or `proxyAuthenticator` fall back to
 *   standard OkHttp in [HttpEngineInterceptor]).
 * - `HttpEngine` does not provide redirect bodies; reading one throws (see `RedirectBodySource` in
 *   [RequestRunner]). One exception is HTTP status code 300, which `HttpEngine` does not treat as a
 *   redirect but we do (for consistency with OkHttp); in this case, the redirect body is available
 *   if the redirect is not followed (followed redirect bodies are always closed and stripped from
 *   `priorResponse`).
 */
internal object FollowUpHandler {
  private const val HTTP_MULT_CHOICE = 300
  private const val HTTP_MOVED_PERM = 301
  private const val HTTP_MOVED_TEMP = 302
  private const val HTTP_SEE_OTHER = 303
  private const val HTTP_TEMP_REDIRECT = 307
  private const val HTTP_PERM_REDIRECT = 308
  private const val HTTP_UNAUTHORIZED = 401

  private const val MAX_FOLLOW_UPS = 20

  @Throws(IOException::class)
  fun execute(
    chain: Interceptor.Chain,
    callTimeout: CallTimeout,
    proceed: (Request) -> Response,
  ): Response {
    var request = chain.request()
    val call = chain.call()
    var followUpCount = 0
    var priorResponse: Response? = null
    while (true) {
      callTimeout.checkNotExpired()
      // Match OkHttp's RetryAndFollowUpInterceptor: abort before invoking proceed() (and
      // CookieHandler) if the call was canceled initially or during Authenticator.authenticate().
      if (call.isCanceled()) {
        throw IOException("Canceled")
      }

      var response = proceed(request)
      if (priorResponse != null) {
        response = response.newBuilder().priorResponse(priorResponse.stripBody()).build()
      }

      val followUp =
        response.body.closeQuietlyOnThrow {
          // Abort before follow-up inspection (e.g. Authenticator.authenticate()) if callTimeout
          // already expired as response headers arrived or during CookieHandler; throwing here
          // closes response.body and avoids RealCall surfacing IOException("Canceled") if
          // HttpEngineBodySource's watcher already canceled the call.
          callTimeout.checkNotExpired()
          val nextRequest = followUpRequest(response, chain)
          // Re-check unconditionally after followUpRequest() in case callTimeout elapsed during
          // Authenticator.authenticate(): closes response.body and avoids returning an expired
          // response, emitting a spurious followUpDecision, or throwing ProtocolException on
          // MAX_FOLLOW_UPS + 1.
          callTimeout.checkNotExpired()
          // Check isOneShot() on the returned followUp (matching OkHttp's
          // RetryAndFollowUpInterceptor) so both 307/308 redirects and 401 retries are covered,
          // while still allowing an Authenticator to replace a one-shot body with a repeatable one.
          if (nextRequest == null || nextRequest.body?.isOneShot() == true) {
            chain.eventListener.followUpDecision(call, response, null)
            return response
          }
          nextRequest
        }

      response.body.closeQuietly()

      if (++followUpCount > MAX_FOLLOW_UPS) {
        chain.eventListener.followUpDecision(call, response, null)
        throw ProtocolException("Too many follow-up requests: $followUpCount")
      }

      chain.eventListener.followUpDecision(call, response, followUp)
      request = followUp
      priorResponse = response
    }
  }

  @Throws(IOException::class)
  private fun followUpRequest(response: Response, chain: Interceptor.Chain): Request? =
    when (response.code) {
      // HTTP 407 (Proxy Authentication Required) is intentionally not handled here: calls with a
      // custom proxy or proxyAuthenticator fall back to standard OkHttp in HttpEngineInterceptor,
      // and HttpEngine does not expose whether a system proxy was used or any Route information.
      HTTP_UNAUTHORIZED -> chain.authenticator.authenticate(route = null, response = response)
      HTTP_PERM_REDIRECT,
      HTTP_TEMP_REDIRECT,
      HTTP_MULT_CHOICE,
      HTTP_MOVED_PERM,
      HTTP_MOVED_TEMP,
      HTTP_SEE_OTHER -> buildRedirectRequest(response, chain)
      else -> null
    }

  private fun buildRedirectRequest(response: Response, chain: Interceptor.Chain): Request? {
    if (!chain.followRedirects) return null

    val location = response.header("Location") ?: return null
    val url = response.request.url.resolve(location) ?: return null

    val sameScheme = url.scheme == response.request.url.scheme
    if (!sameScheme && !chain.followSslRedirects) return null

    val requestBuilder = response.request.newBuilder()
    if (redirectsToGet(response.request.method, response.code)) {
      requestBuilder.method("GET", null)
      requestBuilder.removeHeader("Transfer-Encoding")
      requestBuilder.removeHeader("Content-Length")
      requestBuilder.removeHeader("Content-Type")
    }

    if (!response.request.url.canReuseConnectionFor(url)) {
      requestBuilder.removeHeader("Authorization")
    }

    return requestBuilder.url(url).build()
  }

  private fun redirectsToGet(method: String, responseCode: Int): Boolean =
    when (method) {
      "GET",
      "HEAD",
      "PROPFIND" -> false
      "QUERY" -> responseCode == HTTP_SEE_OTHER
      else -> responseCode != HTTP_TEMP_REDIRECT && responseCode != HTTP_PERM_REDIRECT
    }

  private fun HttpUrl.canReuseConnectionFor(other: HttpUrl): Boolean =
    host == other.host && port == other.port && scheme == other.scheme

  private fun Response.stripBody(): Response =
    newBuilder().body(UnreadableResponseBody(body.contentType(), body.contentLength())).build()

  /**
   * Placeholder [ResponseBody] attached to stripped responses (such as [Response.priorResponse])
   * that preserves content metadata while rejecting attempts to read the body.
   */
  private class UnreadableResponseBody(
    private val mediaType: MediaType?,
    private val contentLength: Long,
  ) : ResponseBody(), Source {
    override fun contentType(): MediaType? = mediaType

    override fun contentLength(): Long = contentLength

    override fun source(): BufferedSource = buffer()

    override fun read(sink: Buffer, byteCount: Long): Long =
      throw IllegalStateException(
        """
        |Unreadable ResponseBody! These Response objects have bodies that are stripped:
        | * Response.cacheResponse
        | * Response.networkResponse
        | * Response.priorResponse
        | * EventSourceListener
        | * WebSocketListener
        |(It is safe to call contentType() and contentLength() on these response bodies.)
        """
          .trimMargin()
      )

    override fun timeout(): Timeout = Timeout.NONE

    override fun close() {}
  }
}
