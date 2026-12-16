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

import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import android.os.Build
import androidx.annotation.RequiresExtension
import androidx.annotation.VisibleForTesting
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import kotlin.time.Duration
import okio.Buffer
import okio.Source
import okio.Timeout

/**
 * Invokes [block] with this buffer's [ByteBuffer.limit] temporarily clamped so that at most
 * [maxByteCount] bytes remain, restoring the original limit afterward.
 *
 * This works around Okio's [Buffer.read] and [Buffer.write] overloads for [ByteBuffer] not
 * accepting a `byteCount` parameter.
 */
internal inline fun <T> ByteBuffer.withMaxRemaining(
  maxByteCount: Long,
  block: (ByteBuffer) -> T,
): T {
  if (remaining() <= maxByteCount) {
    return block(this)
  }
  val originalLimit = limit()
  limit(position() + maxByteCount.toInt())
  return try {
    block(this)
  } finally {
    limit(originalLimit)
  }
}

/**
 * Minimal handle over HttpEngine's [UrlRequest] operations needed by [RequestRunner], enabling
 * deterministic unit testing without mocking platform [UrlRequest] instances.
 */
internal interface UrlRequestHandle {
  fun read(buffer: ByteBuffer)

  fun cancel()

  fun getStatus(onStatus: (Int) -> Unit)
}

