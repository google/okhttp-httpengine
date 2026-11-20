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

import com.google.common.truth.Truth.assertThat
import com.google.net.okhttphttpengine.testing.HttpEngineTestAppRule
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.runners.Parameterized.Parameter
import org.junit.runners.Parameterized.Parameters

/**
 * This test verifies that the bridge correctly reads various sizes of the response body from
 * HttpEngine, without any data corruption.
 */
@RunWith(Parameterized::class)
class ReadIntegrityTest {

  @get:Rule val server = MockWebServer()

  @get:Rule val httpEngineRule = HttpEngineTestAppRule()

  /** The size of the response body to read. */
  @JvmField @Parameter(0) var responseSizeBytes: Int = 0

  @Test
  fun testReadIntegrity() {
    val callFactory =
      OkHttpClient.Builder()
        .addInterceptor(HttpEngineInterceptor.newBuilder(httpEngineRule.engine).build())
        .build()

    val expectedResponseBody = TestUtils.generateRandomBytes(responseSizeBytes)

    server.enqueue(
      MockResponse()
        .setBody(expectedResponseBody)
        .clearHeaders()
        .addHeader("content-length", responseSizeBytes.toString())
    )

    val request = Request.Builder().url(server.url("/")).build()
    val call = callFactory.newCall(request)
    call.execute().use { response ->
      val actualResponseBody = Buffer()
      val actualBytesRead = response.body.source().readAll(actualResponseBody)

      assertThat(response.code).isEqualTo(200)
      assertThat(actualBytesRead).isEqualTo(responseSizeBytes.toLong())
      assertThat(actualResponseBody).isEqualTo(expectedResponseBody)
    }
  }

  companion object {
    /** See [RequestRunner.HTTP_ENGINE_BYTE_BUFFER_CAPACITY]. */
    private const val HTTP_ENGINE_BYTE_BUFFER_CAPACITY = 32 * 1024

    /**
     * This is the segment size defined by the internal okio.Segment.SIZE. This is the size OkIo
     * uses to read chunks of the response body from the bridge.
     */
    private const val OKIO_SEGMENT_SIZE = 8 * 1024

    @Parameters(name = "{0}")
    @JvmStatic
    fun parameters(): Collection<Array<Any>> =
      listOf(
        arrayOf(0),
        arrayOf(1),
        arrayOf(2),
        arrayOf(500),
        arrayOf(1000),
        arrayOf(2000),
        arrayOf(OKIO_SEGMENT_SIZE - 1),
        arrayOf(OKIO_SEGMENT_SIZE),
        arrayOf(OKIO_SEGMENT_SIZE + 1),
        arrayOf(OKIO_SEGMENT_SIZE * 2 - 1),
        arrayOf(OKIO_SEGMENT_SIZE * 2),
        arrayOf(OKIO_SEGMENT_SIZE * 2 + 1),
        arrayOf(OKIO_SEGMENT_SIZE * 3 - 1),
        arrayOf(OKIO_SEGMENT_SIZE * 3),
        arrayOf(OKIO_SEGMENT_SIZE * 3 + 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY - 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY + 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE - 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE + 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 2 - 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 2),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 2 + 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 3 - 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 3),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 3 + 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 - 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE - 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE + 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 2 - 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 2),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 2 + 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 3 - 1),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 3),
        arrayOf(HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 3 + 1),
      )
  }
}
