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

import android.net.http.CallbackException
import android.net.http.HeaderBlock
import android.net.http.HttpException
import android.net.http.NetworkException
import android.net.http.UploadDataSink
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import okio.buffer
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.mockito.Mockito.mock

@RunWith(AndroidJUnit4::class)
@RequiresHttpEngine("Directly uses android.net.http.UrlResponseInfo and UploadDataSink")
class RequestRunnerTest {

  @get:Rule val requiresHttpEngine = RequiresHttpEngineRule()

  @get:Rule val globalTimeout = Timeout.seconds(10)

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
  fun execute_failedWithHostnameNotResolved_throwsUnknownHostException() {
    val runner = newErrorMappingRunner()
    val failure = FakeNetworkException(NetworkException.ERROR_HOSTNAME_NOT_RESOLVED, "dns failed")
    eventQueue.onFailed(dummyUrlRequest, null, failure)

    val thrown = assertThrows(UnknownHostException::class.java) { runner.execute() }

    assertThat(thrown).hasMessageThat().isEqualTo("dns failed")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  @Test
  fun execute_failedWithConnectionRefused_throwsConnectException() {
    val runner = newErrorMappingRunner()
    val failure = FakeNetworkException(NetworkException.ERROR_CONNECTION_REFUSED, "refused")
    eventQueue.onFailed(dummyUrlRequest, null, failure)

    val thrown = assertThrows(ConnectException::class.java) { runner.execute() }

    assertThat(thrown).hasMessageThat().isEqualTo("refused")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  @Test
  fun execute_failedWithOther_throwsIOExceptionWithOriginalCause() {
    val runner = newErrorMappingRunner()
    val failure = FakeNetworkException(NetworkException.ERROR_OTHER, "net::ERR_CERT_INVALID")
    eventQueue.onFailed(dummyUrlRequest, null, failure)

    val thrown = assertThrows(IOException::class.java) { runner.execute() }

    assertThat(thrown.javaClass).isEqualTo(IOException::class.java)
    assertThat(thrown).hasMessageThat().isEqualTo("net::ERR_CERT_INVALID")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  @Test
  fun execute_failedWithCallbackException_throwsIOExceptionPreservingCauseChain() {
    val runner = newErrorMappingRunner()
    val rootCause = UnsupportedOperationException("Body is one-shot")
    val failure = FakeCallbackException("Exception received from UploadDataProvider", rootCause)
    eventQueue.onFailed(dummyUrlRequest, null, failure)

    val thrown = assertThrows(IOException::class.java) { runner.execute() }

    assertThat(thrown.javaClass).isEqualTo(IOException::class.java)
    assertThat(thrown).hasMessageThat().isEqualTo("Exception received from UploadDataProvider")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
    assertThat(thrown.cause).hasCauseThat().isSameInstanceAs(rootCause)
  }

  @Test
  fun bodyRead_failedWithConnectionReset_throwsSocketException() {
    val runner = newErrorMappingRunner()
    val responseInfo = FakeResponseInfo(200)
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val (_, source) = runner.execute()

    val failure = FakeNetworkException(NetworkException.ERROR_CONNECTION_RESET, "reset mid-body")
    eventQueue.onFailed(dummyUrlRequest, responseInfo, failure)

    val thrown = assertThrows(SocketException::class.java) { source.read(Buffer(), 1024) }

    assertThat(thrown.javaClass).isEqualTo(SocketException::class.java)
    assertThat(thrown).hasMessageThat().isEqualTo("reset mid-body")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  @Test
  fun bodyRead_failedWithTimedOut_throwsSocketTimeoutException() {
    val runner = newErrorMappingRunner()
    val responseInfo = FakeResponseInfo(200)
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val (_, source) = runner.execute()

    val failure = FakeNetworkException(NetworkException.ERROR_TIMED_OUT, "timed out mid-body")
    eventQueue.onFailed(dummyUrlRequest, responseInfo, failure)

    val thrown = assertThrows(SocketTimeoutException::class.java) { source.read(Buffer(), 1024) }

    assertThat(thrown).hasMessageThat().isEqualTo("timed out mid-body")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  @Test
  fun bodyRead_failedWithOther_throwsIOExceptionWithOriginalCause() {
    val runner = newErrorMappingRunner()
    val responseInfo = FakeResponseInfo(200)
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val (_, source) = runner.execute()

    val failure =
      FakeNetworkException(NetworkException.ERROR_OTHER, "net::ERR_CONTENT_LENGTH_MISMATCH")
    eventQueue.onFailed(dummyUrlRequest, responseInfo, failure)

    val thrown = assertThrows(IOException::class.java) { source.read(Buffer(), 1024) }

    assertThat(thrown.javaClass).isEqualTo(IOException::class.java)
    assertThat(thrown).hasMessageThat().isEqualTo("net::ERR_CONTENT_LENGTH_MISMATCH")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  @Test
  fun testExecute_noBody_timesOutWaitingForResponseHeaders() {
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 50.milliseconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    assertThrows(SocketTimeoutException::class.java) { runner.execute() }
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testExecute_noBody_zeroReadTimeout_waitsForDelayedHeaders() {
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    val responseInfo = FakeResponseInfo(200)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = Duration.INFINITE,
        writeTimeout = 50.milliseconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val producer = executor.submit {
      Thread.sleep(100)
      eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    }

    val (info, source) = runner.execute()
    try {
      assertThat(info).isSameInstanceAs(responseInfo)
      assertThat(fakeRequest.cancelCount.get()).isEqualTo(0)
    } finally {
      source.close()
      producer.get()
    }
  }

  @Test
  fun testExecute_withBody_timesOutWaitingForFirstUploadReadUsingWriteTimeout() {
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    val body = fixedBody("hello")
    val writer =
      RequestBodyWriter(body, body.contentLength(), 50.milliseconds, eventQueue, CallTimeout.NONE)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 50.milliseconds,
        eventQueue = eventQueue,
        requestBodyWriter = writer,
        callTimeout = CallTimeout.NONE,
      )

    assertThrows(SocketTimeoutException::class.java) { runner.execute() }
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testExecute_withBody_waitsForResponseHeadersUsingReadTimeoutAfterUploadCompletes() {
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    val body = fixedBody("hello")
    val writer =
      RequestBodyWriter(body, body.contentLength(), 10.seconds, eventQueue, CallTimeout.NONE)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 50.milliseconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = writer,
        callTimeout = CallTimeout.NONE,
      )

    val uploadSink = FakeUploadDataSink()
    uploadDataProvider.read(uploadSink, ByteBuffer.allocateDirect(64))

    // Upload finishes immediately, then response headers never arrive -> readTimeout (50ms) fires.
    assertThrows(SocketTimeoutException::class.java) { runner.execute() }
    assertThat(uploadSink.readSucceeded.get()).isTrue()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testExecute_withBody_afterUploadRewind_waitsForNextUploadReadUsingWriteTimeout() {
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    val body = fixedBody("hello")
    val writer =
      RequestBodyWriter(body, body.contentLength(), 50.milliseconds, eventQueue, CallTimeout.NONE)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 50.milliseconds,
        eventQueue = eventQueue,
        requestBodyWriter = writer,
        callTimeout = CallTimeout.NONE,
      )

    val rewindSink = FakeUploadDataSink()
    val firstSink =
      FakeUploadDataSink(onReadSucceededCallback = { uploadDataProvider.rewind(rewindSink) })
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(64))

    // First upload completes, HttpEngine requests rewind, then stalls before the rewound
    // UploadRead -> writeTimeout (50ms) fires instead of readTimeout (10s).
    assertThrows(SocketTimeoutException::class.java) { runner.execute() }
    assertThat(firstSink.readSucceeded.get()).isTrue()
    assertThat(rewindSink.rewindSucceeded.get()).isTrue()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
  }

  @Test
  fun testExecute_withOneShotBody_afterUploadRewind_waitsForFailureUsingReadTimeout() {
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    val body = fixedBody("hello", isOneShot = true)
    val writer =
      RequestBodyWriter(body, body.contentLength(), 10.seconds, eventQueue, CallTimeout.NONE)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 50.milliseconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = writer,
        callTimeout = CallTimeout.NONE,
      )

    val rewindSink = FakeUploadDataSink()
    val firstSink =
      FakeUploadDataSink(onReadSucceededCallback = { uploadDataProvider.rewind(rewindSink) })
    uploadDataProvider.read(firstSink, ByteBuffer.allocateDirect(64))

    // First upload completes, HttpEngine requests rewind, RequestBodyWriter fails the rewind
    // because the body is one-shot (next expected event is Failed, not UploadRead), then HttpEngine
    // stalls -> readTimeout (50ms) fires instead of writeTimeout (10s).
    assertThrows(SocketTimeoutException::class.java) { runner.execute() }
    assertThat(firstSink.readSucceeded.get()).isTrue()
    assertThat(rewindSink.rewindSucceeded.get()).isFalse()
    assertThat(rewindSink.rewindError.get()).isInstanceOf(UnsupportedOperationException::class.java)
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
  }

  @Test
  fun testBodySource_timeout_reflectsReadTimeoutAndCanBeOverridden() {
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (_, source) = runner.execute()
    source.use {
      assertThat(source.timeout().timeoutNanos()).isEqualTo(MILLISECONDS.toNanos(10_000))
      assertThat(source.timeout().hasDeadline()).isFalse()

      // Shorten the per-read timeout dynamically via Source.timeout().
      source.timeout().timeout(50, MILLISECONDS)
      assertThrows(SocketTimeoutException::class.java) { source.read(Buffer(), 16) }
      assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    }
  }

  @Test
  fun testBodySource_timeout_clearTimeoutDisablesReadTimeout() {
    val readStarted = CountDownLatch(1)
    var producerFuture: Future<*>? = null
    val responseInfo = FakeResponseInfo(200)
    val fakeRequest =
      FakeUrlRequestHandle(eventQueue) { buffer ->
        readStarted.countDown()
        producerFuture = executor.submit {
          Thread.sleep(120)
          buffer.put("ok".toByteArray(UTF_8))
          eventQueue.onReadCompleted(dummyUrlRequest, responseInfo, buffer)
        }
      }
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 30.milliseconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (_, source) = runner.execute()
    try {
      source.use {
        source.timeout().clearTimeout()
        assertThat(source.timeout().timeoutNanos()).isEqualTo(0L)

        val sink = Buffer()
        assertThat(source.read(sink, 16)).isEqualTo(2L)
        assertThat(readStarted.await(5, SECONDS)).isTrue()
        assertThat(sink.readUtf8()).isEqualTo("ok")
      }
    } finally {
      producerFuture?.get(5, SECONDS)
    }
  }

  @Test
  fun testBodySource_timeout_deadlineExceededWithBufferedData_cancelsAndThrows() {
    val nowNanos = AtomicLong(1_000_000_000L)
    val responseInfo = FakeResponseInfo(200)
    val fakeRequest =
      FakeUrlRequestHandle(eventQueue) { buffer ->
        buffer.put("0123456789abcdef".toByteArray(UTF_8))
        eventQueue.onReadCompleted(dummyUrlRequest, responseInfo, buffer)
      }
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
        clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) },
      )

    val (_, source) = runner.execute()
    val bodySource = source as RequestRunner.HttpEngineBodySource
    source.timeout().deadlineNanoTime(nowNanos.get() + MILLISECONDS.toNanos(100))

    // First read fills the internal 32 KiB direct buffer and consumes only 4 bytes.
    val firstChunk = Buffer()
    assertThat(source.read(firstChunk, 4)).isEqualTo(4L)
    assertThat(firstChunk.readUtf8()).isEqualTo("0123")

    // Advance clock past the source deadline while 12 bytes remain buffered.
    nowNanos.addAndGet(MILLISECONDS.toNanos(100))
    val firstError = assertThrows(SocketTimeoutException::class.java) { source.read(Buffer(), 4) }
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(bodySource.buffer).isNull()

    // Before close(), subsequent reads throw IOException wrapping the original failure.
    val postTimeoutRead = assertThrows(IOException::class.java) { source.read(Buffer(), 4) }
    assertThat(postTimeoutRead).hasCauseThat().isSameInstanceAs(firstError)

    // Calling close() after failure does not re-cancel and transitions to closed.
    source.close()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    val postCloseRead = assertThrows(IllegalStateException::class.java) { source.read(Buffer(), 4) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testBodySource_timeout_deadlineLimitsBlockingRead() {
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (_, source) = runner.execute()
    source.use {
      source.timeout().deadline(50, MILLISECONDS)
      assertThrows(SocketTimeoutException::class.java) { source.buffer().readByte() }
      assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    }
  }

  @Test
  fun testBodySource_close_releasesBufferAndCancelsRequest() {
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (_, source) = runner.execute()
    val bodySource = source as RequestRunner.HttpEngineBodySource
    assertThat(bodySource.buffer).isNotNull()

    bodySource.close()
    assertThat(bodySource.buffer).isNull()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()

    // Calling close() a second time is idempotent.
    bodySource.close()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)

    val postCloseRead =
      assertThrows(IllegalStateException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testBodySource_eof_releasesBuffer() {
    val responseInfo = FakeResponseInfo(200)
    val fakeRequest =
      FakeUrlRequestHandle(eventQueue) { eventQueue.onSucceeded(dummyUrlRequest, responseInfo) }
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (_, source) = runner.execute()
    val bodySource = source as RequestRunner.HttpEngineBodySource
    assertThat(bodySource.read(Buffer(), 16)).isEqualTo(-1L)
    assertThat(bodySource.buffer).isNull()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(0)

    // Repeated reads after normal EOF continue returning -1 until close() is called.
    assertThat(bodySource.read(Buffer(), 16)).isEqualTo(-1L)
    bodySource.close()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(0)

    // After close() is called following normal EOF, subsequent reads throw "closed".
    val postCloseRead =
      assertThrows(IllegalStateException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testBodySource_failed_releasesBufferExitsWatcherAndSubsequentReadThrowsIOExceptionThenClosed() {
    val call = newCall()
    call.timeout().timeout(80, MILLISECONDS)
    val responseInfo = FakeResponseInfo(200)
    val httpException = HttpException("net::ERR_CONNECTION_RESET", null)
    val fakeRequest =
      FakeUrlRequestHandle(eventQueue) { eventQueue.onFailed(dummyUrlRequest, null, httpException) }
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call),
      )

    val (_, source) = runner.execute()
    val bodySource = source as RequestRunner.HttpEngineBodySource
    val firstError = assertThrows(IOException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(firstError).hasCauseThat().isSameInstanceAs(httpException)
    assertThat(bodySource.buffer).isNull()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(0)
    assertThat(eventQueue.finished).isTrue()

    // Wait past the original callTimeout to verify callTimeoutWatcher.exit() ran on failure.
    Thread.sleep(150)
    assertThat(call.isCanceled()).isFalse()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(0)

    val postFailureRead = assertThrows(IOException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postFailureRead).hasCauseThat().isSameInstanceAs(firstError)

    bodySource.close()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(0)
    val postCloseRead =
      assertThrows(IllegalStateException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testBodySource_canceled_releasesBufferAndSubsequentReadThrowsIOExceptionThenClosed() {
    val responseInfo = FakeResponseInfo(200)
    val fakeRequest =
      FakeUrlRequestHandle(eventQueue) { eventQueue.onCanceled(dummyUrlRequest, null) }
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (_, source) = runner.execute()
    val bodySource = source as RequestRunner.HttpEngineBodySource
    val thrown = assertThrows(IOException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(thrown).hasMessageThat().isEqualTo("The request was canceled!")
    assertThat(bodySource.buffer).isNull()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(0)
    assertThat(eventQueue.finished).isTrue()

    val postCancelRead = assertThrows(IOException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postCancelRead).hasCauseThat().isSameInstanceAs(thrown)

    bodySource.close()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(0)
    val postCloseRead =
      assertThrows(IllegalStateException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testBodySource_timeoutRacingWithSucceededDuringDrain_subsequentReadThrowsIOExceptionThenClosed() {
    val responseInfo = FakeResponseInfo(200)
    val fakeRequest =
      FakeUrlRequestHandle(
        eventQueue = eventQueue,
        // Simulate HttpEngine concurrently delivering Event.Succeeded while cancelAndDrain()
        // drains the queue after a read timeout.
        onCancel = { eventQueue.onSucceeded(dummyUrlRequest, responseInfo) },
      )
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 30.milliseconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (_, source) = runner.execute()
    val bodySource = source as RequestRunner.HttpEngineBodySource
    val firstError =
      assertThrows(SocketTimeoutException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(bodySource.buffer).isNull()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()

    // Even though Event.Succeeded arrived during drain, repeat read() must throw IOException (not
    // return -1 or throw IllegalStateException).
    val postTimeoutRead = assertThrows(IOException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postTimeoutRead).hasCauseThat().isSameInstanceAs(firstError)

    bodySource.close()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    val postCloseRead =
      assertThrows(IllegalStateException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testBodySource_interruptedWithBufferedData_subsequentReadThrowsIOExceptionThenClosed() {
    val responseInfo = FakeResponseInfo(200)
    val fakeRequest =
      FakeUrlRequestHandle(eventQueue) { buffer ->
        buffer.put("0123456789abcdef".toByteArray(UTF_8))
        eventQueue.onReadCompleted(dummyUrlRequest, responseInfo, buffer)
      }
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (_, source) = runner.execute()
    val bodySource = source as RequestRunner.HttpEngineBodySource
    val firstChunk = Buffer()
    assertThat(bodySource.read(firstChunk, 4)).isEqualTo(4L)
    assertThat(firstChunk.readUtf8()).isEqualTo("0123")

    val firstError =
      try {
        Thread.currentThread().interrupt()
        assertThrows(InterruptedIOException::class.java) { bodySource.read(Buffer(), 4) }
      } finally {
        assertThat(Thread.interrupted()).isTrue()
      }
    assertThat(firstError).hasMessageThat().isEqualTo("interrupted")
    assertThat(bodySource.buffer).isNull()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()

    // Even after clearing the interrupt flag, repeat read() before close() throws IOException.
    val postInterruptRead = assertThrows(IOException::class.java) { bodySource.read(Buffer(), 4) }
    assertThat(postInterruptRead).hasCauseThat().isSameInstanceAs(firstError)

    bodySource.close()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    val postCloseRead =
      assertThrows(IllegalStateException::class.java) { bodySource.read(Buffer(), 4) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testBodySource_interruptedDuringBlockingRead_subsequentReadThrowsIOExceptionThenClosed() {
    val readStarted = CountDownLatch(1)
    val fakeRequest = FakeUrlRequestHandle(eventQueue) { readStarted.countDown() }
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (_, source) = runner.execute()
    val bodySource = source as RequestRunner.HttpEngineBodySource
    val callerThread = Thread.currentThread()
    val interrupter = executor.submit {
      assertThat(readStarted.await(5, SECONDS)).isTrue()
      callerThread.interrupt()
    }

    val firstError =
      try {
        assertThrows(InterruptedIOException::class.java) { bodySource.read(Buffer(), 16) }
      } finally {
        assertThat(Thread.interrupted()).isTrue()
      }
    interrupter.get(5, SECONDS)
    assertThat(firstError).hasMessageThat().isEqualTo("interrupted")
    assertThat(bodySource.buffer).isNull()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()

    val postInterruptRead = assertThrows(IOException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postInterruptRead).hasCauseThat().isSameInstanceAs(firstError)

    bodySource.close()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    val postCloseRead =
      assertThrows(IllegalStateException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testBodySource_unexpectedRuntimeFailure_releasesBufferAndSubsequentReadThrowsIOExceptionThenClosed() {
    val runtimeFailure = IllegalStateException("unexpected engine failure")
    val fakeRequest = FakeUrlRequestHandle(eventQueue) { throw runtimeFailure }
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (_, source) = runner.execute()
    val bodySource = source as RequestRunner.HttpEngineBodySource
    val thrown = assertThrows(IllegalStateException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(thrown).isSameInstanceAs(runtimeFailure)
    assertThat(bodySource.buffer).isNull()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()

    val postFailureRead = assertThrows(IOException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postFailureRead).hasCauseThat().isSameInstanceAs(runtimeFailure)

    bodySource.close()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    val postCloseRead =
      assertThrows(IllegalStateException::class.java) { bodySource.read(Buffer(), 16) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testBodySource_bufferedSourceAndInputStream_postErrorThrowsIOExceptionThenClosedThrowsISE() {
    val httpException = HttpException("net::ERR_CONNECTION_RESET", null)
    val fakeRequest =
      FakeUrlRequestHandle(eventQueue) { eventQueue.onFailed(dummyUrlRequest, null, httpException) }
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (_, source) = runner.execute()
    val bufferedSource = source.buffer()
    val firstError = assertThrows(IOException::class.java) { bufferedSource.read(Buffer(), 16) }
    assertThat(firstError).hasCauseThat().isSameInstanceAs(httpException)

    // Subsequent reads via BufferedSource or InputStream before close() throw IOException, not ISE.
    val postErrorRead = assertThrows(IOException::class.java) { bufferedSource.read(Buffer(), 16) }
    assertThat(postErrorRead).hasCauseThat().isSameInstanceAs(firstError)
    val postErrorStreamRead =
      assertThrows(IOException::class.java) { bufferedSource.inputStream().read() }
    assertThat(postErrorStreamRead).hasCauseThat().isSameInstanceAs(firstError)

    bufferedSource.close()
    val postCloseRead =
      assertThrows(IllegalStateException::class.java) { bufferedSource.read(Buffer(), 16) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testCallTimeout_expiresWhileWaitingForResponseHeaders_cancelsCallAndThrows() {
    val call = newCall()
    call.timeout().timeout(50, MILLISECONDS)
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call),
      )

    val thrown = assertThrows(InterruptedIOException::class.java) { runner.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
  }

  @Test
  fun testCallTimeout_alreadyExpiredBeforeExecute_failsImmediately() {
    val nowNanos = AtomicLong(10_000L)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val call = newCall()
    call.timeout().deadlineNanoTime(10_000L)
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call, clock),
        clock = clock,
      )

    val thrown = assertThrows(InterruptedIOException::class.java) { runner.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
  }

  @Test
  fun testCallTimeout_preHeaderFailedAfterExpiry_cancelsCallAndThrowsTimeoutWithCause() {
    val nowNanos = AtomicLong(1_000L)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val call = newCall()
    call.timeout().deadlineNanoTime(2_000L)
    val callTimeout = CallTimeout.from(call, clock)
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    val httpException = HttpException("net::ERR_CONNECTION_RESET", null)
    val uploadSink =
      FakeUploadDataSink(
        onReadSucceededCallback = { eventQueue.onFailed(dummyUrlRequest, null, httpException) }
      )
    val body =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun writeTo(sink: BufferedSink) {
          sink.writeUtf8("chunk")
          sink.flush()
          try {
            sink.close()
          } finally {
            // Simulate Call.timeout() elapsing right as Event.Failed arrives via nextEvent.
            nowNanos.set(5_000L)
          }
        }
      }
    val writer =
      RequestBodyWriter(body, body.contentLength(), 10.seconds, eventQueue, callTimeout, clock)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = writer,
        callTimeout = callTimeout,
        clock = clock,
      )
    uploadDataProvider.read(uploadSink, ByteBuffer.allocateDirect(64))

    val thrown = assertThrows(InterruptedIOException::class.java) { runner.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(thrown.cause).isInstanceOf(IOException::class.java)
    assertThat(thrown.cause?.cause).isSameInstanceAs(httpException)
    assertThat(call.isCanceled()).isTrue()
  }

  @Test
  fun testCallTimeout_preHeaderCanceledAfterExpiry_cancelsCallAndThrowsTimeout() {
    val nowNanos = AtomicLong(1_000L)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val call = newCall()
    call.timeout().deadlineNanoTime(2_000L)
    val callTimeout = CallTimeout.from(call, clock)
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    val uploadSink =
      FakeUploadDataSink(onReadSucceededCallback = { eventQueue.onCanceled(dummyUrlRequest, null) })
    val body =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun writeTo(sink: BufferedSink) {
          sink.writeUtf8("chunk")
          sink.flush()
          try {
            sink.close()
          } finally {
            // Simulate Call.timeout() elapsing right as Event.Canceled arrives via nextEvent.
            nowNanos.set(5_000L)
          }
        }
      }
    val writer =
      RequestBodyWriter(body, body.contentLength(), 10.seconds, eventQueue, callTimeout, clock)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = writer,
        callTimeout = callTimeout,
        clock = clock,
      )
    uploadDataProvider.read(uploadSink, ByteBuffer.allocateDirect(64))

    val thrown = assertThrows(InterruptedIOException::class.java) { runner.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(thrown.cause).isNull()
    assertThat(call.isCanceled()).isTrue()
  }

  @Test
  fun testCallTimeout_expiresWhileReadingResponseBody_throwsInterruptedIOException() {
    val call = newCall()
    call.timeout().timeout(50, MILLISECONDS)
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call),
      )

    val (_, source) = runner.execute()
    val bodySource = source as RequestRunner.HttpEngineBodySource
    val thrown = assertThrows(InterruptedIOException::class.java) { source.read(Buffer(), 16) }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(bodySource.buffer).isNull()
    assertThat(eventQueue.finished).isTrue()
    // Both the async CallTimeout watcher and fillBuffer() cleanup may invoke cancel().
    val cancelsBeforeClose = fakeRequest.cancelCount.get()
    assertThat(cancelsBeforeClose).isAtLeast(1)

    val postTimeoutRead = assertThrows(IOException::class.java) { source.read(Buffer(), 16) }
    assertThat(postTimeoutRead).hasCauseThat().isSameInstanceAs(thrown)

    source.close()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(cancelsBeforeClose)
    val postCloseRead =
      assertThrows(IllegalStateException::class.java) { source.read(Buffer(), 16) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testCallTimeout_expiresWhilePausedWithBufferedData_cancelsRequestAndThrowsOnNextRead() {
    val call = newCall()
    call.timeout().timeout(80, MILLISECONDS)
    val requestCanceled = CountDownLatch(1)
    val responseInfo = FakeResponseInfo(200)
    val fakeRequest =
      FakeUrlRequestHandle(
        eventQueue = eventQueue,
        onRead = { buffer ->
          buffer.put("0123456789abcdef".toByteArray(UTF_8))
          eventQueue.onReadCompleted(dummyUrlRequest, responseInfo, buffer)
        },
        onCancel = {
          requestCanceled.countDown()
          eventQueue.onCanceled(dummyUrlRequest, null)
        },
      )
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call),
      )

    val (_, source) = runner.execute()
    val bodySource = source as RequestRunner.HttpEngineBodySource
    val firstChunk = Buffer()
    assertThat(source.read(firstChunk, 4)).isEqualTo(4L)
    assertThat(firstChunk.readUtf8()).isEqualTo("0123")

    // Wait for the async CallTimeout watcher to fire while paused between reads.
    assertThat(requestCanceled.await(5, SECONDS)).isTrue()
    assertThat(call.isCanceled()).isTrue()

    // Even though 12 bytes remain buffered locally, the next read must fail with timeout.
    val thrown = assertThrows(InterruptedIOException::class.java) { source.read(Buffer(), 4) }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(bodySource.buffer).isNull()
    assertThat(eventQueue.finished).isTrue()
    val cancelsBeforeClose = fakeRequest.cancelCount.get()

    val postTimeoutRead = assertThrows(IOException::class.java) { source.read(Buffer(), 4) }
    assertThat(postTimeoutRead).hasCauseThat().isSameInstanceAs(thrown)

    source.close()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(cancelsBeforeClose)
    val postCloseRead = assertThrows(IllegalStateException::class.java) { source.read(Buffer(), 4) }
    assertThat(postCloseRead).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testCallTimeout_shorterReadTimeoutWinsWithSocketTimeoutException() {
    val call = newCall()
    call.timeout().timeout(10, SECONDS)
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 40.milliseconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call),
      )

    val (_, source) = runner.execute()
    source.use {
      assertThrows(SocketTimeoutException::class.java) { source.read(Buffer(), 16) }
      assertThat(call.isCanceled()).isFalse()
      assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    }
  }

  @Test
  fun testCallTimeout_manualCancelBeforeExpiry_throwsCanceledNotTimeout() {
    val call = newCall()
    call.timeout().timeout(10, SECONDS)
    val fakeRequest =
      FakeUrlRequestHandle(eventQueue) { eventQueue.onCanceled(dummyUrlRequest, null) }
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call),
      )

    val (_, source) = runner.execute()
    source.use {
      val thrown = assertThrows(IOException::class.java) { source.read(Buffer(), 16) }
      assertThat(thrown).isNotInstanceOf(InterruptedIOException::class.java)
      assertThat(thrown).hasMessageThat().contains("canceled")
    }
  }

  @Test
  fun testCallTimeout_eofBeforeExpiryThenLateReadAndClose_doesNotTimeOut() {
    val nowNanos = AtomicLong(1_000_000_000L)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val call = newCall()
    call.timeout().deadlineNanoTime(nowNanos.get() + SECONDS.toNanos(10))
    val responseInfo = FakeResponseInfo(200)
    var reads = 0
    val fakeRequest =
      FakeUrlRequestHandle(eventQueue) { buffer ->
        if (reads++ == 0) {
          buffer.put("done".toByteArray(UTF_8))
          eventQueue.onReadCompleted(dummyUrlRequest, responseInfo, buffer)
        } else {
          eventQueue.onSucceeded(dummyUrlRequest, responseInfo)
        }
      }
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call, clock),
        clock = clock,
      )

    val (_, source) = runner.execute()
    val body = Buffer()
    assertThat(source.read(body, 16)).isEqualTo(4L)
    assertThat(body.readUtf8()).isEqualTo("done")
    assertThat(source.read(body, 16)).isEqualTo(-1L)

    // Advance past the original call deadline after EOF; subsequent EOF read and close succeed.
    nowNanos.addAndGet(SECONDS.toNanos(20))
    assertThat(source.read(body, 16)).isEqualTo(-1L)
    source.close()
    assertThat(call.isCanceled()).isFalse()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(0)
  }

  @Test
  fun testConnectTimeout_stuckInConnectingStatus_cancelsAndDrainsRequest() {
    val fakeRequest =
      FakeUrlRequestHandle(
        eventQueue = eventQueue,
        onGetStatus = { onStatus -> onStatus(UrlRequest.Status.CONNECTING) },
      )
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 50.milliseconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    assertThrows(SocketTimeoutException::class.java) { runner.execute() }
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(2)
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testExecute_bodySourceConstruction_eventListenerThrowsOnExpiredCallTimeout_cancelsAndDrains() {
    val nowNanos = AtomicLong(1_000L)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val call = newCall()
    call.timeout().deadlineNanoTime(2_000L)
    val listenerFailure = RuntimeException("listener canceled failed")
    call.addEventListener(
      object : EventListener() {
        override fun canceled(call: Call) {
          throw listenerFailure
        }
      }
    )
    val callTimeout = CallTimeout.from(call, clock)
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    val uploadSink = FakeUploadDataSink()
    val body =
      object : RequestBody() {
        private val bytes = "hello".toByteArray(UTF_8)

        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = bytes.size.toLong()

        override fun writeTo(sink: BufferedSink) {
          sink.write(bytes)
          sink.flush()
          eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
          try {
            sink.close()
          } finally {
            // Simulate Call.timeout() elapsing right before HttpEngineBodySource starts its
            // watcher.
            nowNanos.set(5_000L)
          }
        }
      }
    val writer =
      RequestBodyWriter(body, body.contentLength(), 10.seconds, eventQueue, callTimeout, clock)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = writer,
        callTimeout = callTimeout,
        clock = clock,
      )
    uploadDataProvider.read(uploadSink, ByteBuffer.allocateDirect(64))

    val thrown = assertThrows(RuntimeException::class.java) { runner.execute() }
    assertThat(thrown).isSameInstanceAs(listenerFailure)
    assertThat(thrown.suppressed).isEmpty()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()
    assertThat(uploadSink.readError.get()).isInstanceOf(IOException::class.java)
  }

  @Test
  fun testExecute_bodySourceConstruction_cancelAndDrainThrows_attachesSuppressed() {
    val nowNanos = AtomicLong(1_000L)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val call = newCall()
    call.timeout().deadlineNanoTime(2_000L)
    val listenerFailure = RuntimeException("listener canceled failed")
    call.addEventListener(
      object : EventListener() {
        override fun canceled(call: Call) {
          throw listenerFailure
        }
      }
    )
    val callTimeout = CallTimeout.from(call, clock)
    val cancelFailure = IllegalStateException("urlRequest cancel failed")
    val fakeRequest = FakeUrlRequestHandle(eventQueue, onCancel = { throw cancelFailure })
    val uploadSink = FakeUploadDataSink()
    val body =
      object : RequestBody() {
        private val bytes = "hello".toByteArray(UTF_8)

        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = bytes.size.toLong()

        override fun writeTo(sink: BufferedSink) {
          sink.write(bytes)
          sink.flush()
          eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
          try {
            sink.close()
          } finally {
            nowNanos.set(5_000L)
          }
        }
      }
    val writer =
      RequestBodyWriter(body, body.contentLength(), 10.seconds, eventQueue, callTimeout, clock)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = writer,
        callTimeout = callTimeout,
        clock = clock,
      )
    uploadDataProvider.read(uploadSink, ByteBuffer.allocateDirect(64))

    val thrown = assertThrows(RuntimeException::class.java) { runner.execute() }
    assertThat(thrown).isSameInstanceAs(listenerFailure)
    assertThat(thrown.suppressed.toList()).containsExactly(cancelFailure)
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(uploadSink.readError.get()).isInstanceOf(IOException::class.java)
  }

  @Test
  fun testExecute_bodySourceConstruction_bufferAllocationOom_cancelsAndDrainsWithoutStartingWatcher() {
    val call = newCall()
    call.timeout().timeout(80, MILLISECONDS)
    val watcherCanceled = CountDownLatch(1)
    call.addEventListener(
      object : EventListener() {
        override fun canceled(call: Call) {
          watcherCanceled.countDown()
        }
      }
    )
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val oom = OutOfMemoryError("direct buffer allocation failed")
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call),
        allocateBuffer = { throw oom },
      )

    val thrown = assertThrows(OutOfMemoryError::class.java) { runner.execute() }
    assertThat(thrown).isSameInstanceAs(oom)
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()

    // Wait past the 80ms call timeout to verify no CallTimeout.Watcher was armed before OOM.
    assertThat(watcherCanceled.await(200, MILLISECONDS)).isFalse()
    assertThat(call.isCanceled()).isFalse()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
  }

  @Test
  fun testExecute_redirectReceived_cancelsAndDrainsBeforeReturning() {
    val responseInfo = FakeResponseInfo(302)
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    eventQueue.onRedirectReceived(dummyUrlRequest, responseInfo, "https://example.test/next")
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val (info, source) = runner.execute()
    assertThat(info).isSameInstanceAs(responseInfo)
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()
    assertThrows(IllegalStateException::class.java) { source.read(Buffer(), 16) }
  }

  @Test
  fun testExecute_redirectReceived_cancelThrows_propagatesDirectlyWithoutDoubleCancel() {
    val cancelFailure = IllegalStateException("redirect cancel failed")
    val fakeRequest = FakeUrlRequestHandle(eventQueue, onCancel = { throw cancelFailure })
    eventQueue.onRedirectReceived(
      dummyUrlRequest,
      FakeResponseInfo(302),
      "https://example.test/next",
    )
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
      )

    val thrown = assertThrows(IllegalStateException::class.java) { runner.execute() }
    assertThat(thrown).isSameInstanceAs(cancelFailure)
    assertThat(thrown.suppressed).isEmpty()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
  }

  @Test
  fun testEmptyResponse_happyPath_readsOneByteCompletesWithoutWatcherOrBufferAllocation() {
    val call = newCall()
    call.timeout().timeout(80, MILLISECONDS)
    val watcherCanceled = CountDownLatch(1)
    call.addEventListener(
      object : EventListener() {
        override fun canceled(call: Call) {
          watcherCanceled.countDown()
        }
      }
    )
    val responseInfo = FakeResponseInfo(204)
    val readBuffers = mutableListOf<ByteBuffer>()
    val fakeRequest =
      FakeUrlRequestHandle(
        eventQueue = eventQueue,
        onRead = { buffer ->
          readBuffers.add(buffer)
          eventQueue.onSucceeded(dummyUrlRequest, responseInfo)
        },
      )
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 7.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call),
        allocateBuffer = { throw AssertionError("32 KiB buffer must not be allocated") },
        expectsEmptyBody = { true },
      )

    val (info, source) = runner.execute()
    assertThat(info).isSameInstanceAs(responseInfo)
    assertThat(readBuffers).hasSize(1)
    assertThat(readBuffers.single().isDirect).isTrue()
    assertThat(readBuffers.single().capacity()).isEqualTo(1)
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(0)
    assertThat(eventQueue.finished).isTrue()

    // Wait past the 80ms call timeout to verify no CallTimeout.Watcher was armed.
    assertThat(watcherCanceled.await(200, MILLISECONDS)).isFalse()
    assertThat(call.isCanceled()).isFalse()

    assertThat(source.timeout().timeoutNanos()).isEqualTo(SECONDS.toNanos(7))
    assertThat(source.read(Buffer(), 16)).isEqualTo(-1L)
    assertThat(source.read(Buffer(), 16)).isEqualTo(-1L)
    assertThrows(IllegalArgumentException::class.java) { source.read(Buffer(), -1L) }

    source.close()
    source.close()
    val postClose = assertThrows(IllegalStateException::class.java) { source.read(Buffer(), 16) }
    assertThat(postClose).hasMessageThat().isEqualTo("closed")
  }

  @Test
  fun testEmptyResponse_earlyResponseDuringUpload_failsDeferredActiveUploadRead() {
    val responseInfo = FakeResponseInfo(204)
    val fakeRequest =
      FakeUrlRequestHandle(
        eventQueue = eventQueue,
        onRead = { eventQueue.onSucceeded(dummyUrlRequest, responseInfo) },
      )
    val uploadSink = FakeUploadDataSink()
    val body =
      object : RequestBody() {
        private val bytes = "hello".toByteArray(UTF_8)

        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = bytes.size.toLong()

        override fun writeTo(sink: BufferedSink) {
          sink.write(bytes)
          sink.flush()
          eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
          sink.close()
        }
      }
    val writer =
      RequestBodyWriter(body, body.contentLength(), 10.seconds, eventQueue, CallTimeout.NONE)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = writer,
        callTimeout = CallTimeout.NONE,
        expectsEmptyBody = { true },
      )
    uploadDataProvider.read(uploadSink, ByteBuffer.allocateDirect(64))

    val (info, source) = runner.execute()
    assertThat(info).isSameInstanceAs(responseInfo)
    assertThat(source.read(Buffer(), 16)).isEqualTo(-1L)
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(0)
    assertThat(eventQueue.finished).isTrue()
    assertThat(uploadSink.readError.get()).isInstanceOf(IOException::class.java)
  }

  @Test
  fun testEmptyResponse_failed_throwsIOException() {
    val call = newCall()
    call.timeout().timeout(10, SECONDS)
    val httpException = HttpException("net::ERR_CONNECTION_RESET", null)
    val fakeRequest =
      FakeUrlRequestHandle(
        eventQueue = eventQueue,
        onRead = { eventQueue.onFailed(dummyUrlRequest, null, httpException) },
      )
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call),
        expectsEmptyBody = { true },
      )

    val thrown = assertThrows(IOException::class.java) { runner.execute() }
    assertThat(thrown).isNotInstanceOf(InterruptedIOException::class.java)
    assertThat(thrown).hasCauseThat().isSameInstanceAs(httpException)
    assertThat(call.isCanceled()).isFalse()
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testEmptyResponse_failedWithConnectionReset_throwsSocketException() {
    val failure = FakeNetworkException(NetworkException.ERROR_CONNECTION_RESET, "reset on empty")
    val fakeRequest =
      FakeUrlRequestHandle(
        eventQueue = eventQueue,
        onRead = { eventQueue.onFailed(dummyUrlRequest, null, failure) },
      )
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
        expectsEmptyBody = { true },
      )

    val thrown = assertThrows(SocketException::class.java) { runner.execute() }
    assertThat(thrown.javaClass).isEqualTo(SocketException::class.java)
    assertThat(thrown).hasMessageThat().isEqualTo("reset on empty")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testEmptyResponse_failedAfterCallTimeoutExpiry_throwsInterruptedIOExceptionWithCause() {
    val readIssued = AtomicBoolean(false)
    val postReadClockChecks = AtomicInteger(0)
    val clock = MonotonicClock {
      // First check after read() runs inside pollAndThrowOnTimeout() so Event.Failed is dequeued;
      // the next check inside Event.Failed handling observes the expired deadline.
      if (readIssued.get() && postReadClockChecks.incrementAndGet() > 1) {
        MonotonicTimestamp(5_000L)
      } else {
        MonotonicTimestamp(1_000L)
      }
    }
    val call = newCall()
    call.timeout().deadlineNanoTime(2_000L)
    val httpException = HttpException("net::ERR_CONNECTION_RESET", null)
    val fakeRequest =
      FakeUrlRequestHandle(
        eventQueue = eventQueue,
        onRead = {
          readIssued.set(true)
          eventQueue.onFailed(dummyUrlRequest, null, httpException)
        },
      )
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call, clock),
        clock = clock,
        expectsEmptyBody = { true },
      )

    val thrown = assertThrows(InterruptedIOException::class.java) { runner.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(thrown.cause).isInstanceOf(IOException::class.java)
    assertThat(thrown.cause?.cause).isSameInstanceAs(httpException)
    assertThat(call.isCanceled()).isTrue()
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testEmptyResponse_canceled_throwsCanceled() {
    val call = newCall()
    call.timeout().timeout(10, SECONDS)
    val fakeRequest =
      FakeUrlRequestHandle(
        eventQueue = eventQueue,
        onRead = { eventQueue.onCanceled(dummyUrlRequest, null) },
      )
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call),
        expectsEmptyBody = { true },
      )

    val thrown = assertThrows(IOException::class.java) { runner.execute() }
    assertThat(thrown).isNotInstanceOf(InterruptedIOException::class.java)
    assertThat(thrown).hasMessageThat().contains("canceled")
    assertThat(call.isCanceled()).isFalse()
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testEmptyResponse_canceledAfterCallTimeoutExpiry_throwsInterruptedIOException() {
    val readIssued = AtomicBoolean(false)
    val postReadClockChecks = AtomicInteger(0)
    val clock = MonotonicClock {
      // First check after read() runs inside pollAndThrowOnTimeout() so Event.Canceled is
      // dequeued; the next check inside Event.Canceled handling observes the expired deadline.
      if (readIssued.get() && postReadClockChecks.incrementAndGet() > 1) {
        MonotonicTimestamp(5_000L)
      } else {
        MonotonicTimestamp(1_000L)
      }
    }
    val call = newCall()
    call.timeout().deadlineNanoTime(2_000L)
    val fakeRequest =
      FakeUrlRequestHandle(
        eventQueue = eventQueue,
        onRead = {
          readIssued.set(true)
          eventQueue.onCanceled(dummyUrlRequest, null)
        },
      )
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call, clock),
        clock = clock,
        expectsEmptyBody = { true },
      )

    val thrown = assertThrows(InterruptedIOException::class.java) { runner.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(thrown.cause).isNull()
    assertThat(call.isCanceled()).isTrue()
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testEmptyResponse_stalledEndStream_throwsSocketTimeoutAndCancels() {
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 40.milliseconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
        expectsEmptyBody = { true },
      )

    assertThrows(SocketTimeoutException::class.java) { runner.execute() }
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testEmptyResponse_callTimeoutExpiredBeforeCompletion_throwsWithoutReadingAndCancels() {
    val nowNanos = AtomicLong(1_000L)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val call = newCall()
    call.timeout().deadlineNanoTime(2_000L)
    val readCount = AtomicInteger()
    val fakeRequest =
      FakeUrlRequestHandle(eventQueue = eventQueue, onRead = { readCount.incrementAndGet() })
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(204))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call, clock),
        clock = clock,
        expectsEmptyBody = {
          nowNanos.set(5_000L)
          true
        },
      )

