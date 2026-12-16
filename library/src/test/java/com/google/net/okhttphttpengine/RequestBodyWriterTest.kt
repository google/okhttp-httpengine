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
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.mockito.Mockito.mock

@RunWith(AndroidJUnit4::class)
@RequiresHttpEngine("Directly uses android.net.http.HttpEngine upload APIs")
class RequestBodyWriterTest {

  @get:Rule val requiresHttpEngine = RequiresHttpEngineRule()

  @get:Rule val globalTimeout = Timeout.seconds(5)

  private lateinit var executor: ExecutorService
  private lateinit var eventQueue: CallbackEventQueue
  private lateinit var uploadDataProvider: CallbackEventQueue.UploadDataProvider

  @Before
  fun setUp() {
    executor = Executors.newSingleThreadExecutor()
    eventQueue = CallbackEventQueue()
    uploadDataProvider = eventQueue.UploadDataProvider(-1)
  }

  @After
  fun tearDown() {
    if (::executor.isInitialized) {
      executor.shutdownNow()
    }
  }

  @Test
  fun testUnknownLength() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1)
    val writer = createWriter(requestBody)

    assertThat(readAll(writer)).isEqualTo(content)
  }

  @Test
  fun testUnknownLength_emptyBody() {
    val requestBody = TestRequestBody(ByteArray(0), -1)
    val writer = createWriter(requestBody)

    assertThat(readAll(writer)).isEmpty()
  }

  @Test
  fun testKnownLength() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content)
    val writer = createWriter(requestBody)

    assertThat(readAll(writer)).isEqualTo(content)
  }

  @Test
  fun testKnownLength_actualBodyTooShort() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, (KB_56 + 1).toLong())
    val writer = createWriter(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(writer) }
    assertThat(exception).hasMessageThat().contains("The source has been exhausted")
  }

  @Test
  fun testKnownLength_actualBodyTooLong() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, (KB_56 - 1).toLong())
    val writer = createWriter(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(writer) }
    assertThat(exception)
      .hasMessageThat()
      .contains("Expected ${KB_56 - 1} bytes but got at least $KB_56")
    assertThat(exception.suppressed).isEmpty()
  }

  @Test
  fun testKnownLength_actualBodyTooLongOnChunkBoundary() {
    val content = TestUtils.generateRandomBytesArray(KB_56 + 1)
    val requestBody = TestRequestBody(content, KB_56.toLong())
    val writer = createWriter(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(writer) }
    assertThat(exception)
      .hasMessageThat()
      .contains("Expected $KB_56 bytes but got at least ${KB_56 + 1}")
  }

  @Test
  fun testUnknownLength_closeSinkAfterWrite() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1, true)
    val writer = createWriter(requestBody)

    assertThat(readAll(writer)).isEqualTo(content)
  }

  @Test
  fun testKnownLength_closeSinkAfterWrite() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, content.size.toLong(), true)
    val writer = createWriter(requestBody)

    assertThat(readAll(writer)).isEqualTo(content)
  }

  @Test
  fun testKnownLength_rewindAfterFullRead() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content)
    val writer = createWriter(requestBody)

    assertThat(readAll(writer)).isEqualTo(content)
    rewind(writer)
    assertThat(readAll(writer)).isEqualTo(content)
  }

  @Test
  fun testUnknownLength_rewindAfterFullRead() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1)
    val writer = createWriter(requestBody)

    assertThat(readAll(writer)).isEqualTo(content)
    rewind(writer)
    assertThat(readAll(writer)).isEqualTo(content)
  }

  @Test
  fun testKnownLength_rewindAfterPartialRead() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content)
    val writer = createWriter(requestBody)

    rewindAfterPartialRead(writer)
    assertThat(readAll(writer)).isEqualTo(content)
  }

  @Test
  fun testUnknownLength_rewindAfterPartialRead() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, -1)
    val writer = createWriter(requestBody)

    rewindAfterPartialRead(writer)
    assertThat(readAll(writer)).isEqualTo(content)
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
    val writer = createWriter(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(writer) }
    assertThat(exception).hasMessageThat().isEqualTo("Transient read failure")

    rewind(writer)
    assertThat(readAll(writer)).isEqualTo(content)
  }

  @Test
  fun testOneShot_rewindFails() {
    val content = TestUtils.generateRandomBytesArray(KB_56)
    val requestBody = TestRequestBody(content, isOneShot = true)
    val writer = createWriter(requestBody)

    assertThat(readAll(writer)).isEqualTo(content)
    val exception = assertThrows(UnsupportedOperationException::class.java) { rewind(writer) }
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
    val writer = createWriter(requestBody)
    val rewindSink = TestUploadDataSink()
    uploadDataProvider.rewind(rewindSink)
    val rewindEvent = eventQueue.takeUninterruptibly() as Event.UploadRewind

    val thrown =
      assertThrows(IllegalStateException::class.java) { writer.handleUploadEvent(rewindEvent) }
    assertThat(thrown).hasMessageThat().isEqualTo("isOneShot boom")
    assertThat(rewindSink.isDone()).isFalse()

    writer.onTerminalEvent()
    val rewindError = assertThrows(IOException::class.java) { rewindSink.waitForRewindCallback() }
    assertThat(rewindError).hasMessageThat().contains("active upload rewind")
  }

  @Test
  fun testSetActiveUploadEvent_rewindFailedOnTerminalEvent() {
    val writer = createWriter(TestRequestBody(ByteArray(16)))
    val rewindSink = TestUploadDataSink()
    uploadDataProvider.rewind(rewindSink)
    val rewindEvent = eventQueue.takeUninterruptibly() as Event.UploadRewind

    writer.setActiveUploadEvent(rewindEvent)
    assertThat(rewindSink.isDone()).isFalse()

    writer.onTerminalEvent()
    val rewindError = assertThrows(IOException::class.java) { rewindSink.waitForRewindCallback() }
    assertThat(rewindError).hasMessageThat().contains("active upload rewind")
    // Subsequent terminal notifications are no-ops.
    writer.onTerminalEvent()
  }

  @Test
  fun testSetActiveUploadEvent_concurrentUpload_throwsIllegalStateException() {
    val writer = createWriter(TestRequestBody(ByteArray(16)))
    val readSink = TestUploadDataSink()
    val rewindSink = TestUploadDataSink()
    uploadDataProvider.read(readSink, ByteBuffer.allocateDirect(16))
    uploadDataProvider.rewind(rewindSink)
    val readEvent = eventQueue.takeUninterruptibly() as Event.UploadRead
    val rewindEvent = eventQueue.takeUninterruptibly() as Event.UploadRewind

    writer.setActiveUploadEvent(readEvent)
    assertThrows(IllegalStateException::class.java) { writer.setActiveUploadEvent(rewindEvent) }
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
    val writer = createWriter(requestBody)
    val readSink = TestUploadDataSink()
    uploadDataProvider.read(readSink, ByteBuffer.allocateDirect(64))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val thrown = assertThrows(IOException::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(thrown).isSameInstanceAs(expected)
    assertThat(readSink.isDone()).isFalse()

    writer.onTerminalEvent()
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
    val writer = createWriter(requestBody)
    val readSink = TestUploadDataSink()
    uploadDataProvider.read(readSink, ByteBuffer.allocateDirect(64))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val thrown = assertThrows(OutOfMemoryError::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("Simulated OOM")
    assertThat(readSink.isDone()).isFalse()

    writer.onTerminalEvent()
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
    val writer = createWriter(requestBody)

    val readSink = TestUploadDataSink()
    val byteBuffer = ByteBuffer.allocateDirect(8 * 1024)
    executor.submit { uploadDataProvider.read(readSink, byteBuffer) }.get()

    // read() only enqueued an event; writeTo() has not run yet.
    assertThat(readSink.isDone()).isFalse()
    assertThat(writeThread.get()).isNull()

    val readEvent = eventQueue.takeUninterruptibly() as Event.UploadRead
    assertThat(writer.handleUploadEvent(readEvent)).isNull()

    assertThat(readSink.waitForCallback()).isFalse()
    assertThat(writeThread.get()).isSameInstanceAs(callerThread)
    assertThat(readSink.callbackThread.get()).isSameInstanceAs(callerThread)
    assertThat(callerThread.isInterrupted).isFalse()

    byteBuffer.flip()
    val actual = ByteArray(byteBuffer.remaining())
    byteBuffer.get(actual)
    assertThat(actual).isEqualTo(content)

    val rewindSink = TestUploadDataSink()
    executor.submit { uploadDataProvider.rewind(rewindSink) }.get()
    assertThat(isOneShotThread.get()).isNull()

    val rewindEvent = eventQueue.takeUninterruptibly() as Event.UploadRewind
    assertThat(writer.handleUploadEvent(rewindEvent)).isNull()
    rewindSink.waitForRewindCallback()
    assertThat(isOneShotThread.get()).isSameInstanceAs(callerThread)
    assertThat(rewindSink.callbackThread.get()).isSameInstanceAs(callerThread)
    assertThat(callerThread.isInterrupted).isFalse()
  }

  @Test
  fun testAwaitingUpload_transitionsAcrossWriteInterruptAndRewind() {
    // 1. Interrupted by HttpEngine (e.g. early response) during write -> awaitingUpload is false.
    val interruptedWriter =
      createWriter(TestRequestBody(TestUtils.generateRandomBytesArray(16 * 1024)))
    assertThat(interruptedWriter.awaitingUpload).isTrue()
    val interruptedSink = TestUploadDataSink()
    uploadDataProvider.read(interruptedSink, ByteBuffer.allocateDirect(8 * 1024))
    val interruptedRead = eventQueue.takeUninterruptibly() as Event.UploadRead
    val responseInfo = TestResponseInfo(413)
    enqueueEvent(Event.ResponseStarted(responseInfo))
    assertThat(interruptedWriter.handleUploadEvent(interruptedRead))
      .isEqualTo(Event.ResponseStarted(responseInfo))
    assertThat(interruptedWriter.awaitingUpload).isFalse()

    // 2. Interrupted mid-upload by UploadRewind after first chunk completes -> awaitingUpload
    // becomes false on writeBody() return, then resets to true on repeatable rewind.
    val rewindWriter = createWriter(TestRequestBody(TestUtils.generateRandomBytesArray(16 * 1024)))
    assertThat(rewindWriter.awaitingUpload).isTrue()
    val rewindSink = TestUploadDataSink()
    val chunk1Sink = TestUploadDataSink()
    val rewindProducer = executor.submit {
      uploadDataProvider.read(chunk1Sink, ByteBuffer.allocateDirect(8 * 1024))
      assertThat(chunk1Sink.waitForCallback()).isFalse()
      uploadDataProvider.rewind(rewindSink)
      rewindSink.waitForRewindCallback()
    }
    val chunk1Read = eventQueue.takeUninterruptibly() as Event.UploadRead
    val rewindEvent = rewindWriter.handleUploadEvent(chunk1Read)
    assertThat(rewindEvent).isEqualTo(Event.UploadRewind(rewindSink))
    assertThat(rewindWriter.awaitingUpload).isFalse()
    assertThat(rewindWriter.handleUploadEvent(rewindEvent as Event.UploadRewind)).isNull()
    assertThat(rewindWriter.awaitingUpload).isTrue()
    rewindProducer.get(5, SECONDS)

    // 3. Normal upload completion -> awaitingUpload becomes false.
    val smallWriter = createWriter(TestRequestBody(ByteArray(16)))
    assertThat(smallWriter.awaitingUpload).isTrue()
    val completeSink = TestUploadDataSink()
    uploadDataProvider.read(completeSink, ByteBuffer.allocateDirect(64))
    val completeRead = eventQueue.takeUninterruptibly() as Event.UploadRead
    assertThat(smallWriter.handleUploadEvent(completeRead)).isNull()
    assertThat(smallWriter.awaitingUpload).isFalse()

    // 4. One-shot rewind fails -> awaitingUpload becomes false.
    val oneShotWriter = createWriter(TestRequestBody(ByteArray(16), isOneShot = true))
    assertThat(oneShotWriter.awaitingUpload).isTrue()
    val oneShotRewindSink = TestUploadDataSink()
    uploadDataProvider.rewind(oneShotRewindSink)
    val oneShotRewind = eventQueue.takeUninterruptibly() as Event.UploadRewind
    assertThat(oneShotWriter.handleUploadEvent(oneShotRewind)).isNull()
    assertThrows(UnsupportedOperationException::class.java) {
      oneShotRewindSink.waitForRewindCallback()
    }
    assertThat(oneShotWriter.awaitingUpload).isFalse()
  }

  @Test
  fun testWriteTimeout() {
    val content = TestUtils.generateRandomBytesArray(16 * 1024)
    val requestBody = TestRequestBody(content)
    val writer = createWriter(requestBody, writeTimeout = 100.milliseconds)

    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    // First 8 KiB chunk succeeds, then writeBody() times out waiting for HttpEngine to request the
    // second 8 KiB chunk.
    val thrown =
      assertThrows(SocketTimeoutException::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(thrown.suppressed).isEmpty()
    assertThat(firstSink.waitForCallback()).isFalse()
    assertThat(Thread.currentThread().isInterrupted).isFalse()
  }

  @Test
  fun testSinkTimeout_reflectsWriteTimeoutMillisAndCanBeOverridden() {
    var observedTimeoutNanos = -1L
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          observedTimeoutNanos = sink.timeout().timeoutNanos()
          sink.timeout().timeout(50, MILLISECONDS)
          sink.write(ByteArray(8 * 1024))
          sink.flush()
          sink.write(ByteArray(8 * 1024))
          sink.flush()
        }
      }
    val writer = createWriter(requestBody, writeTimeout = 10.seconds)

    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    assertThrows(SocketTimeoutException::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(observedTimeoutNanos).isEqualTo(MILLISECONDS.toNanos(10_000))
    assertThat(firstSink.waitForCallback()).isFalse()
  }

  @Test
  fun testSinkTimeout_deadlineExceededWhileActiveReadHeld_failsUpload() {
    val nowNanos = AtomicLong(1_000_000_000L)
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 8 * 1024L

        override fun writeTo(sink: BufferedSink) {
          sink.timeout().deadlineNanoTime(nowNanos.get() - 1L)
          sink.write(ByteArray(8 * 1024))
          sink.flush()
        }
      }
    val writer =
      RequestBodyWriter(
        requestBody,
        requestBody.contentLength(),
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        callTimeout = CallTimeout.NONE,
        clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) },
      )

    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    assertThrows(SocketTimeoutException::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(firstSink.isDone()).isFalse()
  }

  @Test
  fun testCallTimeout_expiresWhileWaitingForNextUploadRead_throwsInterruptedIOException() {
    val call = OkHttpClient().newCall(Request.Builder().url("https://example.test/upload").build())
    call.timeout().timeout(50, MILLISECONDS)
    val content = TestUtils.generateRandomBytesArray(16 * 1024)
    val requestBody = TestRequestBody(content)
    val writer =
      RequestBodyWriter(
        requestBody,
        requestBody.contentLength(),
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        callTimeout = CallTimeout.from(call),
      )

    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val thrown =
      assertThrows(InterruptedIOException::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(firstSink.waitForCallback()).isFalse()
  }

  @Test
  fun testCallTimeout_expiredWhileActiveReadHeld_cancelsCallAndThrows() {
    val nowNanos = AtomicLong(1_000_000_000L)
    val call = OkHttpClient().newCall(Request.Builder().url("https://example.test/upload").build())
    call.timeout().deadlineNanoTime(nowNanos.get() - 1L)
    val requestBody = TestRequestBody(ByteArray(8 * 1024))
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val writer =
      RequestBodyWriter(
        requestBody,
        requestBody.contentLength(),
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        callTimeout = CallTimeout.from(call, clock),
        clock = clock,
      )

    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val thrown =
      assertThrows(InterruptedIOException::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(firstSink.isDone()).isFalse()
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
    val writer = createWriter(requestBody, writeTimeout = 100.milliseconds)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val thrown =
      assertThrows(SocketTimeoutException::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(firstSink.waitForCallback()).isFalse()
  }

  @Test
  fun testWriteTimeout_writeToSwallowsWriteExceptionWithoutClosing_rethrowsSocketTimeoutException() {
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
            // Swallow SocketTimeoutException without calling sink.close(); bufferedSink remains
            // open with 8 KiB buffered.
          }
        }
      }
    val writer = createWriter(requestBody, writeTimeout = 100.milliseconds)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val thrown =
      assertThrows(SocketTimeoutException::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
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
              // in-flight SocketTimeoutException is not masked.
            }
          }
        }
      }
    val writer = createWriter(requestBody, writeTimeout = 100.milliseconds)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val thrown =
      assertThrows(SocketTimeoutException::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(thrown.suppressed).isEmpty()
    assertThat(firstSink.waitForCallback()).isFalse()
  }

  @Test
  fun testWriteBody_threadInterruptedWhileWaitingForRead_restoresInterruptFlagAndThrowsInterruptedIOException() {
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
    val writer = createWriter(requestBody, writeTimeout = 60.seconds)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val interrupter = executor.submit {
      assertThat(firstChunkComplete.await(5, SECONDS)).isTrue()
      assertThat(firstSink.waitForCallback()).isFalse()
      callerThread.interrupt()
    }

    try {
      assertThrows(InterruptedIOException::class.java) { writer.handleUploadEvent(firstRead) }
      assertThat(Thread.interrupted()).isTrue()
    } finally {
      Thread.interrupted()
      interrupter.get()
    }
  }

  @Test
  fun testWriteBody_threadInterruptedWhileActiveReadHeld_doesNotCommitReadAndThrowsInterruptedIOException() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 8 * 1024L

        override fun writeTo(sink: BufferedSink) {
          Thread.currentThread().interrupt()
          try {
            sink.write(ByteArray(8 * 1024))
            sink.flush()
          } catch (_: IOException) {
            // Even if writeTo() swallows InterruptedIOException, writeBody() must rethrow it.
          }
        }
      }
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(16 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    try {
      assertThrows(InterruptedIOException::class.java) { writer.handleUploadEvent(firstRead) }
      assertThat(Thread.interrupted()).isTrue()
      assertThat(firstSink.isDone()).isFalse()
    } finally {
      Thread.interrupted()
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
    val writer = createWriter(requestBody)

    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val responseEnqueued = executor.submit {
      assertThat(firstChunkComplete.await(5, SECONDS)).isTrue()
      assertThat(firstSink.waitForCallback()).isFalse()
      enqueueEvent(earlyResponse)
    }

    val returnedEvent = writer.handleUploadEvent(firstRead)
    assertThat(returnedEvent).isEqualTo(earlyResponse)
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
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead
    enqueueEvent(earlyResponse)

    val returnedEvent = writer.handleUploadEvent(firstRead)
    assertThat(returnedEvent).isEqualTo(earlyResponse)
    assertThat(firstSink.isDone()).isFalse()

    writer.onTerminalEvent()
    assertThrows(IOException::class.java) { firstSink.waitForCallback() }
  }

  @Test
  fun testWriteBody_concurrentUploadRead_throwsIllegalStateException() {
    val requestBody = TestRequestBody(ByteArray(16 * 1024))
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    val secondSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead
    // Enqueueing a second UploadRead before firstRead completes violates HttpEngine's single-flight
    // contract and must fail fast.
    uploadDataProvider.read(secondSink, ByteBuffer.allocateDirect(8 * 1024))

    val thrown =
      assertThrows(IllegalStateException::class.java) { writer.handleUploadEvent(firstRead) }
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
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    val secondSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead
    uploadDataProvider.read(secondSink, ByteBuffer.allocateDirect(8 * 1024))

    val thrown =
      assertThrows(IllegalStateException::class.java) { writer.handleUploadEvent(firstRead) }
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
          enqueueEvent(earlyResponse)
        }
      }
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    assertThat(writer.handleUploadEvent(firstRead)).isEqualTo(earlyResponse)
    assertThat(firstSink.isDone()).isFalse()

    writer.onTerminalEvent()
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
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead
    enqueueEvent(earlyResponse)

    assertThat(writer.handleUploadEvent(firstRead)).isEqualTo(earlyResponse)
    assertThat(firstSink.isDone()).isFalse()

    writer.onTerminalEvent()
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
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    val secondSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val httpEngineQueued = executor.submit {
      assertThat(firstChunkComplete.await(5, SECONDS)).isTrue()
      assertThat(firstSink.waitForCallback()).isFalse()
      uploadDataProvider.read(secondSink, ByteBuffer.allocateDirect(8 * 1024))
      enqueueEvent(earlyResponse)
      secondReadAndResponseQueued.countDown()
    }

    assertThat(writer.handleUploadEvent(firstRead)).isEqualTo(earlyResponse)
    httpEngineQueued.get()
    assertThat(secondSink.isDone()).isFalse()

    writer.onTerminalEvent()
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
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead
    // If a trailing Canceled event arrives after RedirectReceived, writeBody() must still return
    // the first non-read event.
    enqueueEvent(earlyRedirect)
    enqueueEvent(Event.Canceled)

    val returnedEvent = writer.handleUploadEvent(firstRead)
    assertThat(returnedEvent).isEqualTo(earlyRedirect)
    assertThat(firstSink.isDone()).isFalse()
    assertThat(eventQueue.finished).isFalse()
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
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead
    enqueueEvent(earlyResponse)

    val thrown = assertThrows(IOException::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(thrown).hasMessageThat().isEqualTo("Wrapped abort exception")
    assertThat(firstSink.isDone()).isFalse()

    writer.onTerminalEvent()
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
      val writer = createWriter(requestBody)
      val firstSink = TestUploadDataSink()
      uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
      val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead
      enqueueEvent(abortEvent)

      assertThat(writer.handleUploadEvent(firstRead)).isEqualTo(abortEvent)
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
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val cancelEnqueued = executor.submit {
      assertThat(firstChunkComplete.await(5, SECONDS)).isTrue()
      assertThat(firstSink.waitForCallback()).isFalse()
      enqueueEvent(Event.Canceled)
    }

    val error = assertThrows(OutOfMemoryError::class.java) { writer.handleUploadEvent(firstRead) }
    assertThat(error).hasMessageThat().isEqualTo("OOM in finally")
    cancelEnqueued.get()
    assertThat(eventQueue.finished).isTrue()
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
    val writer = createWriter(requestBody)

    val exception = assertThrows(FileNotFoundException::class.java) { readAll(writer) }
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
          enqueueEvent(Event.ResponseStarted(TestResponseInfo(200)))
          throw FileNotFoundException("Corrupt input trailer")
        }
      }
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8192))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val thrown =
      assertThrows(FileNotFoundException::class.java) { writer.handleUploadEvent(firstRead) }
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
    val overflowWriter = createWriter(overflowBody)
    val overflowError = assertThrows(IOException::class.java) { readAll(overflowWriter) }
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
    val abortWriter = createWriter(abortBody)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead
    enqueueEvent(earlyResponse)

    assertThat(abortWriter.handleUploadEvent(firstRead)).isEqualTo(earlyResponse)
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
    val writer = createWriter(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(writer) }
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
    val writer = createWriter(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(writer) }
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
    val writer = createWriter(requestBody)

    val exception = assertThrows(IOException::class.java) { readAll(writer) }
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
          // Overflows contentLength on the second chunk while activeRead == null and HttpEngine
          // never issues a second provider.read().
          sink.write(ByteArray(8192))
          sink.flush()
        }
      }
    val writer = createWriter(requestBody, writeTimeout = 60.seconds)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8192))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val exception = assertThrows(IOException::class.java) { writer.handleUploadEvent(firstRead) }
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
    val writer = createWriter(requestBody)
    val firstSink = TestUploadDataSink()
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(8192))
    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead

    val thrown = assertThrows(IOException::class.java) { writer.handleUploadEvent(firstRead) }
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
    val writer1 = createWriter(body1, writeTimeout = 60.seconds)
    val firstSink1 = TestUploadDataSink()
    val firstBuffer1 = ByteBuffer.allocateDirect(8 * 1024)
    uploadDataProvider.read(firstSink1, firstBuffer1)
    val firstRead1 = eventQueue.takeUninterruptibly() as Event.UploadRead

    val thrown1 =
      assertThrows(FileNotFoundException::class.java) { writer1.handleUploadEvent(firstRead1) }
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
    val writer2 = createWriter(body2, writeTimeout = 60.seconds)
    val firstSink2 = TestUploadDataSink()
    uploadDataProvider.read(firstSink2, ByteBuffer.allocateDirect(8 * 1024))
    val firstRead2 = eventQueue.takeUninterruptibly() as Event.UploadRead

    val thrown2 =
      assertThrows(FileNotFoundException::class.java) { writer2.handleUploadEvent(firstRead2) }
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
    assertThat(readAll(createWriter(multiCloseBody))).isEqualTo(content)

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
      assertThrows(IllegalStateException::class.java) { readAll(createWriter(writeAfterCloseBody)) }
    assertThat(writeAfterCloseError).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testContentLength_notCalledByWriterOrProvider() {
    val content = TestUtils.generateRandomBytesArray(1024)
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long =
          throw AssertionError("contentLength() should not be called by RequestBodyWriter")

        override fun writeTo(sink: BufferedSink) {
          sink.write(content)
        }
      }
    val writer = createWriter(requestBody, contentLength = content.size.toLong())

    assertThat(readAll(writer)).isEqualTo(content)
  }

  @Test
  fun testWriteZeroLengthBody_emptyWrite_invokesWriteToOnCallerThreadAndClosesSink() {
    val callerThread = Thread.currentThread()
    val writeCount = AtomicInteger()
    val writeThread = AtomicReference<Thread>()
    var capturedSink: BufferedSink? = null
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          writeCount.incrementAndGet()
          writeThread.set(Thread.currentThread())
          capturedSink = sink
          assertThat(sink.isOpen).isTrue()
        }
      }

    RequestBodyWriter.writeZeroLengthBody(requestBody, Duration.INFINITE)

    assertThat(writeCount.get()).isEqualTo(1)
    assertThat(writeThread.get()).isSameInstanceAs(callerThread)
    assertThat(capturedSink!!.isOpen).isFalse()
  }

  @Test
  fun testWriteZeroLengthBody_writeZeroBytesAndFlush_succeeds() {
    val writeCount = AtomicInteger()
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          writeCount.incrementAndGet()
          sink.write(ByteArray(0))
          sink.write(ByteString.EMPTY)
          sink.write(Buffer(), 0L)
          sink.outputStream().write(ByteArray(0))
          sink.flush()
        }
      }

    RequestBodyWriter.writeZeroLengthBody(requestBody, Duration.INFINITE)

    assertThat(writeCount.get()).isEqualTo(1)
  }

  @Test
  fun testWriteZeroLengthBody_multipleCloseCallsAreIdempotent_andWriteOrFlushAfterCloseThrows() {
    val multiCloseBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.close()
          sink.close()
        }
      }
    RequestBodyWriter.writeZeroLengthBody(multiCloseBody, Duration.INFINITE)

    val writeAfterCloseBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.close()
          sink.writeByte(1)
        }
      }
    val writeAfterCloseError =
      assertThrows(IllegalStateException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(writeAfterCloseBody, Duration.INFINITE)
      }
    assertThat(writeAfterCloseError).hasMessageThat().isEqualTo("closed")

    val flushAfterCloseBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.close()
          sink.flush()
        }
      }
    val flushAfterCloseError =
      assertThrows(IllegalStateException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(flushAfterCloseBody, Duration.INFINITE)
      }
    assertThat(flushAfterCloseError).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testWriteZeroLengthBody_writesBufferedBytesWithoutFlush_throwsProtocolException() {
    var capturedSink: BufferedSink? = null
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          capturedSink = sink
          sink.writeUtf8("x")
        }
      }

    val exception =
      assertThrows(ProtocolException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(requestBody, Duration.INFINITE)
      }
    assertThat(exception).hasMessageThat().isEqualTo("expected 0 bytes but received 1")
    assertThat(exception.suppressed).isEmpty()
    assertThat(capturedSink!!.isOpen).isFalse()
  }

  @Test
  fun testWriteZeroLengthBody_writesLargeNonZeroBytes_throwsProtocolExceptionImmediately() {
    val reachedAfterWrite = AtomicBoolean(false)
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(16 * 1024))
          reachedAfterWrite.set(true)
        }
      }

    val exception =
      assertThrows(ProtocolException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(requestBody, Duration.INFINITE)
      }
    assertThat(exception).hasMessageThat().isEqualTo("expected 0 bytes but received 16384")
    assertThat(reachedAfterWrite.get()).isFalse()
  }

  @Test
  fun testWriteZeroLengthBody_writesViaOutputStreamOrDirectBuffer_throwsProtocolException() {
    val outputStreamBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.outputStream().write(byteArrayOf(1, 2, 3))
        }
      }
    val outputStreamEx =
      assertThrows(ProtocolException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(outputStreamBody, Duration.INFINITE)
      }
    assertThat(outputStreamEx).hasMessageThat().isEqualTo("expected 0 bytes but received 3")

    val directBufferBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.buffer.writeUtf8("ab")
        }
      }
    val directBufferEx =
      assertThrows(ProtocolException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(directBufferBody, Duration.INFINITE)
      }
    assertThat(directBufferEx).hasMessageThat().isEqualTo("expected 0 bytes but received 2")
  }

  @Test
  fun testWriteZeroLengthBody_writesNonZeroBytesAndSwallowsFlushException_stillThrowsOnClose() {
    var capturedSink: BufferedSink? = null
    val swallowOnFlushBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          capturedSink = sink
          try {
            sink.writeUtf8("hello")
            sink.flush()
          } catch (_: IOException) {}
        }
      }
    val flushEx =
      assertThrows(ProtocolException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(swallowOnFlushBody, Duration.INFINITE)
      }
    assertThat(flushEx).hasMessageThat().isEqualTo("expected 0 bytes but received 5")
    assertThat(capturedSink!!.isOpen).isFalse()
  }

  @Test
  fun testWriteZeroLengthBody_javaTryWithResourcesOverflow_doesNotSelfSuppress() {
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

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

    val thrown =
      assertThrows(ProtocolException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(requestBody, Duration.INFINITE)
      }
    assertThat(thrown).hasMessageThat().isEqualTo("expected 0 bytes but received 16384")
  }

  @Test
  fun testWriteZeroLengthBody_writeToThrowsExceptions_propagatesDirectlyWithoutMasking() {
    // 1. IOException thrown with buffered bytes propagates without being masked, while closing the
    //    sink records the unexpected buffered write as a suppressed ProtocolException.
    val expectedIo = FileNotFoundException("Disk read failed")
    var capturedSink: BufferedSink? = null
    val bufferedThrowBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          capturedSink = sink
          sink.writeUtf8("buffered")
          throw expectedIo
        }
      }
    val thrownIo =
      assertThrows(FileNotFoundException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(bufferedThrowBody, Duration.INFINITE)
      }
    assertThat(thrownIo).isSameInstanceAs(expectedIo)
    assertThat(thrownIo.suppressed).hasLength(1)
    assertThat(thrownIo.suppressed[0]).isInstanceOf(ProtocolException::class.java)
    assertThat(thrownIo.suppressed[0]).hasMessageThat().isEqualTo("expected 0 bytes but received 8")
    assertThat(capturedSink!!.isOpen).isFalse()

    // 2. IOException thrown after closing sink propagates directly.
    val postCloseBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.close()
          throw IOException("Post-close failure")
        }
      }
    val thrownPostClose =
      assertThrows(IOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(postCloseBody, Duration.INFINITE)
      }
    assertThat(thrownPostClose).hasMessageThat().isEqualTo("Post-close failure")

    // 3. Unchecked Error propagates directly.
    val errorBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          throw OutOfMemoryError("Simulated OOM")
        }
      }
    val thrownError =
      assertThrows(OutOfMemoryError::class.java) {
        RequestBodyWriter.writeZeroLengthBody(errorBody, Duration.INFINITE)
      }
    assertThat(thrownError).hasMessageThat().isEqualTo("Simulated OOM")
  }

  @Test
  fun testWriteZeroLengthBody_canceled_throwsCanceled() {
    // 1. Already canceled before writeZeroLengthBody: writeTo() is not invoked.
    val preCanceledWrites = AtomicInteger()
    val preCanceledBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          preCanceledWrites.incrementAndGet()
        }
      }
    val preCanceledEx =
      assertThrows(IOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(
          preCanceledBody,
          Duration.INFINITE,
          isCanceled = { true },
        )
      }
    assertThat(preCanceledEx).hasMessageThat().isEqualTo("Canceled")
    assertThat(preCanceledWrites.get()).isEqualTo(0)

    // 2. Canceled during writeTo without closing sink.
    val canceled1 = AtomicBoolean(false)
    val body1 =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          canceled1.set(true)
        }
      }
    val ex1 =
      assertThrows(IOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(body1, Duration.INFINITE, isCanceled = canceled1::get)
      }
    assertThat(ex1).hasMessageThat().isEqualTo("Canceled")

    // 3. Canceled after explicitly closing sink inside writeTo.
    val canceled2 = AtomicBoolean(false)
    val body2 =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.close()
          canceled2.set(true)
        }
      }
    val ex2 =
      assertThrows(IOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(body2, Duration.INFINITE, isCanceled = canceled2::get)
      }
    assertThat(ex2).hasMessageThat().isEqualTo("Canceled")

    // 4. Canceled during writeTo and writeTo swallows flush IOException.
    val canceled3 = AtomicBoolean(false)
    val body3 =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          canceled3.set(true)
          try {
            sink.flush()
          } catch (_: IOException) {}
        }
      }
    val ex3 =
      assertThrows(IOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(body3, Duration.INFINITE, isCanceled = canceled3::get)
      }
    assertThat(ex3).hasMessageThat().isEqualTo("Canceled")
  }

  @Test
  fun testWriteZeroLengthBody_threadInterrupted_throwsInterruptedIOExceptionAndPreservesFlag() {
    // 1. Already interrupted before writeZeroLengthBody: writeTo() is not invoked.
    val preInterruptWrites = AtomicInteger()
    val preInterruptBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          preInterruptWrites.incrementAndGet()
        }
      }
    try {
      Thread.currentThread().interrupt()
      assertThrows(InterruptedIOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(preInterruptBody, Duration.INFINITE)
      }
      assertThat(Thread.interrupted()).isTrue()
      assertThat(preInterruptWrites.get()).isEqualTo(0)
    } finally {
      Thread.interrupted()
    }

    // 2. Interrupted during writeTo without closing sink.
    val interruptInWriteBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          Thread.currentThread().interrupt()
        }
      }
    try {
      assertThrows(InterruptedIOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(interruptInWriteBody, Duration.INFINITE)
      }
      assertThat(Thread.interrupted()).isTrue()
    } finally {
      Thread.interrupted()
    }

    // 3. Interrupted after explicitly closing sink inside writeTo.
    val interruptAfterCloseBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.close()
          Thread.currentThread().interrupt()
        }
      }
    try {
      assertThrows(InterruptedIOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(interruptAfterCloseBody, Duration.INFINITE)
      }
      assertThat(Thread.interrupted()).isTrue()
    } finally {
      Thread.interrupted()
    }

    // 4. Interrupted during writeTo and writeTo swallows InterruptedIOException from flush().
    val interruptSwallowedBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          Thread.currentThread().interrupt()
          try {
            sink.flush()
          } catch (_: IOException) {}
        }
      }
    try {
      assertThrows(InterruptedIOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(interruptSwallowedBody, Duration.INFINITE)
      }
      assertThat(Thread.interrupted()).isTrue()
    } finally {
      Thread.interrupted()
    }
  }

  @Test
  fun testWriteZeroLengthBody_timeoutReflectsWriteTimeout() {
    var observedTimeoutNanos = -1L
    var observedHasDeadline = true
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          observedTimeoutNanos = sink.timeout().timeoutNanos()
          observedHasDeadline = sink.timeout().hasDeadline()
        }
      }

    RequestBodyWriter.writeZeroLengthBody(requestBody, writeTimeout = 1234.milliseconds)

    assertThat(observedTimeoutNanos).isEqualTo(MILLISECONDS.toNanos(1234L))
    assertThat(observedHasDeadline).isFalse()

    observedTimeoutNanos = -1L
    observedHasDeadline = true
    RequestBodyWriter.writeZeroLengthBody(requestBody, writeTimeout = Duration.INFINITE)

    assertThat(observedTimeoutNanos).isEqualTo(0L)
    assertThat(observedHasDeadline).isFalse()

    assertThrows(IllegalArgumentException::class.java) {
      RequestBodyWriter.writeZeroLengthBody(requestBody, writeTimeout = Duration.ZERO)
    }
    assertThrows(IllegalArgumentException::class.java) {
      RequestBodyWriter.writeZeroLengthBody(requestBody, writeTimeout = (-1).milliseconds)
    }
  }

  @Test
  fun testWriteZeroLengthBody_expiredDeadline_throwsSocketTimeoutException() {
    val nowNanos = AtomicLong(1_000L)
    val fakeClock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }

    // 1. Future (non-expired) deadline succeeds.
    val validDeadlineBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.timeout().deadlineNanoTime(nowNanos.get() + 1L)
          sink.flush()
        }
      }
    RequestBodyWriter.writeZeroLengthBody(validDeadlineBody, Duration.INFINITE, clock = fakeClock)

    // 2. Expired deadline set in writeTo() without closing sink throws on close.
    val expiredWithoutCloseBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.timeout().deadlineNanoTime(nowNanos.get())
        }
      }
    val ex1 =
      assertThrows(SocketTimeoutException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(
          expiredWithoutCloseBody,
          Duration.INFINITE,
          clock = fakeClock,
        )
      }
    assertThat(ex1).hasMessageThat().isEqualTo("timeout")

    // 3. Expired deadline throws on flush() and still throws if writeTo() swallows it.
    var flushThrewTimeout = false
    val expiredOnFlushBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.timeout().deadlineNanoTime(nowNanos.get() - 1L)
          try {
            sink.flush()
          } catch (e: SocketTimeoutException) {
            flushThrewTimeout = e.message == "timeout"
          }
        }
      }
    val ex2 =
      assertThrows(SocketTimeoutException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(
          expiredOnFlushBody,
          Duration.INFINITE,
          clock = fakeClock,
        )
      }
    assertThat(flushThrewTimeout).isTrue()
    assertThat(ex2).hasMessageThat().isEqualTo("timeout")

    // 4. Deadline expiring after explicitly closing sink inside writeTo() throws after return.
    val expiredAfterCloseBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.timeout().deadlineNanoTime(nowNanos.get() + 10L)
          sink.close()
          nowNanos.addAndGet(10L)
        }
      }
    val ex3 =
      assertThrows(SocketTimeoutException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(
          expiredAfterCloseBody,
          Duration.INFINITE,
          clock = fakeClock,
        )
      }
    assertThat(ex3).hasMessageThat().isEqualTo("timeout")
  }

  @Test
  fun testWriteZeroLengthBody_expiredCallTimeout_cancelsCallAndThrowsInterruptedIOException() {
    val nowNanos = AtomicLong(1_000_000_000L)
    val fakeClock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }

    // 1. Already expired before writeZeroLengthBody: writeTo() is not invoked, call is canceled,
    //    and CallTimeout takes precedence over isCanceled().
    val preExpiredWrites = AtomicInteger()
    val preExpiredBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          preExpiredWrites.incrementAndGet()
        }
      }
    val preExpiredCall =
      OkHttpClient().newCall(Request.Builder().url("https://example.test/zero").build())
    preExpiredCall.timeout().deadlineNanoTime(nowNanos.get() - 1L)
    val preExpiredEx =
      assertThrows(InterruptedIOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(
          preExpiredBody,
          Duration.INFINITE,
          isCanceled = { true },
          callTimeout = CallTimeout.from(preExpiredCall, fakeClock),
          clock = fakeClock,
        )
      }
    assertThat(preExpiredEx).isNotInstanceOf(SocketTimeoutException::class.java)
    assertThat(preExpiredEx).hasMessageThat().isEqualTo("timeout")
    assertThat(preExpiredCall.isCanceled()).isTrue()
    assertThat(preExpiredWrites.get()).isEqualTo(0)

    // 2. CallTimeout expires during writeTo() (even if writeTo() swallows flush() exception and
    //    sink.timeout() deadline also expired): cancels call and throws InterruptedIOException.
    val inWriteCall =
      OkHttpClient().newCall(Request.Builder().url("https://example.test/zero").build())
    inWriteCall.timeout().deadlineNanoTime(nowNanos.get() + 10L)
    val inWriteBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.timeout().deadlineNanoTime(nowNanos.get() + 10L)
          nowNanos.addAndGet(10L)
          try {
            sink.flush()
          } catch (_: IOException) {}
        }
      }
    val inWriteEx =
      assertThrows(InterruptedIOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(
          inWriteBody,
          Duration.INFINITE,
          isCanceled = inWriteCall::isCanceled,
          callTimeout = CallTimeout.from(inWriteCall, fakeClock),
          clock = fakeClock,
        )
      }
    assertThat(inWriteEx).isNotInstanceOf(SocketTimeoutException::class.java)
    assertThat(inWriteEx).hasMessageThat().isEqualTo("timeout")
    assertThat(inWriteCall.isCanceled()).isTrue()

    // 3. CallTimeout expires after explicit sink.close() inside writeTo(): throws after return.
    val afterCloseCall =
      OkHttpClient().newCall(Request.Builder().url("https://example.test/zero").build())
    afterCloseCall.timeout().deadlineNanoTime(nowNanos.get() + 10L)
    val afterCloseBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.close()
          nowNanos.addAndGet(10L)
        }
      }
    val afterCloseEx =
      assertThrows(InterruptedIOException::class.java) {
        RequestBodyWriter.writeZeroLengthBody(
          afterCloseBody,
          Duration.INFINITE,
          isCanceled = afterCloseCall::isCanceled,
          callTimeout = CallTimeout.from(afterCloseCall, fakeClock),
          clock = fakeClock,
        )
      }
    assertThat(afterCloseEx).isNotInstanceOf(SocketTimeoutException::class.java)
    assertThat(afterCloseEx).hasMessageThat().isEqualTo("timeout")
    assertThat(afterCloseCall.isCanceled()).isTrue()
  }

  @Test
  fun testWriteZeroLengthBody_doesNotCallContentLength() {
    val writeCalled = AtomicBoolean(false)
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long =
          throw AssertionError("contentLength() should not be called by writeZeroLengthBody")

        override fun writeTo(sink: BufferedSink) {
          writeCalled.set(true)
        }
      }

    RequestBodyWriter.writeZeroLengthBody(requestBody, Duration.INFINITE)

    assertThat(writeCalled.get()).isTrue()
  }

  private fun createWriter(
    requestBody: RequestBody,
    writeTimeout: Duration = Duration.INFINITE,
    contentLength: Long = requestBody.contentLength(),
  ): RequestBodyWriter {
    uploadDataProvider = eventQueue.UploadDataProvider(contentLength)
    return RequestBodyWriter(requestBody, contentLength, writeTimeout, eventQueue, CallTimeout.NONE)
  }

  private fun enqueueEvent(event: Event) {
    when (event) {
      is Event.UploadRead -> uploadDataProvider.read(event.sink, event.buffer)
      is Event.UploadRewind -> uploadDataProvider.rewind(event.sink)
      is Event.ResponseStarted -> eventQueue.onResponseStarted(dummyUrlRequest, event.info)
      is Event.RedirectReceived ->
        eventQueue.onRedirectReceived(dummyUrlRequest, event.info, "https://example.com")
      Event.ReadCompleted ->
        eventQueue.onReadCompleted(dummyUrlRequest, TestResponseInfo(200), ByteBuffer.allocate(0))
      Event.Succeeded -> eventQueue.onSucceeded(dummyUrlRequest, TestResponseInfo(200))
      is Event.Failed -> eventQueue.onFailed(dummyUrlRequest, null, event.exception)
      Event.Canceled -> eventQueue.onCanceled(dummyUrlRequest, null)
    }
  }

  private fun rewind(writer: RequestBodyWriter) {
    val rewindFuture = executor.submit {
      val sink = TestUploadDataSink()
      uploadDataProvider.rewind(sink)
      sink.waitForRewindCallback()
    }
    val event = eventQueue.takeUninterruptibly() as Event.UploadRewind
    assertThat(writer.handleUploadEvent(event)).isNull()
    try {
      rewindFuture.get()
    } catch (e: ExecutionException) {
      throw e.cause!!
    }
  }

  private fun rewindAfterPartialRead(writer: RequestBodyWriter) {
    val httpEngineFuture = executor.submit {
      val readSink = TestUploadDataSink()
      uploadDataProvider.read(readSink, ByteBuffer.allocateDirect(8 * 1024))
      assertThat(readSink.waitForCallback()).isFalse()

      val rewindSink = TestUploadDataSink()
      uploadDataProvider.rewind(rewindSink)
      rewindSink.waitForRewindCallback()
    }

    val firstRead = eventQueue.takeUninterruptibly() as Event.UploadRead
    val abortEvent = writer.handleUploadEvent(firstRead)
    assertThat(abortEvent).isInstanceOf(Event.UploadRewind::class.java)
    assertThat(writer.handleUploadEvent(abortEvent as Event.UploadRewind)).isNull()
    httpEngineFuture.get()
  }

  /**
   * Simulates HttpEngine reading the entire body on [executor] while the calling thread drives
   * [RequestBodyWriter.handleUploadEvent].
   */
  private fun readAll(writer: RequestBodyWriter): ByteArray {
    val canceled = CompletableFuture<Boolean>()
    val httpEngineFuture =
      executor.submit<ByteArray> {
        val bytes = httpEngineReadLoop(uploadDataProvider, canceled)
        enqueueEvent(Event.Succeeded)
        bytes
      }
    try {
      var nextEvent: Event? = null
      while (true) {
        val event = nextEvent ?: eventQueue.takeUninterruptibly()
        nextEvent = null
        when (event) {
          is Event.Upload -> nextEvent = writer.handleUploadEvent(event)
          is Event.Succeeded,
          is Event.Failed,
          is Event.Canceled -> {
            writer.onTerminalEvent()
            break
          }
          else -> break
        }
      }
    } catch (t: Throwable) {
      // Mirrors execute() calling urlRequest.cancel() and draining on upload failure.
      canceled.completeExceptionally(CancellationException("Request canceled"))
      try {
        httpEngineFuture.get()
      } catch (_: ExecutionException) {}
      while (true) {
        val queued = eventQueue.poll() ?: break
        if (queued is Event.Upload) writer.setActiveUploadEvent(queued)
      }
      writer.onTerminalEvent()
      throw t
    }
    return try {
      httpEngineFuture.get()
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

    // Lazy so loading RequestBodyWriterTest on devices without HttpEngine does not initialize
    // android.net.http.UrlRequest before RequiresHttpEngineRule skips the test.
    private val dummyUrlRequest: UrlRequest by lazy { mock(UrlRequest::class.java) }

    /** Reads the entire body from the given [UploadDataProvider] and returns it as a byte array. */
    private fun httpEngineReadLoop(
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
