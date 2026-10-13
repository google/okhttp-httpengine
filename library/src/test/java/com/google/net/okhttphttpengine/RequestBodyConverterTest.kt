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

import android.net.http.UploadDataProvider
import android.net.http.UploadDataSink
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.google.common.util.concurrent.SettableFuture
import com.google.common.util.concurrent.Uninterruptibles
import com.google.net.okhttphttpengine.RequestBodyConverterImpl.InMemoryRequestBodyConverter
import com.google.net.okhttphttpengine.RequestBodyConverterImpl.StreamingRequestBodyConverter
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RequestBodyConverterTest {

  @get:Rule val globalTimeout: Timeout = Timeout.seconds(5)

  @Test
  fun testInMemory_knownLength() {
    val converter: RequestBodyConverter = InMemoryRequestBodyConverter()

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testInMemory_knownLength_actualBodyTooShort() {
    val converter: RequestBodyConverter = InMemoryRequestBodyConverter()

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content, (KB_56 + 1).toLong())
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().contains("Expected ${KB_56 + 1} bytes but got $KB_56")
  }

  @Test
  fun testInMemory_knownLength_actualBodyTooLong() {
    val converter: RequestBodyConverter = InMemoryRequestBodyConverter()

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content, (KB_56 - 1).toLong())
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().contains("Expected ${KB_56 - 1} bytes but got $KB_56")
  }

  @Test
  fun testStreaming_unknownLength() {
    val converter: RequestBodyConverter =
      StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content, -1)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_knownLength() {
    val converter: RequestBodyConverter =
      StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_knownLength_actualBodyTooShort() {
    val converter: RequestBodyConverter =
      StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content, (KB_56 + 1).toLong())
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().contains("The source has been exhausted")
  }

  @Test
  fun testStreaming_knownLength_actualBodyTooLong() {
    val converter: RequestBodyConverter =
      StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content, (KB_56 - 1).toLong())
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception)
      .hasMessageThat()
      .contains("Expected ${KB_56 - 1} bytes but got at least $KB_56")
  }

  @Test
  fun testDelegating_long_handledByStreaming() {
    val converter =
      RequestBodyConverterImpl(
        FAILING_CONVERTER,
        StreamingRequestBodyConverter(Executors.newSingleThreadExecutor()),
      )

    val content = TestUtils.generateRandomBytesArray(MB_2)
    val requestBody: RequestBody = TestRequestBody(content)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testDelegating_short_handledByInMemory() {
    val converter = RequestBodyConverterImpl(InMemoryRequestBodyConverter(), FAILING_CONVERTER)

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testDelegating_unknownLength_handledByStreaming() {
    val converter =
      RequestBodyConverterImpl(
        FAILING_CONVERTER,
        StreamingRequestBodyConverter(Executors.newSingleThreadExecutor()),
      )

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content, -1)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testInMemory_knownLength_closeSinkAfterWrite() {
    val converter: RequestBodyConverter = InMemoryRequestBodyConverter()

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content, content.size.toLong(), true)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_unknownLength_closeSinkAfterWrite() {
    val converter: RequestBodyConverter =
      StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content, -1, true)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_knownLength_closeSinkAfterWrite() {
    val converter: RequestBodyConverter =
      StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody: RequestBody = TestRequestBody(content, content.size.toLong(), true)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  private class TestRequestBody(
    private val content: ByteArray,
    private val contentLength: Long = content.size.toLong(),
    private val closeSinkAfterWrite: Boolean = false,
  ) : RequestBody() {

    override fun contentType(): MediaType? = null

    @Throws(IOException::class) override fun contentLength(): Long = contentLength

    @Throws(IOException::class)
    override fun writeTo(sink: BufferedSink) {
      sink.write(content)
      if (closeSinkAfterWrite) {
        sink.close()
      }
    }
  }

  private class TestUploadDataSink : UploadDataSink() {

    private val result: SettableFuture<Boolean> = SettableFuture.create()

    override fun onReadSucceeded(finalChunk: Boolean) {
      result.set(finalChunk)
    }

    override fun onReadError(exception: Exception) {
      result.setException(exception)
    }

    /**
     * Waits for [onReadSucceeded] or [onReadError] to be called and returns the value of
     * `finalChunk` from `onReadSucceeded`.
     */
    @Throws(ExecutionException::class)
    fun waitForCallback(): Boolean = Uninterruptibles.getUninterruptibly(result)

    override fun onRewindSucceeded() {
      throw UnsupportedOperationException()
    }

    override fun onRewindError(exception: Exception) {
      throw UnsupportedOperationException()
    }
  }

  companion object {
    private const val KB_56 = 56 * 1024
    private const val MB_2 = 2 * 1024 * 1024
    private const val NO_TIMEOUT = 0

    private val FAILING_CONVERTER = RequestBodyConverter { _, _ ->
      throw AssertionError("Unexpected converter call")
    }

    /** Reads the entire body from the given [UploadDataProvider] and returns it as a byte array. */
    @Throws(Exception::class)
    private fun readAll(uploadDataProvider: UploadDataProvider): ByteArray {
      val buffer = Buffer()
      val byteBuffer = ByteBuffer.allocateDirect(8 * 1024)

      val length = uploadDataProvider.length
      var isFinalChunk = false

      // For chunked uploads (length == -1), read until the final chunk is received.
      // For non-chunked uploads (length != -1), read until buffer size reaches content length.
      while ((length == -1L && !isFinalChunk) || (length != -1L && buffer.size < length)) {
        byteBuffer.clear()

        val sink = TestUploadDataSink()
        uploadDataProvider.read(sink, byteBuffer)
        isFinalChunk = sink.waitForCallback()

        if (length != -1L) {
          assertThat(isFinalChunk).isFalse() // Should always be false by contract
          assertThat(byteBuffer.position()).isGreaterThan(0) // Should never be empty by contract
        }

        byteBuffer.flip()
        buffer.write(byteBuffer)
      }

      return buffer.readByteArray()
    }
  }
}