    val thrown = assertThrows(InterruptedIOException::class.java) { runner.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(readCount.get()).isEqualTo(0)
    assertThat(call.isCanceled()).isTrue()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testEmptyResponse_callTimeoutExpiresDuringCompletion_throwsInterruptedIOExceptionAndCancels() {
    val call = newCall()
    call.timeout().timeout(40, MILLISECONDS)
    val fakeRequest = FakeUrlRequestHandle(eventQueue)
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(200))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.from(call),
        expectsEmptyBody = { true },
      )

    val thrown = assertThrows(InterruptedIOException::class.java) { runner.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()
  }

  @Test
  fun testEmptyResponse_preInterruptedThread_throwsInterruptedIOExceptionAndCancels() {
    val readCount = AtomicInteger()
    val fakeRequest =
      FakeUrlRequestHandle(eventQueue = eventQueue, onRead = { readCount.incrementAndGet() })
    eventQueue.onResponseStarted(dummyUrlRequest, FakeResponseInfo(204))
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
        expectsEmptyBody = {
          Thread.currentThread().interrupt()
          true
        },
      )

    try {
      val thrown = assertThrows(InterruptedIOException::class.java) { runner.execute() }
      assertThat(thrown).hasMessageThat().isEqualTo("interrupted")
      assertThat(readCount.get()).isEqualTo(0)
      assertThat(Thread.interrupted()).isTrue()
      assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
      assertThat(eventQueue.finished).isTrue()
    } finally {
      Thread.interrupted()
    }
  }

  @Test
  fun testEmptyResponse_unexpectedReadCompleted_throwsProtocolExceptionAndCancelsAndDrains() {
    val responseInfo = FakeResponseInfo(204)
    val fakeRequest =
      FakeUrlRequestHandle(
        eventQueue = eventQueue,
        onRead = { buffer ->
          buffer.put('x'.code.toByte())
          eventQueue.onReadCompleted(dummyUrlRequest, responseInfo, buffer)
        },
      )
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val runner =
      RequestRunner(
        urlRequest = fakeRequest,
        connectTimeout = 10.seconds,
        readTimeout = 10.seconds,
        writeTimeout = 10.seconds,
        eventQueue = eventQueue,
        requestBodyWriter = null,
        callTimeout = CallTimeout.NONE,
        expectsEmptyBody = { true },
      )

    val thrown = assertThrows(ProtocolException::class.java) { runner.execute() }
    assertThat(thrown)
      .hasMessageThat()
      .isEqualTo("Expected empty response body (HTTP 204) but received data")
    assertThat(fakeRequest.cancelCount.get()).isEqualTo(1)
    assertThat(eventQueue.finished).isTrue()
  }

  private fun newCall() =
    OkHttpClient().newCall(Request.Builder().url("https://example.test/path").build())

  private fun fixedBody(text: String, isOneShot: Boolean = false): RequestBody =
    object : RequestBody() {
      private val bytes = text.toByteArray(UTF_8)

      override fun contentType(): MediaType? = null

      override fun contentLength(): Long = bytes.size.toLong()

      override fun isOneShot(): Boolean = isOneShot

      override fun writeTo(sink: BufferedSink) {
        sink.write(bytes)
      }
    }

  private fun newErrorMappingRunner(): RequestRunner =
    RequestRunner(
      urlRequest = FakeUrlRequestHandle(eventQueue),
      connectTimeout = 10.seconds,
      readTimeout = 1.seconds,
      writeTimeout = 1.seconds,
      eventQueue = eventQueue,
      requestBodyWriter = null,
      callTimeout = CallTimeout.NONE,
    )

  private class FakeNetworkException(private val code: Int, message: String?) :
    NetworkException(message, null) {
    override fun getErrorCode(): Int = code

    override fun isImmediatelyRetryable(): Boolean = false
  }

  private class FakeCallbackException(message: String?, cause: Throwable?) :
    CallbackException(message, cause)

  private class FakeUrlRequestHandle(
    private val eventQueue: CallbackEventQueue,
    private val onCancel: () -> Unit = { eventQueue.onCanceled(dummyUrlRequest, null) },
    private val onGetStatus: ((Int) -> Unit) -> Unit = {
      it(UrlRequest.Status.WAITING_FOR_RESPONSE)
    },
    private val onRead: (ByteBuffer) -> Unit = {},
  ) : UrlRequestHandle {
    val cancelCount = AtomicInteger()
    val statusQueryCount = AtomicInteger()

    override fun read(buffer: ByteBuffer) {
      onRead(buffer)
    }

    override fun cancel() {
      if (cancelCount.incrementAndGet() == 1) {
        onCancel()
      }
    }

    override fun getStatus(onStatus: (Int) -> Unit) {
      statusQueryCount.incrementAndGet()
      onGetStatus(onStatus)
    }
  }

  private class FakeUploadDataSink(private val onReadSucceededCallback: () -> Unit = {}) :
    UploadDataSink() {
    val readSucceeded = AtomicBoolean()
    val readError = AtomicReference<Exception?>()
    val rewindSucceeded = AtomicBoolean()
    val rewindError = AtomicReference<Exception?>()

    override fun onReadSucceeded(finalChunk: Boolean) {
      readSucceeded.set(true)
      onReadSucceededCallback()
    }

    override fun onReadError(exception: Exception) {
      readError.set(exception)
    }

    override fun onRewindSucceeded() {
      rewindSucceeded.set(true)
    }

    override fun onRewindError(exception: Exception) {
      rewindError.set(exception)
    }
  }

  private class FakeResponseInfo(private val statusCode: Int) : UrlResponseInfo() {
    override fun getUrl(): String = "https://example.test"

    override fun getUrlChain(): List<String> = listOf("https://example.test")

    override fun getHttpStatusCode(): Int = statusCode

    override fun getHttpStatusText(): String = "OK"

    override fun getHeaders(): HeaderBlock =
      object : HeaderBlock() {
        override fun getAsList(): List<Map.Entry<String, String>> = emptyList()

        override fun getAsMap(): Map<String, List<String>> = emptyMap()
      }

    override fun wasCached(): Boolean = false

    override fun getNegotiatedProtocol(): String = "h2"

    override fun getReceivedByteCount(): Long = 0
  }

  companion object {
    // Lazy so loading RequestRunnerTest on devices without HttpEngine does not initialize
    // android.net.http.UrlRequest before RequiresHttpEngineRule skips the test.
    private val dummyUrlRequest: UrlRequest by lazy { mock(UrlRequest::class.java) }
  }
}
