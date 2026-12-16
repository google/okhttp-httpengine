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

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CookieHandlerTest {

  private val defaultRequest = Request.Builder().url("https://example.test/resource").build()

  @Test
  fun testExecute_saveFromResponseSucceeds_doesNotCloseResponseBody() {
    val savedCookies = mutableListOf<Cookie>()
    val cookieJar =
      object : CookieJar {
        override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
          savedCookies.addAll(cookies)
        }
      }
    val body = TrackingResponseBody("ok")

    val response =
      CookieHandler.execute(defaultRequest, cookieJar) { networkRequest ->
        responseWithCookie(networkRequest, body)
      }

    assertThat(savedCookies.map { it.name to it.value }).containsExactly("session" to "abc")
    assertThat(body.closeCount).isEqualTo(0)
    assertThat(response.body.string()).isEqualTo("ok")
    assertThat(body.closeCount).isEqualTo(1)
  }

  @Test
  fun testExecute_saveFromResponseThrows_closesResponseBodyAndRethrows() {
    val saveFailure = RuntimeException("cookie storage failed")
    val cookieJar = failingSaveCookieJar(saveFailure)
    val body = TrackingResponseBody("body")

    val thrown =
      assertThrows(RuntimeException::class.java) {
        CookieHandler.execute(defaultRequest, cookieJar) { networkRequest ->
          responseWithCookie(networkRequest, body)
        }
      }

    assertThat(thrown).isSameInstanceAs(saveFailure)
    assertThat(body.closeCount).isEqualTo(1)
    assertThat(thrown.suppressed).isEmpty()
  }

  @Test
  fun testExecute_saveFromResponseThrowsAndCloseThrowsRuntimeException_attachesSuppressed() {
    val saveFailure = RuntimeException("cookie storage failed")
    val closeFailure = IllegalStateException("close failed")
    val cookieJar = failingSaveCookieJar(saveFailure)
    val body = TrackingResponseBody("body", onClose = { throw closeFailure })

    val thrown =
      assertThrows(RuntimeException::class.java) {
        CookieHandler.execute(defaultRequest, cookieJar) { networkRequest ->
          responseWithCookie(networkRequest, body)
        }
      }

    assertThat(thrown).isSameInstanceAs(saveFailure)
    assertThat(body.closeCount).isEqualTo(1)
    assertThat(thrown.suppressed.toList()).containsExactly(closeFailure)
  }

  @Test
  fun testExecute_saveFromResponseThrowsAndCloseThrowsError_attachesSuppressed() {
    val saveFailure = RuntimeException("cookie storage failed")
    val closeError = AssertionError("close error")
    val cookieJar = failingSaveCookieJar(saveFailure)
    val body = TrackingResponseBody("body", onClose = { throw closeError })

    val thrown =
      assertThrows(RuntimeException::class.java) {
        CookieHandler.execute(defaultRequest, cookieJar) { networkRequest ->
          responseWithCookie(networkRequest, body)
        }
      }

    assertThat(thrown).isSameInstanceAs(saveFailure)
    assertThat(body.closeCount).isEqualTo(1)
    assertThat(thrown.suppressed.toList()).containsExactly(closeError)
  }

  @Test
  fun testExecute_saveFromResponseThrowsAndCloseThrowsCheckedException_ignoresCloseException() {
    val saveFailure = RuntimeException("cookie storage failed")
    val cookieJar = failingSaveCookieJar(saveFailure)
    val body = TrackingResponseBody("body", onClose = { throw IOException("close io error") })

    val thrown =
      assertThrows(RuntimeException::class.java) {
        CookieHandler.execute(defaultRequest, cookieJar) { networkRequest ->
          responseWithCookie(networkRequest, body)
        }
      }

    assertThat(thrown).isSameInstanceAs(saveFailure)
    assertThat(body.closeCount).isEqualTo(1)
    assertThat(thrown.suppressed).isEmpty()
  }

  private fun failingSaveCookieJar(failure: Throwable): CookieJar =
    object : CookieJar {
      override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()

      override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        throw failure
      }
    }

  private fun responseWithCookie(request: Request, body: ResponseBody): Response =
    Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(200)
      .message("OK")
      .header("Set-Cookie", "session=abc; Path=/")
      .body(body)
      .build()

  private class TrackingResponseBody(content: String, private val onClose: () -> Unit = {}) :
    ResponseBody() {
    var closeCount: Int = 0
      private set

    private val source: BufferedSource =
      object : ForwardingSource(Buffer().writeUtf8(content)) {
          override fun close() {
            closeCount++
            super.close()
            onClose()
          }
        }
        .buffer()

    override fun contentType(): MediaType = UTF_8_TEXT

    override fun contentLength(): Long = -1L

    override fun source(): BufferedSource = source

    override fun close() {
      // Delegate through source.close() without swallowing checked exceptions so tests can verify
      // CookieHandler's closeQuietly() behavior directly.
      source.close()
    }
  }

  companion object {
    private val UTF_8_TEXT = "text/plain; charset=UTF-8".toMediaType()
  }
}
