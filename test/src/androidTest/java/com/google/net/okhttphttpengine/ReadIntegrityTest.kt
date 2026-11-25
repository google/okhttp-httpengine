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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.runners.Parameterized.Parameters

/**
 * This test verifies that the bridge correctly reads various sizes of the response body, without
 * any data corruption, in both HttpEngine and OkHttp fallback modes.
 */
@RunWith(Parameterized::class)
class ReadIntegrityTest(
  private val transportMode: TransportMode,
  private val responseSizeBytes: Int,
) {

  @get:Rule val server = MockWebServer()

  @Test
  fun testReadIntegrity() {
    val callFactory =
      OkHttpClient.Builder().addInterceptor(transportMode.createInterceptor()).build()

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

    private val RESPONSE_SIZES =
      listOf(
        0,
        1,
        2,
        500,
        1000,
        2000,
        OKIO_SEGMENT_SIZE - 1,
        OKIO_SEGMENT_SIZE,
        OKIO_SEGMENT_SIZE + 1,
        OKIO_SEGMENT_SIZE * 2 - 1,
        OKIO_SEGMENT_SIZE * 2,
        OKIO_SEGMENT_SIZE * 2 + 1,
        OKIO_SEGMENT_SIZE * 3 - 1,
        OKIO_SEGMENT_SIZE * 3,
        OKIO_SEGMENT_SIZE * 3 + 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY - 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY + 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE - 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE + 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 2 - 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 2,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 2 + 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 3 - 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 3,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY + OKIO_SEGMENT_SIZE * 3 + 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 - 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE - 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE + 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 2 - 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 2,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 2 + 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 3 - 1,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 3,
        HTTP_ENGINE_BYTE_BUFFER_CAPACITY * 2 + OKIO_SEGMENT_SIZE * 3 + 1,
      )

    @Parameters(name = "{0}_{1}B")
    @JvmStatic
    fun parameters(): Collection<Array<Any>> =
      TransportMode.forCurrentDevice().flatMap { mode ->
        RESPONSE_SIZES.map { size -> arrayOf(mode, size) }
      }
  }
}
