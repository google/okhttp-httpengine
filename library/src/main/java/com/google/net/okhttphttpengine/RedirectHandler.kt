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

import java.io.Closeable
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
 * Handles HTTP redirects by inspecting responses and issuing follow-up requests as necessary.
 *
 * Logic is designed to emulate OkHttp's - see OkHttp's internal RetryAndFollowUpInterceptor.
 *
 * Note that HttpEngine does not provide redirect bodies; we will throw if the user attempts to read
 * one (see RedirectBodySource in RequestRunner). One exception is HTTP status code 300, which
 * HttpEngine does not treat as a redirect but we do (for consistency with OkHttp); in this case,
 * the redirect body is available if the redirect is not followed (followed redirect bodies are
 * always closed and stripped from `priorResponse`).
 */
internal object RedirectHandler {
  private const val HTTP_MULT_CHOICE = 300
  private const val HTTP_MOVED_PERM = 301
  private const val HTTP_MOVED_TEMP = 302
  private const val HTTP_SEE_OTHER = 303
  private const val HTTP_TEMP_REDIRECT = 307
  private const val HTTP_PERM_REDIRECT = 308

  private val REDIRECT_STATUS_CODES =
    intArrayOf(
      HTTP_PERM_REDIRECT,
      HTTP_TEMP_REDIRECT,
      HTTP_MULT_CHOICE,
      HTTP_MOVED_PERM,
      HTTP_MOVED_TEMP,
      HTTP_SEE_OTHER,
    )

  private const val MAX_FOLLOW_UPS = 20

  @Throws(IOException::class)
  fun execute(chain: Interceptor.Chain, proceed: (Request) -> Response): Response {
    var request = chain.request()
    val call = chain.call()
    var followUpCount = 0
    var priorResponse: Response? = null
    while (true) {
      var response = proceed(request)
      if (priorResponse != null) {
        response = response.newBuilder().priorResponse(priorResponse.stripBody()).build()
      }

      val followUp = followUpRequest(response, chain)
      if (followUp == null) {
        chain.eventListener.followUpDecision(call, response, null)
        return response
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

  private fun followUpRequest(response: Response, chain: Interceptor.Chain): Request? {
    if (!chain.followRedirects || response.code !in REDIRECT_STATUS_CODES) return null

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
    } else if (response.request.body?.isOneShot() == true) {
      return null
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

  /** Closes this, ignoring any checked exceptions. */
  private fun Closeable.closeQuietly() {
    try {
      close()
    } catch (rethrown: RuntimeException) {
      throw rethrown
    } catch (_: Exception) {}
  }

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
