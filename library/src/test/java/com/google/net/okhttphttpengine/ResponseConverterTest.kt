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
import java.nio.charset.StandardCharsets.UTF_8
import java.util.AbstractMap
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okio.Buffer
import okio.Source
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ResponseConverterTest {

  private val underTest = ResponseConverter()

  @Test
  fun testAllFields_success() {
    val callback = OkHttpBridgeRequestCallback(GoogleComResponseInfo(), createGoogleComBodySource())

    val actualResponse = underTest.toResponse(GOOGLE_COM_REQUEST, callback)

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
    val responseInfo: UrlResponseInfo =
      object : GoogleComResponseInfo() {
        override fun customizeHeaders(headers: MutableMap<String, MutableList<String>>) {
          headers.getOrPut("content-length") { mutableListOf() }.add("-1")
          headers.getOrPut("content-type") { mutableListOf() }.add(contentTypeHeader)
        }
      }

    val callback = OkHttpBridgeRequestCallback(responseInfo, createGoogleComBodySource())

    val actualResponse = underTest.toResponse(GOOGLE_COM_REQUEST, callback)

    val body = actualResponse.body
    assertThat(body.contentLength()).isEqualTo(-1)
    assertThat(body.contentType()).isEqualTo(contentTypeHeader.toMediaType())

    assertThat(body.string()).isEqualTo(GOOGLE_COM_BODY)
  }

  @Test
  fun testInvalidBodyLength_notPresent() {
    val responseInfo: UrlResponseInfo =
      object : GoogleComResponseInfo() {
        override fun customizeHeaders(headers: MutableMap<String, MutableList<String>>) {
          headers.remove("content-length")
        }
      }

    val callback = OkHttpBridgeRequestCallback(responseInfo, createGoogleComBodySource())

    val actualResponse = underTest.toResponse(GOOGLE_COM_REQUEST, callback)

    val body = actualResponse.body
    assertThat(body.contentLength()).isEqualTo(-1)

    assertThat(body.string()).isEqualTo(GOOGLE_COM_BODY)
  }

  @Test
  fun testInvalidBodyLength_invalidValue() {
    val responseInfo: UrlResponseInfo =
      object : GoogleComResponseInfo() {
        override fun customizeHeaders(headers: MutableMap<String, MutableList<String>>) {
          headers["content-length"] = mutableListOf("null")
        }
      }

    val callback = OkHttpBridgeRequestCallback(responseInfo, createGoogleComBodySource())

    val actualResponse = underTest.toResponse(GOOGLE_COM_REQUEST, callback)

    val body = actualResponse.body
    assertThat(body.contentLength()).isEqualTo(-1)

    assertThat(body.string()).isEqualTo(GOOGLE_COM_BODY)
  }

  @Test
  fun testContentType_missing() {
    val responseInfo: UrlResponseInfo =
      object : GoogleComResponseInfo() {
        override fun customizeHeaders(headers: MutableMap<String, MutableList<String>>) {
          headers.remove("content-type")
        }
      }

    val callback = OkHttpBridgeRequestCallback(responseInfo, createGoogleComBodySource())

    val actualResponse = underTest.toResponse(GOOGLE_COM_REQUEST, callback)
    val body = actualResponse.body
    assertThat(body.contentType()).isNull()
    assertThat(body.string()).isEqualTo(GOOGLE_COM_BODY)
  }

  @Test
  fun testNegotiatedProtocol_unknownValue_fallsBackToHttp1() {
    val responseInfo: UrlResponseInfo =
      object : GoogleComResponseInfo() {
        override fun getNegotiatedProtocol(): String = "CoolCustomProtocol"
      }

    val callback = OkHttpBridgeRequestCallback(responseInfo, createGoogleComBodySource())

    val actualResponse = underTest.toResponse(GOOGLE_COM_REQUEST, callback)
    assertThat(actualResponse.protocol).isEqualTo(Protocol.HTTP_1_0)
    assertThat(actualResponse.body.string()).isEqualTo(GOOGLE_COM_BODY)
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
          "content-encoding" to mutableListOf("encoding-not-handled-by-cronet"),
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
    private val GOOGLE_COM_REQUEST: Request =
      Request.Builder().get().url("http://www.google.com").build()

    private const val GOOGLE_COM_BODY = "Hello from Google!"

    private val GOOGLE_COM_MEDIA_TYPE: MediaType = "text/html; charset=UTF-8".toMediaType()

    private fun createGoogleComBodySource(): Source {
      val sourceBuffer = Buffer()
      sourceBuffer.writeString(GOOGLE_COM_BODY, UTF_8)
      return sourceBuffer
    }
  }
}
