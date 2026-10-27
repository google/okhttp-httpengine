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
import com.google.net.okhttphttpengine.RequestBodyConverterImpl.InMemoryRequestBodyConverter
import com.google.net.okhttphttpengine.RequestBodyConverterImpl.StreamingRequestBodyConverter
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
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

  @get:Rule val globalTimeout = Timeout.seconds(5)

  @Test
  fun testInMemory_knownLength() {
    val converter = InMemoryRequestBodyConverter()

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testInMemory_knownLength_actualBodyTooShort() {
    val converter = InMemoryRequestBodyConverter()

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, (KB_56 + 1).toLong())
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().contains("Expected ${KB_56 + 1} bytes but got $KB_56")
  }

  @Test
  fun testInMemory_knownLength_actualBodyTooLong() {
    val converter = InMemoryRequestBodyConverter()

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, (KB_56 - 1).toLong())
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().contains("Expected ${KB_56 - 1} bytes but got $KB_56")
  }

  @Test
  fun testStreaming_unknownLength() {
    val converter = StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_knownLength() {
    val converter = StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_knownLength_actualBodyTooShort() {
    val converter = StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, (KB_56 + 1).toLong())
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().contains("The source has been exhausted")
  }

  @Test
  fun testStreaming_knownLength_actualBodyTooLong() {
    val converter = StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, (KB_56 - 1).toLong())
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
    val requestBody = TestRequestBody(content)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testDelegating_short_handledByInMemory() {
    val converter = RequestBodyConverterImpl(InMemoryRequestBodyConverter(), FAILING_CONVERTER)

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content)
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
    val requestBody = TestRequestBody(content, -1)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testInMemory_knownLength_closeSinkAfterWrite() {
    val converter = InMemoryRequestBodyConverter()

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, content.size.toLong(), true)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_unknownLength_closeSinkAfterWrite() {
    val converter = StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1, true)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_knownLength_closeSinkAfterWrite() {
    val converter = StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, content.size.toLong(), true)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_knownLength_rewindAfterFullRead() {
    val converter = StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
    rewind(provider)
    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_unknownLength_rewindAfterFullRead() {
    val converter = StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
    rewind(provider)
    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_knownLength_rewindAfterPartialRead() {
    val converter = StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    val sink = TestUploadDataSink()
    provider.read(sink, ByteBuffer.allocateDirect(8 * 1024))
    assertThat(sink.waitForCallback()).isFalse()

    rewind(provider)
    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_unknownLength_rewindAfterPartialRead() {
    val converter = StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    val sink = TestUploadDataSink()
    provider.read(sink, ByteBuffer.allocateDirect(8 * 1024))
    assertThat(sink.waitForCallback()).isFalse()

    rewind(provider)
    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testStreaming_oneShot_rewindFails() {
    val converter = StreamingRequestBodyConverter(Executors.newSingleThreadExecutor())

    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, isOneShot = true)
    val provider = converter.convertRequestBody(requestBody, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
    val exception = assertThrows(ExecutionException::class.java) { rewind(provider) }
    assertThat(exception).hasCauseThat().isInstanceOf(UnsupportedOperationException::class.java)
  }

  private class TestRequestBody(
    private val content: ByteArray,
    private val contentLength: Long = content.size.toLong(),
    private val closeSinkAfterWrite: Boolean = false,
    private val isOneShot: Boolean = false,
  ) : RequestBody() {

    override fun contentType(): MediaType? = null

    @Throws(IOException::class) override fun contentLength(): Long = contentLength

    override fun isOneShot(): Boolean = isOneShot

    @Throws(IOException::class)
    override fun writeTo(sink: BufferedSink) {
      sink.write(content)
      if (closeSinkAfterWrite) {
        sink.close()
      }
    }
  }

  private class TestUploadDataSink : UploadDataSink() {

    private val result = CompletableFuture<Boolean>()
    private val rewindResult = CompletableFuture<Void?>()

    override fun onReadSucceeded(finalChunk: Boolean) {
      result.complete(finalChunk)
      rewindResult.completeExceptionally(AssertionError("Unexpected onReadSucceeded"))
    }

    override fun onReadError(exception: Exception) {
      result.completeExceptionally(exception)
      rewindResult.completeExceptionally(AssertionError("Unexpected onReadError", exception))
    }

    /**
     * Waits for [onReadSucceeded] or [onReadError] to be called and returns the value of
     * `finalChunk` from `onReadSucceeded`.
     */
    fun waitForCallback(): Boolean = result.get()

    override fun onRewindSucceeded() {
      rewindResult.complete(null)
      result.completeExceptionally(AssertionError("Unexpected onRewindSucceeded"))
    }

    override fun onRewindError(exception: Exception) {
      rewindResult.completeExceptionally(exception)
      result.completeExceptionally(AssertionError("Unexpected onRewindError", exception))
    }

    fun waitForRewindCallback() {
      rewindResult.get()
    }
  }

  companion object {
    private const val KB_56 = 56 * 1024
    private const val MB_2 = 2 * 1024 * 1024
    private const val NO_TIMEOUT = 0

    private val FAILING_CONVERTER = RequestBodyConverter { _, _ ->
      throw AssertionError("Unexpected converter call")
    }

    private fun rewind(uploadDataProvider: UploadDataProvider) {
      val sink = TestUploadDataSink()
      uploadDataProvider.rewind(sink)
      sink.waitForRewindCallback()
    }

    /** Reads the entire body from the given [UploadDataProvider] and returns it as a byte array. */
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
