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

import android.net.http.HeaderBlock
import android.net.http.UrlResponseInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.nio.charset.StandardCharsets.UTF_8
import java.util.AbstractMap
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okio.Buffer
import okio.Source
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@RequiresHttpEngine("Directly uses android.net.http.UrlResponseInfo and HeaderBlock")
class ResponseConverterTest {

  @get:Rule val requiresHttpEngine = RequiresHttpEngineRule()

  @Test
  fun testAllFields_success() {
    val actualResponse =
      ResponseConverter.toResponse(
        GOOGLE_COM_REQUEST,
        GoogleComResponseInfo(),
        createGoogleComBodySource(),
      )

    assertThat(actualResponse.code).isEqualTo(200)
    assertThat(actualResponse.message).isEmpty()

    assertThat(actualResponse.protocol).isEqualTo(Protocol.HTTP_2)

    assertThat(actualResponse.cacheControl.isPrivate).isTrue()
    assertThat(actualResponse.cacheControl.maxAgeSeconds).isEqualTo(0)

    assertThat(actualResponse.header("x-random-header")).isEqualTo("FooBar")

    val body = actualResponse.body
    assertThat(body).isNotNull()
    assertThat(body.contentLength()).isEqualTo(GOOGLE_COM_BODY.length.toLong())
    assertThat(body.contentType()).isEqualTo(GOOGLE_COM_MEDIA_TYPE)
    assertThat(body.string()).isEqualTo(GOOGLE_COM_BODY)
  }

  @Test
  fun testMultipleHeaders_lastWinsForBodyParams() {
    val contentTypeHeader = "text/plain; charset=UTF-8"
    val responseInfo =
      object : GoogleComResponseInfo() {
        override fun customizeHeaders(headers: MutableMap<String, MutableList<String>>) {
          headers.getOrPut("content-length") { mutableListOf() }.add("-1")
          headers.getOrPut("content-type") { mutableListOf() }.add(contentTypeHeader)
        }
      }

    val actualResponse =
      ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, createGoogleComBodySource())

    val body = actualResponse.body
    assertThat(body.contentLength()).isEqualTo(-1)
    assertThat(body.contentType()).isEqualTo(contentTypeHeader.toMediaType())

