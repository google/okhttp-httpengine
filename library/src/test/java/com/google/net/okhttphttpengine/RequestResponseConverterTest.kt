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
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@RequiresHttpEngine("Directly calls RequestResponseConverter")
class RequestResponseConverterTest {

  @get:Rule val requiresHttpEngine = RequiresHttpEngineRule()

  @Test
  fun buildRequestHeaders_noBodyWithoutFramingHeaders_preservesAllHeadersUnchanged() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .get()
        .header("Content-Type", "text/plain")
        .header("Connection", "close")
        .addHeader("X-Custom", "one")
        .addHeader("X-Custom", "two")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers).isEqualTo(request.headers)
  }

  @Test
  fun buildRequestHeaders_noBody_stripsTransferEncodingAndContentLength() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .get()
        .addHeader("Transfer-Encoding", "chunked")
        .addHeader("transfer-encoding", "gzip")
        .addHeader("Content-Length", "42")
        .addHeader("content-length", "0")
        .header("Content-Type", "text/plain")
        .header("Connection", "close")
        .addHeader("X-Custom", "one")
        .addHeader("X-Custom", "two")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Transfer-Encoding")).isEmpty()
    assertThat(headers.values("Content-Length")).isEmpty()
    assertThat(headers.values("Content-Type")).containsExactly("text/plain")
    assertThat(headers.values("Connection")).containsExactly("close")
    assertThat(headers.values("X-Custom")).containsExactly("one", "two").inOrder()
  }

  @Test
  fun buildRequestHeaders_bodylessDelete_stripsTransferEncodingAndContentLength() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .method("DELETE", null)
        .header("Transfer-Encoding", "chunked")
        .header("Content-Length", "999")
        .header("X-Custom", "value")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Transfer-Encoding")).isEmpty()
    assertThat(headers.values("Content-Length")).isEmpty()
    assertThat(headers.values("X-Custom")).containsExactly("value")
  }

  @Test
  fun buildRequestHeaders_fixedLengthBody_setsContentLengthAndStripsTransferEncoding() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post("hello".toRequestBody(TEXT_PLAIN))
        .addHeader("Transfer-Encoding", "chunked")
        .addHeader("transfer-encoding", "gzip")
        .header("X-Custom", "value")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Transfer-Encoding")).isEmpty()
    assertThat(headers.values("Content-Length")).containsExactly("5")
    assertThat(headers.values("Content-Type")).containsExactly("text/plain; charset=utf-8")
    assertThat(headers.values("X-Custom")).containsExactly("value")
  }

  @Test
  fun buildRequestHeaders_fixedLengthBody_overwritesMismatchedUserContentLength() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post("hello".toRequestBody(TEXT_PLAIN))
        .addHeader("Content-Length", "999")
        .addHeader("content-length", "1")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Content-Length")).containsExactly("5")
  }

  @Test
  fun buildRequestHeaders_zeroLengthBody_setsZeroContentLengthAndStripsTransferEncoding() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post(ByteArray(0).toRequestBody(null))
        .header("Transfer-Encoding", "chunked")
        .header("Content-Length", "999")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Transfer-Encoding")).isEmpty()
    assertThat(headers.values("Content-Length")).containsExactly("0")
    assertThat(headers.values("Content-Type")).isEmpty()
  }

  @Test
  fun buildRequestHeaders_zeroLengthDeleteBody_setsZeroContentLengthAndStripsTransferEncoding() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .delete()
        .header("Transfer-Encoding", "chunked")
        .header("Content-Length", "999")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Transfer-Encoding")).isEmpty()
    assertThat(headers.values("Content-Length")).containsExactly("0")
    assertThat(headers.values("Content-Type")).isEmpty()
  }

  @Test
  fun buildRequestHeaders_zeroLengthBodyWithNullMediaType_preservesUserContentTypeHeader() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post(ByteArray(0).toRequestBody(null))
        .header("Content-Type", "application/vnd.custom+json")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Content-Type")).containsExactly("application/vnd.custom+json")
    assertThat(headers.values("Content-Length")).containsExactly("0")
  }

  @Test
  fun buildRequestHeaders_zeroLengthBodyWithMediaType_overridesContentTypeAndContentLength() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post(ByteArray(0).toRequestBody(APPLICATION_JSON))
        .header("Content-Type", "text/plain")
        .header("Content-Length", "999")
        .header("Transfer-Encoding", "chunked")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Content-Type")).containsExactly("application/json")
    assertThat(headers.values("Content-Length")).containsExactly("0")
    assertThat(headers.values("Transfer-Encoding")).isEmpty()
  }

  @Test
  fun buildRequestHeaders_unknownLengthBody_stripsContentLengthAndTransferEncoding() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post(unknownLengthBody(TEXT_PLAIN))
        .addHeader("Content-Length", "999")
        .addHeader("content-length", "5")
        .addHeader("Transfer-Encoding", "gzip")
        .addHeader("transfer-encoding", "chunked")
        .header("X-Custom", "value")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Content-Length")).isEmpty()
    assertThat(headers.values("Transfer-Encoding")).isEmpty()
    assertThat(headers.values("Content-Type")).containsExactly("text/plain")
    assertThat(headers.values("X-Custom")).containsExactly("value")
  }

  @Test
  fun buildRequestHeaders_bodyContentType_overridesAllUserContentTypeHeaders() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post("hello".toRequestBody(APPLICATION_JSON))
        .addHeader("Content-Type", "text/plain")
        .addHeader("content-type", "text/html")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Content-Type")).containsExactly("application/json; charset=utf-8")
  }

  @Test
  fun buildRequestHeaders_nullBodyContentType_preservesValidUserContentTypeHeader() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post("hello".toRequestBody(null))
        .header("Content-Type", "foo/bar")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Content-Type")).containsExactly("foo/bar")
    assertThat(headers.values("Content-Length")).containsExactly("5")
  }

  @Test
  fun buildRequestHeaders_nullBodyContentTypeAndMissingHeader_defaultsToOctetStream() {
    val request = Request.Builder().url(TEST_URL).post("hello".toRequestBody(null)).build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Content-Type")).containsExactly("application/octet-stream")
    assertThat(headers.values("Content-Length")).containsExactly("5")
  }

  @Test
  fun buildRequestHeaders_nullBodyContentTypeAndBlankHeader_defaultsToOctetStream() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post("hello".toRequestBody(null))
        .addHeader("Content-Type", "text/plain")
        .addHeader("Content-Type", "   ")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Content-Type")).containsExactly("application/octet-stream")
  }

  @Test
  fun buildRequestHeaders_unknownLengthBodyWithNullContentType_defaultsToOctetStream() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post(unknownLengthBody(contentType = null))
        .header("Content-Length", "5")
        .header("Transfer-Encoding", "gzip")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Content-Type")).containsExactly("application/octet-stream")
    assertThat(headers.values("Content-Length")).isEmpty()
    assertThat(headers.values("Transfer-Encoding")).isEmpty()
  }

  @Test
  fun buildRequestHeaders_preservesConnectionAndMultipleCustomHeadersWithBody() {
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post("hello".toRequestBody(TEXT_PLAIN))
        .header("Connection", "close")
        .addHeader("X-Custom", "a")
        .addHeader("X-Custom", "b")
        .build()

    val headers = buildRequestHeaders(request)

    assertThat(headers.values("Connection")).containsExactly("close")
    assertThat(headers.values("X-Custom")).containsExactly("a", "b").inOrder()
  }

  private fun buildRequestHeaders(request: Request): Headers {
    val body = request.body
    return if (body == null) {
      RequestResponseConverter.buildRequestHeaders(request.headers)
    } else {
      RequestResponseConverter.buildRequestHeaders(request.headers, body, body.contentLength())
    }
  }

  private fun unknownLengthBody(contentType: MediaType?): RequestBody =
    object : RequestBody() {
      override fun contentType(): MediaType? = contentType

      override fun contentLength(): Long = -1L

      override fun writeTo(sink: BufferedSink) {
        sink.writeUtf8("hello")
      }
    }

  companion object {
    private const val TEST_URL = "https://example.test/upload"
    private val TEXT_PLAIN = "text/plain".toMediaType()
    private val APPLICATION_JSON = "application/json".toMediaType()
  }
}