/**
 * Drives an HttpEngine [UrlRequest] on the calling (user) thread by consuming [Event]s from
 * [eventQueue], translating HttpEngine's asynchronous callbacks into synchronous OkHttp execution:
 * 1. [execute] streams any request body via [requestBodyWriter] and blocks until the
 *    [UrlResponseInfo] headers are available.
 * 2. [HttpEngineBodySource] invokes [UrlRequest.read] and blocks on [eventQueue] for each response
 *    body chunk, assuming at most one `read()` request is in flight at a time.
 */
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
internal class RequestRunner(
  private val urlRequest: UrlRequestHandle,
  private val connectTimeout: Duration,
  private val readTimeout: Duration,
  private val writeTimeout: Duration,
  private val eventQueue: CallbackEventQueue,
  private val requestBodyWriter: RequestBodyWriter?,
  private val callTimeout: CallTimeout,
  /**
   * Monotonic clock used to evaluate deadlines on [PreHeaderEventPoller] and
   * [HttpEngineBodySource.readTimeout].
   */
  private val clock: MonotonicClock = MonotonicClock.SYSTEM,
  /** Allocator for [HttpEngineBodySource]'s direct read buffer (injectable for testing). */
  private val allocateBuffer: () -> ByteBuffer = {
    ByteBuffer.allocateDirect(HTTP_ENGINE_BYTE_BUFFER_CAPACITY)
  },
  /**
   * Predicate identifying responses known from headers to have an empty body (such as `HEAD`,
   * `1xx`, `204`, `304`, or `Content-Length: 0`) so [execute] can complete them immediately without
   * allocating a read buffer or arming [CallTimeout.Watcher].
   */
  private val expectsEmptyBody: (UrlResponseInfo) -> Boolean = { false },
) {
  constructor(
    urlRequest: UrlRequest,
    connectTimeout: Duration,
    readTimeout: Duration,
    writeTimeout: Duration,
    eventQueue: CallbackEventQueue,
    requestBodyWriter: RequestBodyWriter?,
    callTimeout: CallTimeout,
    expectsEmptyBody: (UrlResponseInfo) -> Boolean = { false },
  ) : this(
    urlRequest =
      object : UrlRequestHandle {
        override fun read(buffer: ByteBuffer) = urlRequest.read(buffer)

        override fun cancel() = urlRequest.cancel()

        override fun getStatus(onStatus: (Int) -> Unit) = urlRequest.getStatus(onStatus::invoke)
      },
    connectTimeout = connectTimeout,
    readTimeout = readTimeout,
    writeTimeout = writeTimeout,
    eventQueue = eventQueue,
    requestBodyWriter = requestBodyWriter,
    callTimeout = callTimeout,
    expectsEmptyBody = expectsEmptyBody,
  )

  init {
    require(connectTimeout > Duration.ZERO) { "connectTimeout must be positive: $connectTimeout" }
    require(readTimeout > Duration.ZERO) { "readTimeout must be positive: $readTimeout" }
    require(writeTimeout > Duration.ZERO) { "writeTimeout must be positive: $writeTimeout" }
  }

  /**
   * Drives any request body upload on the calling thread and blocks until the response headers are
   * available (or the request fails/is canceled), returning the [UrlResponseInfo] along with the
   * response body [Source].
   */
  @Throws(IOException::class)
  fun execute(): Pair<UrlResponseInfo, Source> =
    when (val event = cancelAndDrainOnThrow { awaitResponseHeaders() }) {
      is Event.ResponseStarted -> {
        val bodySource = cancelAndDrainOnThrow {
          if (expectsEmptyBody(event.info)) {
            completeEmptyResponse(event.info)
          } else {
            HttpEngineBodySource(
              urlRequest = urlRequest,
              readTimeout = readTimeout,
              eventQueue = eventQueue,
              requestBodyWriter = requestBodyWriter,
              callTimeout = callTimeout,
              clock = clock,
              allocateBuffer = allocateBuffer,
            )
          }
        }
        bodySource.closeQuietlyOnThrow { Pair(event.info, bodySource) }
      }
      is Event.RedirectReceived -> {
        // We want to bypass the HttpEngine redirect logic and handle redirects ourselves in
        // FollowUpHandler. Cancel and drain the HttpEngine request before returning the redirect.
        cancelAndDrain(urlRequest, eventQueue, requestBodyWriter)
        Pair(event.info, RedirectBodySource)
      }
    }

  private fun awaitResponseHeaders(): Event.ResponseHeaders {
    val eventPoller =
      PreHeaderEventPoller(urlRequest, eventQueue, connectTimeout, callTimeout, clock)
    var nextEvent: Event? = null
    while (true) {
      val event =
        when {
          nextEvent != null -> nextEvent
          requestBodyWriter?.awaitingUpload == true -> eventPoller.pollNextEvent(writeTimeout)
          else -> eventPoller.pollNextEvent(readTimeout)
        }
      nextEvent = null
      when (event) {
        is Event.Upload -> nextEvent = checkNotNull(requestBodyWriter).handleUploadEvent(event)
        is Event.ResponseHeaders -> return event
        is Event.Aborted -> throwOnAborted(event, callTimeout)
        else -> error("Unexpected event before response headers: $event")
      }
    }
  }

  private inline fun <R> cancelAndDrainOnThrow(block: () -> R): R =
    try {
      block()
    } catch (t: Throwable) {
      // Make sure the request is cancelled if anything unexpected occurs, especially if the user
      // throws during upload in handleUploadEvent() or while constructing HttpEngineBodySource.
      // (There is no point in letting the request continue if upload fails because HttpEngine
      // does not support continuing on a failed upload - it will immediately fail the request
      // anyway. Cancelling allows us to fail faster: the alternative would be to wait for the
      // next UploadRead event and fail that, which could take an unbounded amount of time.)
      try {
        cancelAndDrain(urlRequest, eventQueue, requestBodyWriter)
      } catch (suppressed: Throwable) {
        t.addSuppressed(suppressed)
      }
      throw t
    }

  /**
   * Completes an HttpEngine response known from its headers to have an empty body (`HEAD`, `1xx`,
   * `204`, `304`, or `Content-Length: 0`) before returning to the caller.
   *
   * A caller that receives an empty response may close `response.body` (or drop it without reading)
   * without ever calling `read()`. Without completing the stream here, `HttpEngineBodySource.close`
   * (or an expiring [CallTimeout.Watcher]) would cancel the underlying `UrlRequest` instead of
   * letting it reach `onSucceeded()` (see
   * https://github.com/google/cronet-transport-for-okhttp/issues/56). Issuing a minimal `read()` up
   * front lets `UrlRequest` reach `onSucceeded()` cleanly (preserving HttpEngine connection reuse,
   * cache commits, and `SUCCEEDED` telemetry) while avoiding both the 32 KiB direct buffer
   * allocation and arming [CallTimeout.Watcher] (matching OkHttp's `Exchange.ResponseBodySource`,
   * which exits `call.timeout()` immediately for zero-length responses).
   */
  @Throws(IOException::class)
  private fun completeEmptyResponse(info: UrlResponseInfo): Source {
    if (Thread.currentThread().isInterrupted) {
      throw InterruptedIOException("interrupted")
    }
    callTimeout.checkNotExpired()
    val readTimeout = this.readTimeout.toOkioTimeout()
    when (
      readNextChunk(
        urlRequest,
        ByteBuffer.allocateDirect(1),
        eventQueue,
        readTimeout,
        clock,
        callTimeout,
      )
    ) {
      Event.Succeeded -> {
        requestBodyWriter?.onTerminalEvent()
        return EmptyBodySource(readTimeout)
      }
      Event.ReadCompleted ->
        throw ProtocolException(
          "Expected empty response body (HTTP ${info.httpStatusCode}) but received data"
        )
    }
  }

  @VisibleForTesting
  internal class HttpEngineBodySource(
    private val urlRequest: UrlRequestHandle,
    readTimeout: Duration,
    private val eventQueue: CallbackEventQueue,
    private val requestBodyWriter: RequestBodyWriter?,
    private val callTimeout: CallTimeout,
    private val clock: MonotonicClock,
    allocateBuffer: () -> ByteBuffer = {
      ByteBuffer.allocateDirect(HTTP_ENGINE_BYTE_BUFFER_CAPACITY)
    },
  ) : Source {

    private sealed interface State {
      /** Source is open and holds the direct [buffer] for reading response data. */
      class Open(val buffer: ByteBuffer) : State

      /**
       * Terminal states after which the direct buffer has been released and no network reads run.
       */
      sealed interface Terminal : State

      /** Normal EOF (`Event.Succeeded`) reached; repeated reads return `-1` until `close()`. */
      data object Exhausted : Terminal

      /**
       * Stream terminated due to an error, cancellation, timeout, or interrupt; repeated reads
       * throw an [IOException] wrapping [cause] until `close()` is called.
       */
      class Failed(val cause: Throwable) : Terminal

      /** Source has been explicitly closed via `close()`; further reads throw `"closed"`. */
      data object Closed : Terminal
    }

    // Exposed via Source.timeout() as a mutable okio.Timeout so callers can inspect or dynamically
    // adjust per-read timeouts and deadlines (an immutable Duration cannot satisfy
    // Source.timeout()).
    private val readTimeout: Timeout = readTimeout.toOkioTimeout()

    // Allocate the direct read buffer before starting callTimeoutWatcher, and keep
    // callTimeoutWatcher initialized last:
    // - If allocateBuffer() throws (e.g., OutOfMemoryError), startWatcher() has not run, so no
    //   AsyncTimeout watcher is leaked into Okio's watchdog queue.
    // - If startWatcher() throws synchronously (when callTimeout has already elapsed and
    //   call.cancel() invokes a user EventListener.canceled() that throws), AsyncTimeout.enter()
    //   was never called, the direct buffer is immediately eligible for GC, and execute() runs
    //   cancelAndDrain().
    private var state: State = State.Open(allocateBuffer())

    // Watchdog enforcing Call.timeout() after HttpEngineInterceptor.intercept() returns headers
    // (when OkHttp's RealCall has already exited its own AsyncTimeout). Must remain last so no
    // earlier initializer failure can leak an armed watcher.
    private val callTimeoutWatcher: CallTimeout.Watcher? = callTimeout.startWatcher {
      urlRequest.cancel()
    }

    /** Direct buffer currently held by this source, or `null` once exhausted, failed, or closed. */
    @VisibleForTesting
    internal val buffer: ByteBuffer?
      get() = (state as? State.Open)?.buffer

    @Throws(IOException::class)
    override fun read(sink: Buffer, byteCount: Long): Long {
      require(byteCount >= 0) { "byteCount < 0: $byteCount" }

      val localBuffer =
        when (val currentState = state) {
          is State.Open -> currentState.buffer
          // Return -1 on repeated reads after normal EOF (required by Okio Source / InputStream,
          // e.g. BufferedSource.exhausted()) until close() is called.
          State.Exhausted -> return -1
          // Match OkHttp/Okio behavior: post-error reads before close() throw IOException rather
          // than IllegalStateException("closed") so callers catching IOException on Source or
          // ResponseBody.byteStream() do not observe an unexpected unchecked exception.
          is State.Failed ->
            throw IOException("Response body read already failed", currentState.cause)
          State.Closed -> throw IllegalStateException("closed")
        }

      // If the caller requested 0 bytes, then we don't need to read from the network. Technically,
      // reading 0 bytes doesn't make sense, but we'll still support this case.
      if (byteCount == 0L) {
        return 0
      }

      try {
        if (Thread.currentThread().isInterrupted) {
          throw InterruptedIOException("interrupted")
        }

        callTimeout.checkNotExpired()

        if (readTimeout.isDeadlineExpired(clock)) {
          throw SocketTimeoutException("timeout")
        }

        // Attempt to read from the network to fill the empty buffer.
        //
        // When we enter Source#read() method and the buffer.position() is 0, then we definitely
        // know
        // that the buffer is empty and we need to read from the network.
        //
        // Technically, in the general case, buffer.position() == 0 check is ambiguous, and could
        // mean one of the two things:
        // 1. After buffer.clear() was called – the buffer is empty.
        // 2. After buffer.flip() was called – the buffer was just written to, but not yet read
        // from.
        //
        // However, in the context of this method, buffer.position() == 0 check is unambiguous.
        // Because as soon as we read from the network, we write downstream which always increases
        // the buffer.position(). Thus, the next time we enter this method, the buffer.position()
        // will either be > 0 if there's still data in the buffer, so we can't read from the
        // network yet. Or it will be 0 if the buffer was emptied in one read, so we need to read
        // from the network.
        if (localBuffer.position() == 0) {
          when (fillBuffer(localBuffer)) {
            Event.ReadCompleted -> {
              localBuffer.flip() // Flip the buffer so that it can be used for writing downstream.
              check(localBuffer.hasRemaining()) { "Buffer should have remaining bytes after flip" }
            }
            Event.Succeeded -> {
              terminate(State.Exhausted)
              return -1 // End of stream
            }
          }
        }

        // Now that the buffer is non-empty, write as much data as possible downstream.
        val bytesWritten = localBuffer.withMaxRemaining(byteCount) { sink.write(it) }
        check(bytesWritten > 0) { "Bytes written should be positive" }

        // In case the buffer became empty again, clear it so that it can be used for reading from
        // the network next time Source#read() is called.
        if (!localBuffer.hasRemaining()) {
          localBuffer.clear()
        }

        return bytesWritten.toLong()
      } catch (t: Throwable) {
        terminate(State.Failed(t))
        throw t
      }
    }

    /**
     * Reads data from the network to fill the buffer.
     *
     * Note we always request HttpEngine to read up to the entire buffer capacity. This will
     * normally be larger than the caller's sink buffer size, as (at the time of writing) OkIo only
     * reads in hardcoded fixed 8 KiB "segments". This is a performance optimization - it would be
     * simpler to read up to the caller's buffer size, but 8 KiB is too small for efficient
     * HttpEngine operation due to large per-read overhead. Instead, we read larger buffers which
     * are then split and handed off chunk by chunk to the caller. See
     * https://github.com/google/cronet-transport-for-okhttp/issues/47.
     *
     * This method blocks until the read is completed or a timeout occurs.
     *
     * @return [Event.ReadCompleted] if `UrlRequest.read()` was followed by
     *   `UrlRequest.Callback.onReadCompleted()`, or [Event.Succeeded] on normal EOF
     *   (`onSucceeded()`). Throws on failure, cancellation, interrupt, or timeout.
     */
    private fun fillBuffer(localBuffer: ByteBuffer): Event.ReadResult {
      check(localBuffer.position() == 0) { "Buffer position is not 0" }
      check(localBuffer.limit() == localBuffer.capacity()) { "Buffer limit is not capacity" }
      return readNextChunk(urlRequest, localBuffer, eventQueue, readTimeout, clock, callTimeout)
    }

    override fun timeout(): Timeout = readTimeout

    override fun close() {
      terminate(State.Closed)
    }

    private fun terminate(terminalState: State.Terminal) {
      val wasOpen = state is State.Open
      // One beneficial side effect of resetting `state` is it removes the reference to
      // `Open.buffer`, allowing the large chunk of memory it holds to be rapidly garbage collected.
      state = terminalState
      if (!wasOpen) {
        return
      }
      callTimeoutWatcher?.exit()
      cancelAndDrain(urlRequest, eventQueue, requestBodyWriter)
    }
  }

  private class EmptyBodySource(private val readTimeout: Timeout) : Source {
    private var closed = false

    override fun read(sink: Buffer, byteCount: Long): Long {
      require(byteCount >= 0) { "byteCount < 0: $byteCount" }
      check(!closed) { "closed" }
      return -1
    }

    override fun timeout(): Timeout = readTimeout

    override fun close() {
      closed = true
    }
  }

  private object RedirectBodySource : Source {
    override fun read(sink: Buffer, byteCount: Long): Long =
      throw IllegalStateException("HttpEngine does not provide bodies of redirect responses")

    override fun timeout(): Timeout = Timeout.NONE

    override fun close() {}
  }

  companion object {
    /**
     * The byte buffer capacity for reading HttpEngine response bodies. Each response body source
     * will allocate its own buffer of this size once the response starts being processed.
     */
    // If you change this value, make sure to reflect the change in ReadIntegrityTest.
    private const val HTTP_ENGINE_BYTE_BUFFER_CAPACITY = 32 * 1024

    /**
     * Translates a terminal failure or cancellation [event] into an [IOException], surfacing an
     * elapsed [callTimeout] as `InterruptedIOException("timeout")` (matching OkHttp's `RealCall`).
     */
    @Throws(IOException::class)
    private fun throwOnAborted(event: Event.Aborted, callTimeout: CallTimeout): Nothing =
      when (event) {
        is Event.Failed -> {
          val ioException = HttpExceptionMapper.toOkHttpIOException(event.exception)
          // callTimeoutWatcher cancels urlRequest asynchronously on Call.timeout() expiry, which
          // may race with a terminal failure and wake polling instead of letting it time out.
          // Surface that as a call timeout, matching RealCall.
          callTimeout.checkNotExpired(ioException)
          throw ioException
        }
        Event.Canceled -> {
          // callTimeoutWatcher cancels urlRequest asynchronously on Call.timeout() expiry, which
          // enqueues Event.Canceled and wakes polling with a non-null event instead of letting it
          // time out. Surface that as a call timeout.
          callTimeout.checkNotExpired()
          throw IOException("The request was canceled!")
        }
      }

    /**
     * Issues [UrlRequestHandle.read] into [buffer] and waits for the matching callback event.
     *
     * @return [Event.ReadCompleted] if `onReadCompleted()` arrived, or [Event.Succeeded] on normal
     *   EOF (`onSucceeded()`). Throws on failure, cancellation, interrupt, or timeout.
     */
    @Throws(IOException::class)
    private fun readNextChunk(
      urlRequest: UrlRequestHandle,
      buffer: ByteBuffer,
      eventQueue: CallbackEventQueue,
      readTimeout: Timeout,
      clock: MonotonicClock,
      callTimeout: CallTimeout,
    ): Event.ReadResult {
      urlRequest.read(buffer)
      return when (val event = eventQueue.pollAndThrowOnTimeout(readTimeout, clock, callTimeout)) {
        is Event.ReadResult -> event
        is Event.Aborted -> throwOnAborted(event, callTimeout)
        else -> error("Unexpected event while reading response: $event")
      }
    }

    private fun cancelAndDrain(
      urlRequest: UrlRequestHandle,
      eventQueue: CallbackEventQueue,
      requestBodyWriter: RequestBodyWriter?,
    ) {
      try {
        if (!eventQueue.finished) {
          urlRequest.cancel()
          while (!eventQueue.finished) {
            val event = eventQueue.takeUninterruptibly()
            if (event is Event.Upload) {
              // Record any unanswered upload callback so it is failed on termination.
              checkNotNull(requestBodyWriter).setActiveUploadEvent(event)
            }
          }
        }
      } finally {
        requestBodyWriter?.onTerminalEvent()
      }
    }
  }
}
