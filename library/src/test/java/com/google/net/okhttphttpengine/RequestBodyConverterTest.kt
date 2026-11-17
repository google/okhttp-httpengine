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
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RequestBodyConverterTest {

  @get:Rule val globalTimeout = Timeout.seconds(5)

  private val executor = Executors.newSingleThreadExecutor()

  @After
  fun tearDown() {
    executor.shutdownNow()
  }

  @Test
  fun testUnknownLength() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1)
    val provider = createProvider(requestBody)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testKnownLength() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content)
    val provider = createProvider(requestBody)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testKnownLength_actualBodyTooShort() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, (KB_56 + 1).toLong())
    val provider = createProvider(requestBody)

    val exception = assertThrows(ExecutionException::class.java) { readAll(provider) }
    assertThat(exception).hasCauseThat().isInstanceOf(IOException::class.java)
    assertThat(exception).hasCauseThat().hasMessageThat().contains("The source has been exhausted")
  }

  @Test
  fun testKnownLength_actualBodyTooLong() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, (KB_56 - 1).toLong())
    val provider = createProvider(requestBody)

    val exception = assertThrows(ExecutionException::class.java) { readAll(provider) }
    assertThat(exception).hasCauseThat().isInstanceOf(IOException::class.java)
    assertThat(exception)
      .hasCauseThat()
      .hasMessageThat()
      .contains("Expected ${KB_56 - 1} bytes but got at least $KB_56")
  }

  @Test
  fun testKnownLength_actualBodyTooLongOnChunkBoundary() {
    val content = TestUtils.generateRandomBytesArray(KB_56 + 1)
    val requestBody = TestRequestBody(content, KB_56.toLong())
    val provider = createProvider(requestBody)

    val exception = assertThrows(ExecutionException::class.java) { readAll(provider) }
    assertThat(exception).hasCauseThat().isInstanceOf(IOException::class.java)
    assertThat(exception)
      .hasCauseThat()
      .hasMessageThat()
      .contains("Expected $KB_56 bytes but got at least ${KB_56 + 1}")
  }

  @Test
  fun testUnknownLength_closeSinkAfterWrite() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1, true)
    val provider = createProvider(requestBody)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testKnownLength_closeSinkAfterWrite() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, content.size.toLong(), true)
    val provider = createProvider(requestBody)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testKnownLength_rewindAfterFullRead() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content)
    val provider = createProvider(requestBody)

    assertThat(readAll(provider)).isEqualTo(content)
    rewind(provider)
    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testUnknownLength_rewindAfterFullRead() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1)
    val provider = createProvider(requestBody)

    assertThat(readAll(provider)).isEqualTo(content)
    rewind(provider)
    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testKnownLength_rewindAfterPartialRead() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content)
    val provider = createProvider(requestBody)

    val sink = TestUploadDataSink()
    provider.read(sink, ByteBuffer.allocateDirect(8 * 1024))
    assertThat(sink.waitForCallback()).isFalse()

    rewind(provider)
    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testUnknownLength_rewindAfterPartialRead() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1)
    val provider = createProvider(requestBody)

    val sink = TestUploadDataSink()
    provider.read(sink, ByteBuffer.allocateDirect(8 * 1024))
    assertThat(sink.waitForCallback()).isFalse()

    rewind(provider)
    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testOneShot_rewindFails() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, isOneShot = true)
    val provider = createProvider(requestBody)

    assertThat(readAll(provider)).isEqualTo(content)
    val exception = assertThrows(ExecutionException::class.java) { rewind(provider) }
    assertThat(exception).hasCauseThat().isInstanceOf(UnsupportedOperationException::class.java)
  }

  @Test
  fun testRead_doesNotBlockAndCompletesOnReadTask() {
    val content = TestUtils.generateRandomBytesArray(1024)
    val writeStarted = CountDownLatch(1)
    val allowWrite = CountDownLatch(1)
    val writeThread = AtomicReference<Thread>()
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = content.size.toLong()

        override fun writeTo(sink: BufferedSink) {
          writeThread.set(Thread.currentThread())
          writeStarted.countDown()
          assertThat(allowWrite.await(5, SECONDS)).isTrue()
          sink.write(content)
        }
      }
    val provider = createProvider(requestBody)

    val sink = TestUploadDataSink()
    val byteBuffer = ByteBuffer.allocateDirect(8 * 1024)
    provider.read(sink, byteBuffer)

    // read() must return immediately before writeTo() produces any data.
    assertThat(writeStarted.await(5, SECONDS)).isTrue()
    assertThat(sink.isDone()).isFalse()

    allowWrite.countDown()
    assertThat(sink.waitForCallback()).isFalse()
    assertThat(sink.callbackThread.get()).isSameInstanceAs(writeThread.get())

    byteBuffer.flip()
    val actual = ByteArray(byteBuffer.remaining())
    byteBuffer.get(actual)
    assertThat(actual).isEqualTo(content)
  }

  @Test
  fun testWriteTimeout() {
    val writeInterrupted = CountDownLatch(1)
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 1024L

        override fun writeTo(sink: BufferedSink) {
          try {
            CountDownLatch(1).await()
          } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            writeInterrupted.countDown()
          }
        }
      }
    val provider = createProvider(requestBody, writeTimeoutMillis = 100)

    val sink = TestUploadDataSink()
    provider.read(sink, ByteBuffer.allocateDirect(8 * 1024))

    val exception = assertThrows(ExecutionException::class.java) { sink.waitForCallback() }
    assertThat(exception).hasCauseThat().isInstanceOf(IOException::class.java)
    assertThat(exception.cause).hasCauseThat().isInstanceOf(TimeoutException::class.java)
    assertThat(writeInterrupted.await(5, SECONDS)).isTrue()
  }

  @Test
  fun testWriteTo_throwsException() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 1024L

        override fun writeTo(sink: BufferedSink) {
          throw IOException("Write failed!")
        }
      }
    val provider = createProvider(requestBody)

    val exception = assertThrows(ExecutionException::class.java) { readAll(provider) }
    assertThat(exception).hasCauseThat().isInstanceOf(IOException::class.java)
    assertThat(exception).hasCauseThat().hasMessageThat().isEqualTo("Write failed!")
  }

  @Test
  fun testContentLength_notCalledByProvider() {
    val content = TestUtils.generateRandomBytesArray(1024)
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long =
          throw AssertionError("contentLength() should not be called by RequestBodyConverter")

        override fun writeTo(sink: BufferedSink) {
          sink.write(content)
        }
      }
    val provider = RequestBodyConverter(requestBody, content.size.toLong(), executor, NO_TIMEOUT)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  private fun createProvider(
    requestBody: RequestBody,
    writeTimeoutMillis: Int = NO_TIMEOUT,
  ): RequestBodyConverter =
    RequestBodyConverter(requestBody, requestBody.contentLength(), executor, writeTimeoutMillis)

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
    val callbackThread = AtomicReference<Thread>()

    override fun onReadSucceeded(finalChunk: Boolean) {
      callbackThread.set(Thread.currentThread())
      result.complete(finalChunk)
      rewindResult.completeExceptionally(AssertionError("Unexpected onReadSucceeded"))
    }

    override fun onReadError(exception: Exception) {
      callbackThread.set(Thread.currentThread())
      result.completeExceptionally(exception)
      rewindResult.completeExceptionally(AssertionError("Unexpected onReadError", exception))
    }

    fun isDone(): Boolean = result.isDone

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
    private const val NO_TIMEOUT = 0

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