    assertThat(body.string()).isEqualTo(GOOGLE_COM_BODY)
  }

  @Test
  fun testInvalidBodyLength_notPresent() {
    val responseInfo =
      object : GoogleComResponseInfo() {
        override fun customizeHeaders(headers: MutableMap<String, MutableList<String>>) {
          headers.remove("content-length")
        }
      }

    val actualResponse =
      ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, createGoogleComBodySource())

    val body = actualResponse.body
    assertThat(body.contentLength()).isEqualTo(-1)

    assertThat(body.string()).isEqualTo(GOOGLE_COM_BODY)
  }

  @Test
  fun testInvalidBodyLength_invalidValue() {
    val responseInfo =
      object : GoogleComResponseInfo() {
        override fun customizeHeaders(headers: MutableMap<String, MutableList<String>>) {
          headers["content-length"] = mutableListOf("null")
        }
      }

    val actualResponse =
      ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, createGoogleComBodySource())

    val body = actualResponse.body
    assertThat(body.contentLength()).isEqualTo(-1)

    assertThat(body.string()).isEqualTo(GOOGLE_COM_BODY)
  }

  @Test
  fun testContentType_missing() {
    val responseInfo =
      object : GoogleComResponseInfo() {
        override fun customizeHeaders(headers: MutableMap<String, MutableList<String>>) {
          headers.remove("content-type")
        }
      }

    val actualResponse =
      ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, createGoogleComBodySource())
    val body = actualResponse.body
    assertThat(body.contentType()).isNull()
    assertThat(body.string()).isEqualTo(GOOGLE_COM_BODY)
  }

  @Test
  fun testNegotiatedProtocol_http3() {
    for (negotiatedProtocol in
      listOf("h3", "h3-29", "h3-Q050", "h3-T051", "h3/quic2draft08", "h3/quic2draft01")) {
      assertConvertedProtocol(negotiatedProtocol, Protocol.HTTP_3)
    }
  }

  @Test
  fun testNegotiatedProtocol_quic() {
    for (negotiatedProtocol in
      listOf(
        "quic",
        "http/2+quic",
        "http/2+quic/43",
        "http/2+quic/46",
        "http2+quic/999",
        "quic/1+spdy/3",
      )) {
      assertConvertedProtocol(negotiatedProtocol, Protocol.QUIC)
    }
  }

  @Test
  fun testNegotiatedProtocol_http2() {
    for (negotiatedProtocol in listOf("h2", "h2c", "spdy/3", "spdy/3.1")) {
      assertConvertedProtocol(negotiatedProtocol, Protocol.HTTP_2)
    }
  }

  @Test
  fun testNegotiatedProtocol_http1_1() {
    assertConvertedProtocol("http/1.1", Protocol.HTTP_1_1)
  }

  @Test
  fun testNegotiatedProtocol_http1_0() {
    assertConvertedProtocol("http/1.0", Protocol.HTTP_1_0)
  }

  @Test
  fun testNegotiatedProtocol_emptyOrUnknown_fallsBackToHttp1_1() {
    for (negotiatedProtocol in listOf("", "unknown", "CoolCustomProtocol", "oauth2", "auth3")) {
      assertConvertedProtocol(negotiatedProtocol, Protocol.HTTP_1_1)
    }
  }

  private fun assertConvertedProtocol(negotiatedProtocol: String, expectedProtocol: Protocol) {
    val responseInfo =
      object : GoogleComResponseInfo() {
        override fun getNegotiatedProtocol(): String = negotiatedProtocol
      }

    ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, createGoogleComBodySource())
      .use { actualResponse ->
        assertWithMessage("negotiatedProtocol=%s", negotiatedProtocol)
          .that(actualResponse.protocol)
          .isEqualTo(expectedProtocol)
        assertThat(actualResponse.body.string()).isEqualTo(GOOGLE_COM_BODY)
      }
  }

  private open class GoogleComResponseInfo : UrlResponseInfo() {

    override fun getUrl(): String = "https://www.google.com"

    override fun getUrlChain(): List<String> =
      listOf("http://www.google.com", "https://www.google.com")

    override fun getHttpStatusCode(): Int = 200

    override fun getHttpStatusText(): String = ""

    override fun getHeaders(): HeaderBlock =
      object : HeaderBlock() {
        override fun getAsList(): List<Map.Entry<String, String>> =
          getHeadersMap().flatMap { (key, values) ->
            values.map { value -> AbstractMap.SimpleImmutableEntry(key, value) }
          }

        override fun getAsMap(): Map<String, List<String>> = getHeadersMap()
      }

    private fun getHeadersMap(): Map<String, List<String>> {
      val headers =
        sortedMapOf(
          String.CASE_INSENSITIVE_ORDER,
          "cache-control" to mutableListOf("private, max-age=0"),
          "content-type" to mutableListOf("text/html; charset=UTF-8"),
          "content-encoding" to mutableListOf("encoding-not-handled-by-httpengine"),
          "content-length" to mutableListOf(GOOGLE_COM_BODY.length.toString()),
          "x-random-header" to mutableListOf("FooBar"),
        )

      customizeHeaders(headers)

      return headers
    }

    open fun customizeHeaders(headers: MutableMap<String, MutableList<String>>) {}

    override fun wasCached(): Boolean = false

    override fun getNegotiatedProtocol(): String = "h2"

    override fun getReceivedByteCount(): Long = 400
  }

  companion object {
    private val GOOGLE_COM_REQUEST = Request.Builder().get().url("http://www.google.com").build()

    private const val GOOGLE_COM_BODY = "Hello from Google!"

    private val GOOGLE_COM_MEDIA_TYPE = "text/html; charset=UTF-8".toMediaType()

    private fun createGoogleComBodySource(): Source = Buffer().writeString(GOOGLE_COM_BODY, UTF_8)
  }
}
