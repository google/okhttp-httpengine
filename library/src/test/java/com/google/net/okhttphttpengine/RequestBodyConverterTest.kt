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
import android.net.http.HttpException
import android.net.http.UploadDataProvider
import android.net.http.UploadDataSink
import android.net.http.UrlResponseInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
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
  private val events = LinkedBlockingQueue<Event>()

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
  fun testUnknownLength_emptyBody() {
    val requestBody = TestRequestBody(ByteArray(0), -1)
    val provider = createProvider(requestBody)

    assertThat(readAll(provider)).isEmpty()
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

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().contains("The source has been exhausted")
  }

  @Test
  fun testKnownLength_actualBodyTooLong() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, (KB_56 - 1).toLong())
    val provider = createProvider(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception)
      .hasMessageThat()
      .contains("Expected ${KB_56 - 1} bytes but got at least $KB_56")
    assertThat(exception.suppressed).isEmpty()
  }

  @Test
  fun testKnownLength_actualBodyTooLongOnChunkBoundary() {
    val content = TestUtils.generateRandomBytesArray(KB_56 + 1)
    val requestBody = TestRequestBody(content, KB_56.toLong())
    val provider = createProvider(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception)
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

    rewindAfterPartialRead(provider)
    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testUnknownLength_rewindAfterPartialRead() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1)
    val provider = createProvider(requestBody)

    rewindAfterPartialRead(provider)
    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testRewind_afterUploadFailure_resetsStateAndSucceeds() {
    val content = TestUtils.generateRandomBytesArray(16 * 1024)
    val failFirstAttempt = AtomicBoolean(true)
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = content.size.toLong()

        override fun writeTo(sink: BufferedSink) {
          if (failFirstAttempt.getAndSet(false)) {
            throw IOException("Transient read failure")
          }
          sink.write(content)
        }
      }
    val provider = createProvider(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().isEqualTo("Transient read failure")

    rewind(provider)
    assertThat(readAll(provider)).isEqualTo(content)
  }

  @Test
  fun testOneShot_rewindFails() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, isOneShot = true)
    val provider = createProvider(requestBody)

    assertThat(readAll(provider)).isEqualTo(content)
    val exception = assertThrows(UnsupportedOperationException::class.java) { rewind(provider) }
    assertThat(exception).hasMessageThat().isEqualTo("Body is one-shot")
  }

  @Test
  fun testRewind_isOneShotThrows_propagatesDirectlyWithoutSignalingSink() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16L

        override fun isOneShot(): Boolean = throw IllegalStateException("isOneShot boom")

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(16))
        }
      }
    val provider = createProvider(requestBody)
    val rewindSink = TestUploadDataSink()
    provider.rewind(rewindSink)
    val rewindEvent = events.take() as Event.UploadRewind

    val thrown =
      assertThrows(IllegalStateException::class.java) { provider.handleUploadEvent(rewindEvent) }
    assertThat(thrown).hasMessageThat().isEqualTo("isOneShot boom")
    assertThat(rewindSink.isDone()).isFalse()

    provider.onTerminalEvent()
    val rewindError = assertThrows(IOException::class.java) { rewindSink.waitForRewindCallback() }
    assertThat(rewindError).hasMessageThat().contains("active upload rewind")
  }

  @Test
  fun testSetActiveUploadEvent_rewindFailedOnTerminalEvent() {
    val provider = createProvider(TestRequestBody(ByteArray(16)))
    val rewindSink = TestUploadDataSink()
    provider.rewind(rewindSink)
    val rewindEvent = events.take() as Event.UploadRewind

    provider.setActiveUploadEvent(rewindEvent)
    assertThat(rewindSink.isDone()).isFalse()

    provider.onTerminalEvent()
    val rewindError = assertThrows(IOException::class.java) { rewindSink.waitForRewindCallback() }
    assertThat(rewindError).hasMessageThat().contains("active upload rewind")
    // Subsequent terminal notifications are no-ops.
    provider.onTerminalEvent()
  }

  @Test
  fun testSetActiveUploadEvent_concurrentUpload_throwsIllegalStateException() {
    val provider = createProvider(TestRequestBody(ByteArray(16)))
    val readSink = TestUploadDataSink()
    val rewindSink = TestUploadDataSink()
    provider.read(readSink, ByteBuffer.allocateDirect(16))
    provider.rewind(rewindSink)
    val readEvent = events.take() as Event.UploadRead
    val rewindEvent = events.take() as Event.UploadRewind

    provider.setActiveUploadEvent(readEvent)
    assertThrows(IllegalStateException::class.java) { provider.setActiveUploadEvent(rewindEvent) }
  }

  @Test
  fun testWriteBody_writeToThrowsIOException_propagatesDirectlyWithoutSignalingSink() {
    val expected = IOException("Write failed!")
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 1024L

        override fun writeTo(sink: BufferedSink) {
          throw expected
        }
      }
    val provider = createProvider(requestBody)
    val readSink = TestUploadDataSink()
    provider.read(readSink, ByteBuffer.allocateDirect(64))
    val firstRead = events.take() as Event.UploadRead

    val thrown = assertThrows(IOException::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(thrown).isSameInstanceAs(expected)
    assertThat(readSink.isDone()).isFalse()

    provider.onTerminalEvent()
    assertThrows(IOException::class.java) { readSink.waitForCallback() }
  }

  @Test
  fun testWriteBody_writeToThrowsOutOfMemoryError_propagatesDirectlyWithoutSignalingSink() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16L

        override fun writeTo(sink: BufferedSink) {
          throw OutOfMemoryError("Simulated OOM")
        }
      }
    val provider = createProvider(requestBody)
    val readSink = TestUploadDataSink()
    provider.read(readSink, ByteBuffer.allocateDirect(64))
    val firstRead = events.take() as Event.UploadRead

    val thrown =
      assertThrows(OutOfMemoryError::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("Simulated OOM")
    assertThat(readSink.isDone()).isFalse()

    provider.onTerminalEvent()
    assertThrows(IOException::class.java) { readSink.waitForCallback() }
  }

  @Test
  fun testCallbacksRunOnCallerThread() {
    val content = TestUtils.generateRandomBytesArray(1024)
    val callerThread = Thread.currentThread()
    val writeThread = AtomicReference<Thread>()
    val isOneShotThread = AtomicReference<Thread>()
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = content.size.toLong()

        override fun isOneShot(): Boolean {
          isOneShotThread.set(Thread.currentThread())
          return false
        }

        override fun writeTo(sink: BufferedSink) {
          writeThread.set(Thread.currentThread())
          sink.write(content)
        }
      }
    val provider = createProvider(requestBody)

    val readSink = TestUploadDataSink()
    val byteBuffer = ByteBuffer.allocateDirect(8 * 1024)
    executor.submit { provider.read(readSink, byteBuffer) }.get()

    // read() only enqueued an event; writeTo() has not run yet.
    assertThat(readSink.isDone()).isFalse()
    assertThat(writeThread.get()).isNull()

    val readEvent = events.take() as Event.UploadRead
    assertThat(provider.handleUploadEvent(readEvent)).isNull()

    assertThat(readSink.waitForCallback()).isFalse()
    assertThat(writeThread.get()).isSameInstanceAs(callerThread)
    assertThat(readSink.callbackThread.get()).isSameInstanceAs(callerThread)
    assertThat(callerThread.isInterrupted).isFalse()

    byteBuffer.flip()
    val actual = ByteArray(byteBuffer.remaining())
    byteBuffer.get(actual)
    assertThat(actual).isEqualTo(content)

    val rewindSink = TestUploadDataSink()
    executor.submit { provider.rewind(rewindSink) }.get()
    assertThat(isOneShotThread.get()).isNull()

    val rewindEvent = events.take() as Event.UploadRewind
    assertThat(provider.handleUploadEvent(rewindEvent)).isNull()
    rewindSink.waitForRewindCallback()
    assertThat(isOneShotThread.get()).isSameInstanceAs(callerThread)
    assertThat(rewindSink.callbackThread.get()).isSameInstanceAs(callerThread)
    assertThat(callerThread.isInterrupted).isFalse()
  }

  @Test
  fun testWriteTimeout() {
    val content = TestUtils.generateRandomBytesArray(16 * 1024)
    val requestBody = TestRequestBody(content)
    val provider = createProvider(requestBody, writeTimeoutMillis = 100)

    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead

    // First 8 KiB chunk succeeds, then writeBody() times out waiting for Cronet to request the
    // second 8 KiB chunk.
    val thrown =
      assertThrows(CronetTimeoutException::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(thrown.suppressed).isEmpty()
    assertThat(firstSink.waitForCallback()).isFalse()
    assertThat(Thread.currentThread().isInterrupted).isFalse()
  }

  @Test
  fun testWriteTimeout_writeToSwallowsWriteAndCloseExceptions() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(8 * 1024))
          sink.flush()
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } catch (_: Throwable) {}
          try {
            sink.close()
          } catch (_: Throwable) {}
        }
      }
    val provider = createProvider(requestBody, writeTimeoutMillis = 100)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead

    assertThrows(CronetTimeoutException::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(firstSink.waitForCallback()).isFalse()
  }

  @Test
  fun testWriteTimeout_writeToSwallowsWriteExceptionWithoutClosing_rethrowsCronetTimeoutException() {
    var capturedBufferedSink: BufferedSink? = null
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          capturedBufferedSink = sink
          sink.write(ByteArray(8 * 1024))
          sink.flush()
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } catch (_: Throwable) {
            // Swallow CronetTimeoutException without calling sink.close(); bufferedSink remains
            // open with 8 KiB buffered.
          }
        }
      }
    val provider = createProvider(requestBody, writeTimeoutMillis = 100)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead

    assertThrows(CronetTimeoutException::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(firstSink.waitForCallback()).isFalse()
    assertThat(capturedBufferedSink!!.isOpen).isFalse()
  }

  @Test
  fun testWriteBody_writeFailsAndFinallyClosesQuietlyCatchingIOException_preservesPrimaryException() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(8 * 1024))
          sink.flush()
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } finally {
            try {
              sink.close()
            } catch (_: IOException) {
              // Standard closeQuietly pattern in finally: ignores IOException from close() so the
              // in-flight CronetTimeoutException is not masked.
            }
          }
        }
      }
    val provider = createProvider(requestBody, writeTimeoutMillis = 100)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead

    val thrown =
      assertThrows(CronetTimeoutException::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(thrown.suppressed).isEmpty()
    assertThat(firstSink.waitForCallback()).isFalse()
  }

  @Test
  fun testWriteBody_threadInterruptedWhileWaitingForRead_restoresInterruptFlagAndThrowsTimeout() {
    val firstChunkComplete = CountDownLatch(1)
    val callerThread = Thread.currentThread()
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(8 * 1024))
          sink.flush()
          firstChunkComplete.countDown()
          sink.write(ByteArray(8 * 1024))
          sink.flush()
        }
      }
    val provider = createProvider(requestBody, writeTimeoutMillis = 60_000)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead

    val interrupter = executor.submit {
      assertThat(firstChunkComplete.await(5, SECONDS)).isTrue()
      assertThat(firstSink.waitForCallback()).isFalse()
      callerThread.interrupt()
    }

    try {
      assertThrows(CronetTimeoutException::class.java) { provider.handleUploadEvent(firstRead) }
      assertThat(Thread.interrupted()).isTrue()
    } finally {
      Thread.interrupted()
      interrupter.get()
    }
  }

  @Test
  fun testWriteBody_abortedByEarlyResponseBetweenChunks_evenIfWriteToSwallowsAndRetries() {
    val firstChunkComplete = CountDownLatch(1)
    val earlyResponse = Event.ResponseStarted(TestResponseInfo(413))
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 24 * 1024L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(8 * 1024))
          sink.flush()
          firstChunkComplete.countDown()
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } catch (_: IOException) {
            // Swallow the abort exception and try writing/flushing/closing again.
          }
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } catch (_: IOException) {}
          try {
            sink.close()
          } catch (_: IOException) {}
        }
      }
    val provider = createProvider(requestBody)

    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead

    val responseEnqueued = executor.submit {
      assertThat(firstChunkComplete.await(5, SECONDS)).isTrue()
      assertThat(firstSink.waitForCallback()).isFalse()
      events.add(earlyResponse)
    }

    val returnedEvent = provider.handleUploadEvent(firstRead)
    assertThat(returnedEvent).isSameInstanceAs(earlyResponse)
    responseEnqueued.get()
  }

  @Test
  fun testWriteBody_abortedWhileHoldingOpenSink_doesNotSignalSink() {
    val earlyResponse = Event.ResponseStarted(TestResponseInfo(413))
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } catch (_: IOException) {
            // Swallow abort exception and return normally.
          }
        }
      }
    val provider = createProvider(requestBody)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead
    events.add(earlyResponse)

    val returnedEvent = provider.handleUploadEvent(firstRead)
    assertThat(returnedEvent).isSameInstanceAs(earlyResponse)
    assertThat(firstSink.isDone()).isFalse()

    provider.onTerminalEvent()
    assertThrows(IOException::class.java) { firstSink.waitForCallback() }
  }

  @Test
  fun testWriteBody_concurrentUploadRead_throwsIllegalStateException() {
    val requestBody = TestRequestBody(ByteArray(16 * 1024))
    val provider = createProvider(requestBody)
    val firstSink = TestUploadDataSink()
    val secondSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead
    // Enqueueing a second UploadRead before firstRead completes violates Cronet's single-flight
    // contract and must fail fast.
    provider.read(secondSink, ByteBuffer.allocateDirect(8 * 1024))

    val thrown =
      assertThrows(IllegalStateException::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().contains("Unexpected event during upload")
    assertThat(firstSink.isDone()).isFalse()
    assertThat(secondSink.isDone()).isFalse()
  }

  @Test
  fun testWriteBody_sinkThrowsNonIOExceptionAndUserSwallowsIt_stillRethrows() {
    var initialException: Throwable? = null
    val subsequentExceptions = mutableListOf<Throwable>()
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 8 * 1024L

        override fun writeTo(sink: BufferedSink) {
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } catch (t: Throwable) {
            // Swallow the non-IOException thrown by the sink.
            initialException = t
          }
          try {
            sink.flush()
          } catch (t: Throwable) {
            subsequentExceptions.add(t)
          }
          try {
            sink.close()
          } catch (t: Throwable) {
            subsequentExceptions.add(t)
          }
        }
      }
    val provider = createProvider(requestBody)
    val firstSink = TestUploadDataSink()
    val secondSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead
    provider.read(secondSink, ByteBuffer.allocateDirect(8 * 1024))

    val thrown =
      assertThrows(IllegalStateException::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(thrown).isSameInstanceAs(initialException)
    assertThat(thrown).hasMessageThat().contains("Unexpected event during upload")
    assertThat(subsequentExceptions).hasSize(2)
    for (subsequent in subsequentExceptions) {
      assertThat(subsequent).isInstanceOf(IOException::class.java)
      assertThat(subsequent).hasMessageThat().isEqualTo("Upload already failed")
      assertThat(subsequent).hasCauseThat().isSameInstanceAs(initialException)
    }
    assertThat(firstSink.isDone()).isFalse()
    assertThat(secondSink.isDone()).isFalse()
  }

  @Test
  fun testWriteBody_abortedBetweenLastChunkAndClose_reportsInterruptionInsteadOfCompletingUpload() {
    val earlyResponse = Event.ResponseStarted(TestResponseInfo(413))
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 8 * 1024L

        override fun writeTo(sink: BufferedSink) {
          // Writes all 8 KiB matching contentLength; RequestBodySink holds firstRead uncommitted
          // in activeRead until close() runs.
          sink.write(ByteArray(8 * 1024))
          sink.flush()
          // An interruption event arrives after the last chunk is written, before close().
          events.add(earlyResponse)
        }
      }
    val provider = createProvider(requestBody)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead

    assertThat(provider.handleUploadEvent(firstRead)).isSameInstanceAs(earlyResponse)
    assertThat(firstSink.isDone()).isFalse()

    provider.onTerminalEvent()
    assertThrows(IOException::class.java) { firstSink.waitForCallback() }
  }

  @Test
  fun testWriteBody_abortedDuringImplicitCloseOfSmallBufferedWrite_returnsAbortEvent() {
    val earlyResponse = Event.ResponseStarted(TestResponseInfo(413))
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 100L

        override fun writeTo(sink: BufferedSink) {
          // 100 bytes fit inside RealBufferedSink's 8 KiB buffer, so RequestBodySink is not called
          // during writeTo() at all; the implicit bufferedSink.close() in writeBody() flushes and
          // catches the resulting UploadAbortedException.
          sink.write(ByteArray(100))
        }
      }
    val provider = createProvider(requestBody)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead
    events.add(earlyResponse)

    assertThat(provider.handleUploadEvent(firstRead)).isSameInstanceAs(earlyResponse)
    assertThat(firstSink.isDone()).isFalse()

    provider.onTerminalEvent()
    assertThrows(IOException::class.java) { firstSink.waitForCallback() }
  }

  @Test
  fun testWriteBody_abortedWithQueuedNextReadAndEarlyResponse_doesNotCommitNextReadOrUnderflow() {
    val firstChunkComplete = CountDownLatch(1)
    val secondReadAndResponseQueued = CountDownLatch(1)
    val earlyResponse = Event.ResponseStarted(TestResponseInfo(413))
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(8 * 1024))
          sink.flush()
          firstChunkComplete.countDown()
          assertThat(secondReadAndResponseQueued.await(5, SECONDS)).isTrue()
          // Write fewer than the remaining 8 KiB bytes and return normally; close() must surface
          // the queued 413 response rather than committing secondSink and failing with underflow.
          sink.write(ByteArray(100))
        }
      }
    val provider = createProvider(requestBody)
    val firstSink = TestUploadDataSink()
    val secondSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead

    val cronetQueued = executor.submit {
      assertThat(firstChunkComplete.await(5, SECONDS)).isTrue()
      assertThat(firstSink.waitForCallback()).isFalse()
      provider.read(secondSink, ByteBuffer.allocateDirect(8 * 1024))
      events.add(earlyResponse)
      secondReadAndResponseQueued.countDown()
    }

    assertThat(provider.handleUploadEvent(firstRead)).isSameInstanceAs(earlyResponse)
    cronetQueued.get()
    assertThat(secondSink.isDone()).isFalse()

    provider.onTerminalEvent()
    assertThrows(IOException::class.java) { secondSink.waitForCallback() }
  }

  @Test
  fun testWriteBody_abortedByEarlyRedirect_returnsRedirectBeforeTrailingCanceled() {
    val earlyRedirect = Event.RedirectReceived(TestResponseInfo(303))
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } catch (_: IOException) {}
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } catch (_: IOException) {}
          try {
            sink.close()
          } catch (_: IOException) {}
        }
      }
    val provider = createProvider(requestBody)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead
    // If a trailing Canceled event arrives after RedirectReceived, writeBody() must still return
    // the first non-read event.
    events.add(earlyRedirect)
    events.add(Event.Canceled)

    val returnedEvent = provider.handleUploadEvent(firstRead)
    assertThat(returnedEvent).isSameInstanceAs(earlyRedirect)
    assertThat(firstSink.isDone()).isFalse()
  }

  @Test
  fun testWriteBody_abortedByEarlyResponse_writeToWrapsAbortIOException_propagatesWrappedException() {
    val earlyResponse = Event.ResponseStarted(TestResponseInfo(413))
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } catch (e: IOException) {
            throw IOException("Wrapped abort exception", e)
          }
        }
      }
    val provider = createProvider(requestBody)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead
    events.add(earlyResponse)

    val thrown = assertThrows(IOException::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("Wrapped abort exception")
    assertThat(firstSink.isDone()).isFalse()

    provider.onTerminalEvent()
    assertThrows(IOException::class.java) { firstSink.waitForCallback() }
  }

  @Test
  fun testWriteBody_abortExceptionIncludesEventContextAndCause() {
    val httpFailure = object : HttpException("net::ERR_CONNECTION_RESET", null) {}
    val testCases =
      listOf(
        Triple(
          Event.ResponseStarted(TestResponseInfo(413)),
          "Upload aborted because response started (HTTP 413)",
          null,
        ),
        Triple(
          Event.RedirectReceived(TestResponseInfo(303)),
          "Upload aborted because redirect received (HTTP 303)",
          null,
        ),
        Triple(
          Event.UploadRewind(TestUploadDataSink()),
          "Upload aborted because upload rewind was requested",
          null,
        ),
        Triple(Event.Failed(httpFailure), "Upload aborted because request failed", httpFailure),
        Triple(Event.Canceled, "Upload aborted because request was canceled", null),
      )

    for ((abortEvent, expectedMessage, expectedCause) in testCases) {
      val observedExceptions = mutableListOf<IOException>()
      val requestBody =
        object : RequestBody() {
          override fun contentType(): MediaType? = null

          override fun contentLength(): Long = 16 * 1024L

          override fun writeTo(sink: BufferedSink) {
            try {
              sink.write(ByteArray(8 * 1024))
              sink.flush()
            } catch (e: IOException) {
              observedExceptions.add(e)
            }
            try {
              sink.flush()
            } catch (e: IOException) {
              observedExceptions.add(e)
            }
          }
        }
      val provider = createProvider(requestBody)
      val firstSink = TestUploadDataSink()
      provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
      val firstRead = events.take() as Event.UploadRead
      events.add(abortEvent)

      assertThat(provider.handleUploadEvent(firstRead)).isSameInstanceAs(abortEvent)
      assertThat(observedExceptions).hasSize(2)
      assertThat(observedExceptions[0]).isNotSameInstanceAs(observedExceptions[1])
      for (exception in observedExceptions) {
        assertThat(exception).hasMessageThat().isEqualTo(expectedMessage)
        assertThat(exception).hasCauseThat().isSameInstanceAs(expectedCause)
      }
    }
  }

  @Test
  fun testWriteBody_uncheckedErrorAfterAbort_isNotSwallowed() {
    val firstChunkComplete = CountDownLatch(1)
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(8 * 1024))
          sink.flush()
          firstChunkComplete.countDown()
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } finally {
            throw OutOfMemoryError("OOM in finally")
          }
        }
      }
    val provider = createProvider(requestBody)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead

    val cancelEnqueued = executor.submit {
      assertThat(firstChunkComplete.await(5, SECONDS)).isTrue()
      assertThat(firstSink.waitForCallback()).isFalse()
      events.add(Event.Canceled)
    }

    val error = assertThrows(OutOfMemoryError::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(error).hasMessageThat().isEqualTo("OOM in finally")
    cancelEnqueued.get()
  }

  @Test
  fun testWriteTo_useBlockThrowsFileNotFoundOnFixedLengthBody_preservesPrimaryException() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 1024L

        override fun writeTo(sink: BufferedSink) {
          sink.use { throw FileNotFoundException("missing.bin") }
        }
      }
    val provider = createProvider(requestBody)

    val exception = assertThrows(FileNotFoundException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().isEqualTo("missing.bin")
  }

  @Test
  fun testWriteTo_useBlockThrowsFileNotFoundAfterClosingUnknownLengthBody_rethrowsDirectly() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = -1L

        override fun writeTo(sink: BufferedSink) {
          sink.use {
            // Commits 0-byte chunked body via onReadSucceeded(true).
          }
          events.add(Event.ResponseStarted(TestResponseInfo(200)))
          throw FileNotFoundException("Corrupt input trailer")
        }
      }
    val provider = createProvider(requestBody)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8192))
    val firstRead = events.take() as Event.UploadRead

    val thrown =
      assertThrows(FileNotFoundException::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("Corrupt input trailer")
    assertThat(firstSink.waitForCallback()).isTrue()
  }

  @Test
  fun testWriteTo_javaTryWithResourcesCloseAfterFailureAndAbort_doesNotSelfSuppress() {
    // 1. Overflow failure inside Java try-with-resources style OutputStream close
    val overflowBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 4L

        override fun writeTo(sink: BufferedSink) {
          val out = sink.outputStream()
          var primary: Throwable? = null
          try {
            out.write(ByteArray(16 * 1024))
          } catch (t: Throwable) {
            primary = t
            throw t
          } finally {
            if (primary != null) {
              try {
                out.close()
              } catch (closeEx: Throwable) {
                primary.addSuppressed(closeEx)
              }
            } else {
              out.close()
            }
          }
        }
      }
    val overflowProvider = createProvider(overflowBody)
    val overflowError = assertThrows(IOException::class.java) { readAll(overflowProvider) }
    assertThat(overflowError).hasMessageThat().contains("Expected 4 bytes")

    // 2. Early-response abort inside Java try-with-resources style OutputStream close
    val earlyResponse = Event.ResponseStarted(TestResponseInfo(413))
    val abortBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 32 * 1024L

        override fun writeTo(sink: BufferedSink) {
          val out = sink.outputStream()
          var primary: Throwable? = null
          try {
            out.write(ByteArray(16 * 1024))
          } catch (t: Throwable) {
            primary = t
            throw t
          } finally {
            if (primary != null) {
              try {
                out.close()
              } catch (closeEx: Throwable) {
                primary.addSuppressed(closeEx)
              }
            } else {
              out.close()
            }
          }
        }
      }
    val abortProvider = createProvider(abortBody)
    val firstSink = TestUploadDataSink()
    abortProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = events.take() as Event.UploadRead
    events.add(earlyResponse)

    assertThat(abortProvider.handleUploadEvent(firstRead)).isSameInstanceAs(earlyResponse)
    assertThat(firstSink.isDone()).isFalse()
  }

  @Test
  fun testKnownLength_actualBodyTooShort_writeToClosesSinkAndSwallowsException() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(8 * 1024))
          try {
            sink.close()
          } catch (_: IOException) {
            // Simulate closeQuietly swallowing the body-too-short IOException.
          }
        }
      }
    val provider = createProvider(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().contains("The source has been exhausted")
  }

  @Test
  fun testKnownLength_actualBodyTooLong_writeToSwallowsException() {
    var capturedBufferedSink: BufferedSink? = null
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 8191L

        override fun writeTo(sink: BufferedSink) {
          capturedBufferedSink = sink
          try {
            sink.write(ByteArray(16384))
          } catch (_: IOException) {
            // Swallow the body-too-long IOException without closing sink; bufferedSink still holds
            // the 16 KiB of unflushed bytes.
          }
        }
      }
    val provider = createProvider(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().contains("Expected 8191 bytes but got at least 16384")
    assertThat(capturedBufferedSink!!.isOpen).isFalse()
  }

  @Test
  fun testKnownLength_actualBodyTooLong_writeToSwallowsAndRetriesWritesAndClose() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 8191L

        override fun writeTo(sink: BufferedSink) {
          try {
            sink.write(ByteArray(16384))
          } catch (_: IOException) {}
          try {
            sink.write(ByteArray(100))
            sink.flush()
          } catch (_: IOException) {}
          try {
            sink.close()
          } catch (_: IOException) {}
        }
      }
    val provider = createProvider(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(provider) }
    assertThat(exception).hasMessageThat().contains("Expected 8191 bytes but got at least 16384")
  }

  @Test
  fun testUploadFailureBetweenChunks_throwsImmediatelyWithoutWaitingForNextRead() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16383L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(8192))
          sink.flush()
          // Overflows contentLength on the second chunk while activeRead == null and Cronet never
          // issues a second provider.read().
          sink.write(ByteArray(8192))
          sink.flush()
        }
      }
    val provider = createProvider(requestBody, writeTimeoutMillis = 60_000)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8192))
    val firstRead = events.take() as Event.UploadRead

    val exception = assertThrows(IOException::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(exception).hasMessageThat().contains("Expected 16383 bytes but got at least 16384")
    assertThat(firstSink.waitForCallback()).isFalse()
  }

  @Test
  fun testWriteTo_throwsIOExceptionAfterClosingCompleteBody_rethrowsDirectly() {
    val content = ByteArray(1024)
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = content.size.toLong()

        override fun writeTo(sink: BufferedSink) {
          sink.write(content)
          sink.close()
          throw IOException("Post-close failure")
        }
      }
    val provider = createProvider(requestBody)
    val firstSink = TestUploadDataSink()
    provider.read(firstSink, ByteBuffer.allocateDirect(8192))
    val firstRead = events.take() as Event.UploadRead

    val thrown = assertThrows(IOException::class.java) { provider.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("Post-close failure")
    assertThat(firstSink.waitForCallback()).isFalse()
  }

  @Test
  fun testWriteBody_writeToThrowsWithBufferedBytesOnChunkedBody_doesNotFlushCommitOrBlock() {
    // 1. writeTo() buffers < 8 KiB while firstRead is active and throws: BlackHole must discard the
    // buffered bytes without flushing them to firstRead or committing onReadSucceeded(true).
    var capturedBufferedSink1: BufferedSink? = null
    val body1 =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = -1L

        override fun writeTo(sink: BufferedSink) {
          capturedBufferedSink1 = sink
          sink.write(ByteArray(100))
          throw FileNotFoundException("Disk read failure with buffered bytes")
        }
      }
    val provider1 = createProvider(body1, writeTimeoutMillis = 60_000)
    val firstSink1 = TestUploadDataSink()
    val firstBuffer1 = ByteBuffer.allocateDirect(8 * 1024)
    provider1.read(firstSink1, firstBuffer1)
    val firstRead1 = events.take() as Event.UploadRead

    val thrown1 =
      assertThrows(FileNotFoundException::class.java) { provider1.handleUploadEvent(firstRead1) }
    assertThat(thrown1).hasMessageThat().isEqualTo("Disk read failure with buffered bytes")
    assertThat(thrown1.suppressed).isEmpty()
    assertThat(capturedBufferedSink1!!.isOpen).isFalse()
    assertThat(firstBuffer1.position()).isEqualTo(0)
    assertThat(firstSink1.isDone()).isFalse()

    // 2. writeTo() flushes chunk 1 (leaving activeRead == null), buffers < 8 KiB for chunk 2, and
    // throws: BlackHole must prevent bufferedSink.close() from blocking in obtainActiveRead().
    var capturedBufferedSink2: BufferedSink? = null
    val body2 =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = -1L

        override fun writeTo(sink: BufferedSink) {
          capturedBufferedSink2 = sink
          sink.write(ByteArray(8 * 1024))
          sink.flush()
          sink.write(ByteArray(100))
          throw FileNotFoundException("Disk read failure between chunks")
        }
      }
    val provider2 = createProvider(body2, writeTimeoutMillis = 60_000)
    val firstSink2 = TestUploadDataSink()
    provider2.read(firstSink2, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead2 = events.take() as Event.UploadRead

    val thrown2 =
      assertThrows(FileNotFoundException::class.java) { provider2.handleUploadEvent(firstRead2) }
    assertThat(thrown2).hasMessageThat().isEqualTo("Disk read failure between chunks")
    assertThat(thrown2.suppressed).isEmpty()
    assertThat(capturedBufferedSink2!!.isOpen).isFalse()
    assertThat(firstSink2.waitForCallback()).isFalse()
  }

  @Test
  fun testWriteBody_multipleCloseCallsAreIdempotent_andWriteOrFlushAfterCloseThrows() {
    val content = TestUtils.generateRandomBytesArray(1024)
    val multiCloseBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = content.size.toLong()

        override fun writeTo(sink: BufferedSink) {
          sink.write(content)
          sink.close()
          sink.close()
        }
      }
    assertThat(readAll(createProvider(multiCloseBody))).isEqualTo(content)

    val writeAfterCloseBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = content.size.toLong()

        override fun writeTo(sink: BufferedSink) {
          sink.write(content)
          sink.close()
          sink.writeByte(1)
        }
      }
    val writeAfterCloseError =
      assertThrows(IllegalStateException::class.java) {
        readAll(createProvider(writeAfterCloseBody))
      }
    assertThat(writeAfterCloseError).hasMessageThat().isEqualTo("closed")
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
    val provider = RequestBodyConverter(requestBody, content.size.toLong(), NO_TIMEOUT, events)

    assertThat(readAll(provider)).isEqualTo(content)
  }

  private fun createProvider(
    requestBody: RequestBody,
    writeTimeoutMillis: Long = NO_TIMEOUT,
  ): RequestBodyConverter =
    RequestBodyConverter(requestBody, requestBody.contentLength(), writeTimeoutMillis, events)

  private fun rewind(provider: RequestBodyConverter) {
    val rewindFuture = executor.submit {
      val sink = TestUploadDataSink()
      provider.rewind(sink)
      sink.waitForRewindCallback()
    }
    val event = events.take() as Event.UploadRewind
    assertThat(provider.handleUploadEvent(event)).isNull()
    try {
      rewindFuture.get()
    } catch (e: ExecutionException) {
      throw e.cause!!
    }
  }

  private fun rewindAfterPartialRead(provider: RequestBodyConverter) {
    val cronetFuture = executor.submit {
      val readSink = TestUploadDataSink()
      provider.read(readSink, ByteBuffer.allocateDirect(8 * 1024))
      assertThat(readSink.waitForCallback()).isFalse()

      val rewindSink = TestUploadDataSink()
      provider.rewind(rewindSink)
      rewindSink.waitForRewindCallback()
    }

    val firstRead = events.take() as Event.UploadRead
    val abortEvent = provider.handleUploadEvent(firstRead)
    assertThat(abortEvent).isInstanceOf(Event.UploadRewind::class.java)
    assertThat(provider.handleUploadEvent(abortEvent as Event.UploadRewind)).isNull()
    cronetFuture.get()
  }

  /**
   * Simulates Cronet reading the entire body on [executor] while the calling thread drives
   * [RequestBodyConverter.handleUploadEvent].
   */
  private fun readAll(provider: RequestBodyConverter): ByteArray {
    val canceled = CompletableFuture<Boolean>()
    val cronetFuture =
      executor.submit<ByteArray> {
        val bytes = cronetReadLoop(provider, canceled)
        events.add(Event.Succeeded)
        bytes
      }
    try {
      var nextEvent: Event? = null
      while (true) {
        val event = nextEvent ?: events.take()
        nextEvent = null
        when (event) {
          is Event.Upload -> nextEvent = provider.handleUploadEvent(event)
          is Event.Succeeded,
          is Event.Failed,
          is Event.Canceled -> {
            provider.onTerminalEvent()
            break
          }
          else -> break
        }
      }
    } catch (t: Throwable) {
      // Mirrors waitForResponseHeaders() calling urlRequest.cancel() and draining on upload
      // failure.
      canceled.completeExceptionally(CancellationException("Request canceled"))
      try {
        cronetFuture.get()
      } catch (_: ExecutionException) {}
      while (true) {
        val queued = events.poll() ?: break
        if (queued is Event.Upload) provider.setActiveUploadEvent(queued)
      }
      provider.onTerminalEvent()
      throw t
    }
    return try {
      cronetFuture.get()
    } catch (e: ExecutionException) {
      throw e.cause!!
    }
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

  private class TestResponseInfo(private val statusCode: Int) : UrlResponseInfo() {
    override fun getUrl(): String = "https://example.com"

    override fun getUrlChain(): List<String> = listOf("https://example.com")

    override fun getHttpStatusCode(): Int = statusCode

    override fun getHttpStatusText(): String = ""

    override fun getHeaders(): HeaderBlock =
      object : HeaderBlock() {
        override fun getAsList(): List<Map.Entry<String, String>> = emptyList()

        override fun getAsMap(): Map<String, List<String>> = emptyMap()
      }

    override fun wasCached(): Boolean = false

    override fun getNegotiatedProtocol(): String = "h2"

    override fun getReceivedByteCount(): Long = 0
  }

  private class TestUploadDataSink(
    private val canceled: CompletableFuture<Boolean> = CompletableFuture()
  ) : UploadDataSink() {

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

    fun isDone(): Boolean = result.isDone || rewindResult.isDone

    /** Waits for [onReadSucceeded] to be called and returns the value of `finalChunk`. */
    fun waitForCallback(): Boolean {
      try {
        return CompletableFuture.anyOf(result, canceled).get() as Boolean
      } catch (e: ExecutionException) {
        throw e.cause!!
      }
    }

    override fun onRewindSucceeded() {
      callbackThread.set(Thread.currentThread())
      rewindResult.complete(null)
      result.completeExceptionally(AssertionError("Unexpected onRewindSucceeded"))
    }

    override fun onRewindError(exception: Exception) {
      callbackThread.set(Thread.currentThread())
      rewindResult.completeExceptionally(exception)
      result.completeExceptionally(AssertionError("Unexpected onRewindError", exception))
    }

    fun waitForRewindCallback() {
      try {
        rewindResult.get()
      } catch (e: ExecutionException) {
        throw e.cause!!
      }
    }
  }

  companion object {
    private const val KB_56 = 56 * 1024
    private const val NO_TIMEOUT = 0L

    /** Reads the entire body from the given [UploadDataProvider] and returns it as a byte array. */
    private fun cronetReadLoop(
      uploadDataProvider: UploadDataProvider,
      canceled: CompletableFuture<Boolean>,
    ): ByteArray {
      val buffer = Buffer()
      val byteBuffer = ByteBuffer.allocateDirect(8 * 1024)

      val length = uploadDataProvider.length
      var isFinalChunk = false

      // For chunked uploads (length == -1), read until the final chunk is received.
      // For non-chunked uploads (length != -1), read until buffer size reaches content length.
      while ((length == -1L && !isFinalChunk) || (length != -1L && buffer.size < length)) {
        byteBuffer.clear()

        val sink = TestUploadDataSink(canceled)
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
