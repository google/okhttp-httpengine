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
import java.net.ProtocolException
import java.nio.charset.StandardCharsets.UTF_8
import java.util.AbstractMap
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import org.junit.Assert.assertThrows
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

  @Test
  fun testBodylessStatus_204WithoutContentLength_reportsZeroContentLength() {
    for (negotiatedProtocol in listOf("http/1.1", "h2")) {
      val responseInfo =
        createResponseInfo(statusCode = 204, negotiatedProtocol = negotiatedProtocol) { headers ->
          headers.remove("content-length")
        }

      ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, Buffer()).use { response ->
        assertWithMessage("negotiatedProtocol=%s", negotiatedProtocol)
          .that(response.body.contentLength())
          .isEqualTo(0L)
        assertThat(response.header("Content-Length")).isNull()
        assertThat(response.body.string()).isEmpty()
      }
    }
  }

  @Test
  fun testBodylessStatus_304WithoutContentLength_reportsZeroContentLength() {
    for (negotiatedProtocol in listOf("http/1.1", "h2")) {
      val responseInfo =
        createResponseInfo(statusCode = 304, negotiatedProtocol = negotiatedProtocol) { headers ->
          headers.remove("content-length")
        }

      ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, Buffer()).use { response ->
        assertWithMessage("negotiatedProtocol=%s", negotiatedProtocol)
          .that(response.body.contentLength())
          .isEqualTo(0L)
        assertThat(response.header("Content-Length")).isNull()
        assertThat(response.body.string()).isEmpty()
      }
    }
  }

  @Test
  fun testBodylessStatus_1xxWithoutContentLength_reportsZeroContentLength() {
    for (statusCode in listOf(100, 101, 102, 103, 199)) {
      val responseInfo =
        createResponseInfo(statusCode = statusCode, negotiatedProtocol = "http/1.1") { headers ->
          headers.remove("content-length")
        }

      ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, Buffer()).use { response ->
        assertWithMessage("statusCode=%s", statusCode)
          .that(response.body.contentLength())
          .isEqualTo(0L)
      }
    }
  }

  @Test
  fun testBodylessStatus_invalidOrNegativeOneContentLength_reportsZeroContentLength() {
    for (statusCode in listOf(101, 204, 304)) {
      for (contentLengthValue in listOf("abc", "-1")) {
        val responseInfo =
          createResponseInfo(statusCode = statusCode) { headers ->
            headers["content-length"] = mutableListOf(contentLengthValue)
          }

        ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, Buffer()).use { response ->
          assertWithMessage("statusCode=%s contentLength=%s", statusCode, contentLengthValue)
            .that(response.body.contentLength())
            .isEqualTo(0L)
        }
      }
    }
  }

  @Test
  fun testBodylessStatus_204WithZeroContentLength_reportsZeroContentLength() {
    val responseInfo =
      createResponseInfo(statusCode = 204) { headers ->
        headers["content-length"] = mutableListOf("0")
      }

    ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, Buffer()).use { response ->
      assertThat(response.body.contentLength()).isEqualTo(0L)
      assertThat(response.header("Content-Length")).isEqualTo("0")
    }
  }

  @Test
  fun testBodylessStatus_204WithNonZeroContentLength_throwsProtocolException() {
    val responseInfo =
      createResponseInfo(statusCode = 204) { headers ->
        headers["content-length"] = mutableListOf("100")
      }
    var closed = false
    val bodySource =
      object : ForwardingSource(Buffer()) {
        override fun close() {
          closed = true
          super.close()
        }
      }

    val thrown =
      assertThrows(ProtocolException::class.java) {
        ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, bodySource)
      }
    assertThat(thrown).hasMessageThat().isEqualTo("HTTP 204 had non-zero Content-Length: 100")
    assertThat(closed).isTrue()
  }

  @Test
  fun testStatus205_withoutContentLength_reportsUnknownContentLength() {
    val responseInfo =
      createResponseInfo(statusCode = 205) { headers -> headers.remove("content-length") }

    ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, Buffer()).use { response ->
      assertThat(response.body.contentLength()).isEqualTo(-1L)
    }
  }

  @Test
  fun testStatus205_withZeroContentLength_reportsZeroContentLength() {
    val responseInfo =
      createResponseInfo(statusCode = 205) { headers ->
        headers["content-length"] = mutableListOf("0")
      }

    ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, Buffer()).use { response ->
      assertThat(response.body.contentLength()).isEqualTo(0L)
    }
  }

  @Test
  fun testStatus205_withNonZeroContentLength_throwsProtocolException() {
    val responseInfo =
      createResponseInfo(statusCode = 205) { headers ->
        headers["content-length"] = mutableListOf("100")
      }
    var closed = false
    val bodySource =
      object : ForwardingSource(Buffer()) {
        override fun close() {
          closed = true
          super.close()
        }
      }

    val thrown =
      assertThrows(ProtocolException::class.java) {
        ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, bodySource)
      }
    assertThat(thrown).hasMessageThat().isEqualTo("HTTP 205 had non-zero Content-Length: 100")
    assertThat(closed).isTrue()
  }

  @Test
  fun testBodylessStatus_304And1xxWithPositiveContentLength_preservesContentLength() {
    for (statusCode in listOf(101, 304)) {
      val responseInfo =
        createResponseInfo(statusCode = statusCode) { headers ->
          headers["content-length"] = mutableListOf("100")
        }

      ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, Buffer()).use { response ->
        assertWithMessage("statusCode=%s", statusCode)
          .that(response.body.contentLength())
          .isEqualTo(100L)
        assertThat(response.header("Content-Length")).isEqualTo("100")
      }
    }
  }

  @Test
  fun testHeadRequest_alwaysReportsZeroContentLengthAndDoesNotThrowFor204Or205() {
    val headRequest = Request.Builder().head().url("http://www.google.com").build()
    for (statusCode in listOf(101, 200, 204, 205, 304)) {
      for (contentLengthValue in listOf(null, "0", "100")) {
        val responseInfo =
          createResponseInfo(statusCode = statusCode) { headers ->
            if (contentLengthValue == null) {
              headers.remove("content-length")
            } else {
              headers["content-length"] = mutableListOf(contentLengthValue)
            }
          }

        ResponseConverter.toResponse(headRequest, responseInfo, Buffer()).use { response ->
          assertWithMessage("statusCode=%s contentLength=%s", statusCode, contentLengthValue)
            .that(response.body.contentLength())
            .isEqualTo(0L)
          assertThat(response.header("Content-Length")).isEqualTo(contentLengthValue)
        }
      }
    }
  }

  @Test
  fun testChunkedTransferEncoding_http1_reportsUnknownContentLengthExceptHead() {
    val headRequest = Request.Builder().head().url("http://www.google.com").build()
    for (negotiatedProtocol in listOf("http/1.0", "http/1.1", "unknown")) {
      // 200 with both Transfer-Encoding: chunked and Content-Length: 100 -> -1L (RFC 9112 §6.3)
      val response200 =
        createResponseInfo(statusCode = 200, negotiatedProtocol = negotiatedProtocol) { headers ->
          headers["transfer-encoding"] = mutableListOf("CHUNKED")
          headers["content-length"] = mutableListOf("100")
        }
      ResponseConverter.toResponse(GOOGLE_COM_REQUEST, response200, createGoogleComBodySource())
        .use { response ->
          assertWithMessage("200 protocol=%s", negotiatedProtocol)
            .that(response.body.contentLength())
            .isEqualTo(-1L)
        }

      // 204 / 304 / 101 with Transfer-Encoding: chunked (no Content-Length) -> -1L (matches OkHttp)
      for (statusCode in listOf(101, 204, 304)) {
        val responseInfo =
          createResponseInfo(statusCode = statusCode, negotiatedProtocol = negotiatedProtocol) {
            headers ->
            headers.remove("content-length")
            headers["transfer-encoding"] = mutableListOf("chunked")
          }
        ResponseConverter.toResponse(GOOGLE_COM_REQUEST, responseInfo, Buffer()).use { response ->
          assertWithMessage("statusCode=%s protocol=%s", statusCode, negotiatedProtocol)
            .that(response.body.contentLength())
            .isEqualTo(-1L)
        }
      }

      // HEAD with Transfer-Encoding: chunked -> 0L (HEAD never promises a body)
      val headResponseInfo =
        createResponseInfo(statusCode = 200, negotiatedProtocol = negotiatedProtocol) { headers ->
          headers.remove("content-length")
          headers["transfer-encoding"] = mutableListOf("chunked")
        }
      ResponseConverter.toResponse(headRequest, headResponseInfo, Buffer()).use { response ->
        assertWithMessage("HEAD protocol=%s", negotiatedProtocol)
          .that(response.body.contentLength())
          .isEqualTo(0L)
      }
    }
  }

  @Test
  fun testChunkedTransferEncoding_http2_ignoredInFavorOfContentLengthAndStatus() {
    val response200 =
      createResponseInfo(statusCode = 200, negotiatedProtocol = "h2") { headers ->
        headers["transfer-encoding"] = mutableListOf("chunked")
        headers["content-length"] = mutableListOf("100")
      }
    ResponseConverter.toResponse(GOOGLE_COM_REQUEST, response200, createGoogleComBodySource())
      .use { response -> assertThat(response.body.contentLength()).isEqualTo(100L) }

    val response204 =
      createResponseInfo(statusCode = 204, negotiatedProtocol = "h2") { headers ->
        headers.remove("content-length")
        headers["transfer-encoding"] = mutableListOf("chunked")
      }
    ResponseConverter.toResponse(GOOGLE_COM_REQUEST, response204, Buffer()).use { response ->
      assertThat(response.body.contentLength()).isEqualTo(0L)
    }
  }

  private fun createResponseInfo(
    statusCode: Int = 200,
    negotiatedProtocol: String = "h2",
    customize: (MutableMap<String, MutableList<String>>) -> Unit = {},
  ): UrlResponseInfo =
    object : GoogleComResponseInfo() {
      override fun getHttpStatusCode(): Int = statusCode

      override fun getNegotiatedProtocol(): String = negotiatedProtocol

      override fun customizeHeaders(headers: MutableMap<String, MutableList<String>>) {
        customize(headers)
      }
    }

  @Test
  fun testExpectsEmptyBody_head_alwaysReturnsTrue() {
    val headRequest = Request.Builder().head().url("https://example.test/resource").build()
    assertThat(
        ResponseConverter.expectsEmptyBody(
          headRequest,
          responseInfo(200, "http/1.1", mapOf("Content-Length" to listOf("1024"))),
        )
      )
      .isTrue()
    assertThat(
        ResponseConverter.expectsEmptyBody(
          headRequest,
          responseInfo(200, "http/1.1", mapOf("Transfer-Encoding" to listOf("chunked"))),
        )
      )
      .isTrue()
    assertThat(
        ResponseConverter.expectsEmptyBody(
          headRequest,
          responseInfo(
            200,
            "h2",
            mapOf("Content-Encoding" to listOf("gzip"), "Content-Length" to listOf("512")),
          ),
        )
      )
      .isTrue()
  }

  @Test
  fun testExpectsEmptyBody_bodylessStatusCodes_1xx_204_304() {
    for (statusCode in listOf(101, 204, 304)) {
      assertWithMessage("status=%s without Content-Length", statusCode)
        .that(ResponseConverter.expectsEmptyBody(GOOGLE_COM_REQUEST, responseInfo(statusCode)))
        .isTrue()
      assertWithMessage("status=%s with Content-Length: 0", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(statusCode, headers = mapOf("Content-Length" to listOf("0"))),
          )
        )
        .isTrue()
      assertWithMessage("status=%s with unparseable Content-Length", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(statusCode, headers = mapOf("Content-Length" to listOf("invalid"))),
          )
        )
        .isTrue()
      assertWithMessage("status=%s with positive Content-Length", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(statusCode, headers = mapOf("Content-Length" to listOf("10"))),
          )
        )
        .isFalse()
      assertWithMessage(
          "status=%s with Content-Length: -1 (matches OkHttp promisesBody)",
          statusCode,
        )
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(statusCode, headers = mapOf("Content-Length" to listOf("-1"))),
          )
        )
        .isTrue()
      assertWithMessage("status=%s with negative Content-Length (-5)", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(statusCode, headers = mapOf("Content-Length" to listOf("-5"))),
          )
        )
        .isFalse()
      assertWithMessage("status=%s with HTTP/1.1 Transfer-Encoding: chunked", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(
              statusCode,
              negotiatedProtocol = "http/1.1",
              headers = mapOf("Transfer-Encoding" to listOf("chunked")),
            ),
          )
        )
        .isFalse()
      assertWithMessage("status=%s with HTTP/2 Transfer-Encoding: chunked", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(
              statusCode,
              negotiatedProtocol = "h2",
              headers = mapOf("Transfer-Encoding" to listOf("chunked")),
            ),
          )
        )
        .isTrue()
    }
  }

  @Test
  fun testExpectsEmptyBody_standardStatusCodes_200_205_404() {
    for (statusCode in listOf(200, 205, 404)) {
      assertWithMessage("status=%s with Content-Length: 0", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(statusCode, headers = mapOf("Content-Length" to listOf("0"))),
          )
        )
        .isTrue()
      assertWithMessage("status=%s with Content-Length: 0 and unknown Content-Encoding", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(
              statusCode,
              headers =
                mapOf(
                  "Content-Length" to listOf("0"),
                  "Content-Encoding" to listOf("custom-encoding"),
                ),
            ),
          )
        )
        .isTrue()
      assertWithMessage("status=%s with Content-Length: 0 and HTTP/1.1 chunked", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(
              statusCode,
              negotiatedProtocol = "http/1.1",
              headers =
                mapOf("Content-Length" to listOf("0"), "Transfer-Encoding" to listOf("chunked")),
            ),
          )
        )
        .isFalse()
      assertWithMessage("status=%s with Content-Length: 0 and HTTP/2 chunked", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(
              statusCode,
              negotiatedProtocol = "h2",
              headers =
                mapOf("Content-Length" to listOf("0"), "Transfer-Encoding" to listOf("chunked")),
            ),
          )
        )
        .isTrue()
      assertWithMessage("status=%s with Content-Length: 0 and gzip Content-Encoding", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(
              statusCode,
              headers = mapOf("Content-Length" to listOf("0"), "Content-Encoding" to listOf("gzip")),
            ),
          )
        )
        .isFalse()
      assertWithMessage("status=%s without Content-Length", statusCode)
        .that(ResponseConverter.expectsEmptyBody(GOOGLE_COM_REQUEST, responseInfo(statusCode)))
        .isFalse()
      assertWithMessage("status=%s with positive Content-Length", statusCode)
        .that(
          ResponseConverter.expectsEmptyBody(
            GOOGLE_COM_REQUEST,
            responseInfo(statusCode, headers = mapOf("Content-Length" to listOf("42"))),
          )
        )
        .isFalse()
    }
  }

  @Test
  fun testExpectsEmptyBody_caseInsensitiveHeaders() {
    assertThat(
        ResponseConverter.expectsEmptyBody(
          GOOGLE_COM_REQUEST,
          responseInfo(200, "http/1.1", mapOf("cOnTeNt-LeNgTh" to listOf("0"))),
        )
      )
      .isTrue()
    assertThat(
        ResponseConverter.expectsEmptyBody(
          GOOGLE_COM_REQUEST,
          responseInfo(
            200,
            "http/1.1",
            mapOf("cOnTeNt-LeNgTh" to listOf("0"), "tRaNsFeR-eNcOdInG" to listOf("CHUNKED")),
          ),
        )
      )
      .isFalse()
    assertThat(
        ResponseConverter.expectsEmptyBody(
          GOOGLE_COM_REQUEST,
          responseInfo(
            200,
            "h2",
            mapOf("cOnTeNt-LeNgTh" to listOf("0"), "cOnTeNt-EnCoDiNg" to listOf("gzip")),
          ),
        )
      )
      .isFalse()
  }

  private fun responseInfo(
    statusCode: Int,
    negotiatedProtocol: String = "http/1.1",
    headers: Map<String, List<String>> = emptyMap(),
  ): UrlResponseInfo {
    val caseInsensitiveHeaders =
      sortedMapOf<String, List<String>>(String.CASE_INSENSITIVE_ORDER).apply { putAll(headers) }
    return object : GoogleComResponseInfo() {
      override fun getHttpStatusCode(): Int = statusCode

      override fun getNegotiatedProtocol(): String = negotiatedProtocol

      override fun getHeaders(): HeaderBlock =
        object : HeaderBlock() {
          override fun getAsList(): List<Map.Entry<String, String>> =
            caseInsensitiveHeaders.flatMap { (key, values) ->
              values.map { value -> AbstractMap.SimpleImmutableEntry(key, value) }
            }

          override fun getAsMap(): Map<String, List<String>> = caseInsensitiveHeaders
        }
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
