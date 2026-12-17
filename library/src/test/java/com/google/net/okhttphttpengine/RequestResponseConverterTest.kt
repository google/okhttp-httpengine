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

import android.net.TrafficStats
import android.net.http.UploadDataProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.Executor
import kotlin.time.Duration.Companion.seconds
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

  @Test
  fun configureRequest_unsetTrafficStatsTagAndUid_doesNotSetTagOrUid() {
    val builder = FakeUrlRequestBuilderHandle()

    val upload =
      configureRequest(
        builder = builder,
        getThreadStatsTag = { TrafficStats.UNSUPPORTED },
        getThreadStatsUid = { TrafficStats.UNSUPPORTED },
      )

    assertThat(upload).isEqualTo(RequestResponseConverter.ConfiguredUpload.None)
    assertThat(builder.trafficStatsTags).isEmpty()
    assertThat(builder.trafficStatsUids).isEmpty()
  }

  @Test
  fun configureRequest_realThreadStatsTagUnset_doesNotSetTag() {
    val builder = FakeUrlRequestBuilderHandle()
    withThreadStatsTag(TrafficStats.UNSUPPORTED) {
      val upload =
        configureRequest(
          builder = builder,
          getThreadStatsTag = TrafficStats::getThreadStatsTag,
          getThreadStatsUid = { TrafficStats.UNSUPPORTED },
        )
      assertThat(upload).isEqualTo(RequestResponseConverter.ConfiguredUpload.None)
    }

    assertThat(builder.trafficStatsTags).isEmpty()
    assertThat(builder.trafficStatsUids).isEmpty()
  }

  @Test
  fun configureRequest_realThreadStatsTagSet_forwardsTag() {
    val builder = FakeUrlRequestBuilderHandle()
    withThreadStatsTag(0x12345678) {
      val upload =
        configureRequest(
          builder = builder,
          getThreadStatsTag = TrafficStats::getThreadStatsTag,
          getThreadStatsUid = { TrafficStats.UNSUPPORTED },
        )
      assertThat(upload).isEqualTo(RequestResponseConverter.ConfiguredUpload.None)
    }

    assertThat(builder.trafficStatsTags).containsExactly(0x12345678)
    assertThat(builder.trafficStatsUids).isEmpty()
  }

  @Test
  fun configureRequest_realThreadStatsTagZero_forwardsZeroTag() {
    val builder = FakeUrlRequestBuilderHandle()
    withThreadStatsTag(0) {
      val upload =
        configureRequest(
          builder = builder,
          getThreadStatsTag = TrafficStats::getThreadStatsTag,
          getThreadStatsUid = { TrafficStats.UNSUPPORTED },
        )
      assertThat(upload).isEqualTo(RequestResponseConverter.ConfiguredUpload.None)
    }

    assertThat(builder.trafficStatsTags).containsExactly(0)
    assertThat(builder.trafficStatsUids).isEmpty()
  }

  @Test
  fun configureRequest_realThreadStatsTagNegativeReserved_forwardsTag() {
    val builder = FakeUrlRequestBuilderHandle()
    val reservedSystemTag = 0xFFFFFF01.toInt()
    withThreadStatsTag(reservedSystemTag) {
      val upload =
        configureRequest(
          builder = builder,
          getThreadStatsTag = TrafficStats::getThreadStatsTag,
          getThreadStatsUid = { TrafficStats.UNSUPPORTED },
        )
      assertThat(upload).isEqualTo(RequestResponseConverter.ConfiguredUpload.None)
    }

    assertThat(builder.trafficStatsTags).containsExactly(reservedSystemTag)
    assertThat(builder.trafficStatsUids).isEmpty()
  }

  @Test
  fun configureRequest_realThreadStatsTagMinValue_forwardsTag() {
    val builder = FakeUrlRequestBuilderHandle()
    withThreadStatsTag(Int.MIN_VALUE) {
      val upload =
        configureRequest(
          builder = builder,
          getThreadStatsTag = TrafficStats::getThreadStatsTag,
          getThreadStatsUid = { TrafficStats.UNSUPPORTED },
        )
      assertThat(upload).isEqualTo(RequestResponseConverter.ConfiguredUpload.None)
    }

    assertThat(builder.trafficStatsTags).containsExactly(Int.MIN_VALUE)
    assertThat(builder.trafficStatsUids).isEmpty()
  }

  @Test
  fun configureRequest_realThreadStatsTagClearedAfterBeingSet_doesNotSetTag() {
    val builder = FakeUrlRequestBuilderHandle()
    val previousTag = TrafficStats.getThreadStatsTag()
    try {
      TrafficStats.setThreadStatsTag(0x12345678)
      TrafficStats.clearThreadStatsTag()
      val upload =
        configureRequest(
          builder = builder,
          getThreadStatsTag = TrafficStats::getThreadStatsTag,
          getThreadStatsUid = { TrafficStats.UNSUPPORTED },
        )
      assertThat(upload).isEqualTo(RequestResponseConverter.ConfiguredUpload.None)
    } finally {
      TrafficStats.setThreadStatsTag(previousTag)
    }

    assertThat(builder.trafficStatsTags).isEmpty()
    assertThat(builder.trafficStatsUids).isEmpty()
  }

  @Test
  fun configureRequest_threadStatsUidSetWithoutTag_forwardsUidOnly() {
    val builder = FakeUrlRequestBuilderHandle()

    val upload =
      configureRequest(
        builder = builder,
        getThreadStatsTag = { TrafficStats.UNSUPPORTED },
        getThreadStatsUid = { 10042 },
      )

    assertThat(upload).isEqualTo(RequestResponseConverter.ConfiguredUpload.None)
    assertThat(builder.trafficStatsTags).isEmpty()
    assertThat(builder.trafficStatsUids).containsExactly(10042)
  }

  @Test
  fun configureRequest_threadStatsUidZero_forwardsZeroUid() {
    val builder = FakeUrlRequestBuilderHandle()

    val upload =
      configureRequest(
        builder = builder,
        getThreadStatsTag = { TrafficStats.UNSUPPORTED },
        getThreadStatsUid = { 0 },
      )

    assertThat(upload).isEqualTo(RequestResponseConverter.ConfiguredUpload.None)
    assertThat(builder.trafficStatsTags).isEmpty()
    assertThat(builder.trafficStatsUids).containsExactly(0)
  }

  @Test
  fun configureRequest_bothThreadStatsTagAndUidSet_forwardsBoth() {
    val builder = FakeUrlRequestBuilderHandle()

    val upload =
      configureRequest(
        builder = builder,
        getThreadStatsTag = { 0x12345678 },
        getThreadStatsUid = { 10042 },
      )

    assertThat(upload).isEqualTo(RequestResponseConverter.ConfiguredUpload.None)
    assertThat(builder.trafficStatsTags).containsExactly(0x12345678)
    assertThat(builder.trafficStatsUids).containsExactly(10042)
  }

  @Test
  fun configureRequest_withRequestBody_forwardsMethodHeadersBodyAndTrafficStats() {
    val builder = FakeUrlRequestBuilderHandle()
    val request =
      Request.Builder()
        .url(TEST_URL)
        .post("hello".toRequestBody(TEXT_PLAIN))
        .header("X-Custom", "value")
        .build()

    val upload =
      configureRequest(
        builder = builder,
        request = request,
        getThreadStatsTag = { 0x12345678 },
        getThreadStatsUid = { 10042 },
      )

    assertThat(upload).isInstanceOf(RequestResponseConverter.ConfiguredUpload.Streaming::class.java)
    assertThat(builder.recordedHttpMethod).isEqualTo("POST")
    assertThat(builder.trafficStatsTags).containsExactly(0x12345678)
    assertThat(builder.trafficStatsUids).containsExactly(10042)
    assertThat(builder.headers).contains("X-Custom" to "value")
    assertThat(builder.recordedUploadDataProvider).isNotNull()
  }

  @Test
  fun configureRequest_defaultUidGetterWithUnsetThreadState_doesNotSetTagOrUid() {
    val builder = FakeUrlRequestBuilderHandle()
    withThreadStatsTag(TrafficStats.UNSUPPORTED) {
      val upload =
        RequestResponseConverter.configureRequest(
          builder = builder,
          okHttpRequest = Request.Builder().url(TEST_URL).get().build(),
          writeTimeout = 10.seconds,
          eventQueue = CallbackEventQueue(),
          callTimeout = CallTimeout.NONE,
        )
      assertThat(upload).isEqualTo(RequestResponseConverter.ConfiguredUpload.None)
    }

    assertThat(builder.trafficStatsTags).isEmpty()
    assertThat(builder.trafficStatsUids).isEmpty()
  }

  private fun configureRequest(
    builder: FakeUrlRequestBuilderHandle,
    request: Request = Request.Builder().url(TEST_URL).get().build(),
    getThreadStatsTag: () -> Int,
    getThreadStatsUid: () -> Int,
  ): RequestResponseConverter.ConfiguredUpload =
    RequestResponseConverter.configureRequest(
      builder = builder,
      okHttpRequest = request,
      writeTimeout = 10.seconds,
      eventQueue = CallbackEventQueue(),
      callTimeout = CallTimeout.NONE,
      getThreadStatsTag = getThreadStatsTag,
      getThreadStatsUid = getThreadStatsUid,
    )

  private fun withThreadStatsTag(tag: Int, block: () -> Unit) {
    val previousTag = TrafficStats.getThreadStatsTag()
    try {
      TrafficStats.setThreadStatsTag(tag)
      block()
    } finally {
      TrafficStats.setThreadStatsTag(previousTag)
    }
  }

  private class FakeUrlRequestBuilderHandle : UrlRequestBuilderHandle {
    var recordedHttpMethod: String? = null
    val headers = mutableListOf<Pair<String, String>>()
    var recordedUploadDataProvider: UploadDataProvider? = null
    val trafficStatsTags = mutableListOf<Int>()
    val trafficStatsUids = mutableListOf<Int>()

    override fun setHttpMethod(httpMethod: String) {
      recordedHttpMethod = httpMethod
    }

    override fun addHeader(header: String, value: String) {
      headers += header to value
    }

    override fun setUploadDataProvider(uploadDataProvider: UploadDataProvider, executor: Executor) {
      recordedUploadDataProvider = uploadDataProvider
    }

    override fun setTrafficStatsTag(tag: Int) {
      trafficStatsTags += tag
    }

    override fun setTrafficStatsUid(uid: Int) {
      trafficStatsUids += uid
    }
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
