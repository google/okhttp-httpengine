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

import android.net.http.UploadDataSink
import android.os.Build
import androidx.annotation.RequiresExtension
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import kotlin.time.Duration
import okhttp3.RequestBody
import okio.Buffer
import okio.Sink
import okio.Timeout
import okio.buffer

/**
 * Streams OkHttp's [RequestBody] on the calling (user) thread without holding the entire body in
 * memory or spawning a background thread:
 * 1. [handleUploadEvent] executes exclusively on the user thread, confining all upload state and
 *    [UploadDataSink] completions to a single thread with zero locks.
 * 2. Upload failures throw directly out of [handleUploadEvent] so `execute` immediately cancels the
 *    `UrlRequest`, while non-read [Event]s (such as early HTTP responses) abort [writeBody] and
 *    return the [Event] without cancelling `UrlRequest`.
 */
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
internal class RequestBodyWriter(
  private val okHttpRequestBody: RequestBody,
  private val contentLength: Long,
  private val writeTimeout: Duration,
  private val eventQueue: CallbackEventQueue,
  private val callTimeout: CallTimeout,
  /** Monotonic clock used to evaluate deadlines on [RequestBodySink.writeTimeout]. */
  private val clock: MonotonicClock = MonotonicClock.SYSTEM,
) {
  private var activeUploadEvent: Event.Upload? = null

  /**
   * Whether the next event from HttpEngine is expected to be an [Event.UploadRead] (initially and
   * after a successful rewind), rather than response headers or a failure.
   */
  var awaitingUpload: Boolean = true
    private set

  init {
    require(writeTimeout > Duration.ZERO) { "writeTimeout must be positive: $writeTimeout" }
  }

  /**
   * Handles an [Event.Upload] on the calling thread by executing the corresponding [RequestBody]
   * operation ([RequestBody.writeTo] for [Event.UploadRead], or [RequestBody.isOneShot] for
   * [Event.UploadRewind]) and completing its [UploadDataSink].
   *
   * Unlike [setActiveUploadEvent], this method actively processes the upload and invokes user
   * [RequestBody] code; it must only be called while the request is proceeding normally (not while
   * canceling or draining).
   *
   * @return `null` if the upload event completed normally, or the non-[Event.UploadRead] [Event]
   *   that interrupted a read (such as [Event.ResponseStarted], [Event.RedirectReceived],
   *   [Event.UploadRewind], [Event.Failed], or [Event.Canceled]) so the caller can process it next.
   * @throws IOException if a client-side upload failure occurs during [Event.UploadRead] —
   *   specifically, if [RequestBody.writeTo] throws an [IOException], writes fewer or more bytes
   *   than [contentLength], or waiting for HttpEngine's next read times out
   *   ([java.net.SocketTimeoutException]) — even if [RequestBody.writeTo] catches and swallows the
   *   sink's exception. Any other [Throwable] thrown by [RequestBody.writeTo],
   *   [RequestBody.isOneShot], or the sink also propagates directly (even if swallowed by
   *   [RequestBody.writeTo]).
   */
  @Throws(IOException::class)
  fun handleUploadEvent(event: Event.Upload): Event? =
    when (event) {
      is Event.UploadRead -> writeBody(event)
      is Event.UploadRewind -> {
        rewindBody(event)
        null
      }
    }

  /**
   * Streams [okHttpRequestBody] via [RequestBody.writeTo] on the calling thread, starting with
   * [firstRead] and dequeuing subsequent [Event.UploadRead] buffers from [eventQueue] until the
   * upload finishes or is interrupted.
   */
  @Throws(IOException::class)
  private fun writeBody(firstRead: Event.UploadRead): Event? {
    setActiveUploadEvent(firstRead)
    val sink = RequestBodySink()
    lateinit var finalState: SinkState
    try {
      // Note: the code below may result in bufferedSink.close() being called multiple times; this
      // is benign, RealBufferedSink will safely short-circuit after the first call.
      sink.buffer().use { bufferedSink ->
        try {
          okHttpRequestBody.writeTo(bufferedSink)
          // The user (RequestBody#writeTo) is done writing the request body.
          // At this point, the user might or might not have closed the sink.
          // Assume the sink might be already closed, so flush() cannot be called.

          // If the sink is still Open, close it now to flush any bytes remaining in the buffer and
          // signal HttpEngine that we're done writing the request body. Otherwise, HttpEngine will
          // be stuck waiting for more data to come, which will never come. This will result in a
          // timeout.
          if (sink.state is SinkState.Open) {
            bufferedSink.close()
          }
        } finally {
          finalState = sink.state
          // BufferedSink.close() may call write() and/or close() on the underlying RequestBodySink.
          // If the sink is already interrupted this will throw. Avoid this by turning the sink into
          // a no-op before close() is called.
          sink.state = SinkState.BlackHole
        }
      }
    } catch (_: InterruptedByHttpEngineException) {
      // The purpose of InterruptedByHttpEngineException is to tell the user to stop
      // writing when they call write() or close(). We don't want that exception
      // to bubble up as the request may not have failed; the user may still be
      // able to read the response, which may be a redirect or an HTTP error
      // response.
      //
      // We could also make this exception type public and ask the user to
      // swallow this exception themselves in their writeTo() implementation,
      // but in practice it's unlikely most users will do that, as this is a
      // subtle edge case that is specific to okhttp_httpengine (standard OkHttp
      // will attempt to keep going with the upload instead, which is worse).
      //
      // Note if the user has not called close(), we call close() for them (see
      // above) and swallow any InterruptedByHttpEngineException that may be thrown from
      // that implicit close() call. This means the user has no way to know that
      // the upload did not finish. This is probably fine because the server
      // will almost certainly reply with some kind of error (or redirect)
      // anyway; it would be very surprising for a server to return an OK
      // response before the upload finishes. Users can always protect against
      // this by calling close() themselves instead of letting us do it.
    }

    awaitingUpload = false
    return when (val state = finalState) {
      SinkState.Closed -> null
      is SinkState.InterruptedByHttpEngine -> state.event
      is SinkState.InterruptedByClient -> throw state.cause
      else -> error("Unexpected final sink state: $state")
    }
  }

  private fun rewindBody(rewind: Event.UploadRewind) {
    setActiveUploadEvent(rewind)
    val isOneShot = okHttpRequestBody.isOneShot()
    activeUploadEvent = null
    if (isOneShot) {
      awaitingUpload = false
      rewind.sink.onRewindError(UnsupportedOperationException("Body is one-shot"))
    } else {
      awaitingUpload = true
      // No need to do anything else here, because this method is only called after writeBody() is
      // done already (either normally, or through an InterruptedByHttpEngineException caused by the
      // UploadRewind event). On the next UploadRead event, writeBody() will be called again and
      // will call RequestBody.writeTo() again, which is how rewinding works in OkHttp.
      rewind.sink.onRewindSucceeded()
    }
  }

  /**
   * Records an unanswered [Event.Upload] without executing any [RequestBody] code or completing its
   * [UploadDataSink], so that [onTerminalEvent] will later fail it with
   * [UploadDataSink.onReadError] or [UploadDataSink.onRewindError].
   *
   * Unlike [handleUploadEvent], this method is intended for cancellation/draining paths where the
   * request is already terminating and user [RequestBody] methods must not be invoked, while
   * HttpEngine's contract still requires any outstanding [UploadDataSink] to be answered before
   * resources can be safely freed.
   */
  fun setActiveUploadEvent(event: Event.Upload) {
    // The API contract of UploadDataProvider guarantees that `read()` and `rewind()` cannot be
    // called if a previous read or rewind has not been completed yet.
    check(activeUploadEvent == null) {
      "Unexpected concurrent upload event: $activeUploadEvent and $event"
    }
    activeUploadEvent = event
  }

  /**
   * Fails any unanswered [Event.Upload] once the request has reached a terminal callback
   * ([Event.Succeeded], [Event.Failed], or [Event.Canceled]) so HttpEngine can clean up the upload
   * stream.
   *
   * One may wonder why we do not simply call `onReadError` as soon as the sink enters
   * `InterruptedByHttpEngine`. The reason is because HttpEngine will (sadly) immediately fail the
   * entire `UrlRequest` as soon as we call `onReadError`, which prevents the response from being
   * read. To work around this limitation, we defer the error call until after we are completely
   * done with the request, at which point it cannot do any harm.
   */
  fun onTerminalEvent() {
    val event = activeUploadEvent ?: return
    activeUploadEvent = null
    when (event) {
      is Event.UploadRead ->
        event.sink.onReadError(IOException("Request terminated with an active upload read"))
      is Event.UploadRewind ->
        event.sink.onRewindError(IOException("Request terminated with an active upload rewind"))
    }
  }

  /**
   * Lifecycle state of a single [writeBody] attempt.
   *
   * State is tracked explicitly on [RequestBodySink] rather than inferred from exceptions escaping
   * [RequestBody.writeTo], because user `writeTo` implementations may catch and swallow exceptions
   * thrown by the sink (or the user may even be calling [Sink] methods from a different thread than
   * the one we called [RequestBody.writeTo] on).
   */
  private sealed interface SinkState {
    /**
     * Initial state while [RequestBody.writeTo] is streaming bytes into HttpEngine
     * [Event.UploadRead] buffers and the final chunk has not yet been committed.
     */
    data object Open : SinkState

    /**
     * Entered in [RequestBodySink.close] once the full request body (matching [contentLength], if
     * known) has been written and committed via [UploadDataSink.onReadSucceeded]. [writeBody]
     * returns `null` so `execute` proceeds to await response headers.
     */
    data object Closed : SinkState

    /**
     * Post-[writeBody] cleanup state where all [Sink] operations become no-ops (discarding any
     * buffered bytes) so the [okio.BufferedSink] wrapper can be closed unconditionally without
     * throwing or transmitting partial data.
     */
    data object BlackHole : SinkState

    /**
     * HttpEngine interrupted the upload before it finished: entered when
     * [RequestBodySink.obtainActiveRead] dequeues a non-[Event.UploadRead] event from [eventQueue]
     * (such as an early server [Event.ResponseStarted], [Event.RedirectReceived],
     * [Event.UploadRewind], [Event.Failed], or [Event.Canceled]).
     *
     * Unlike [InterruptedByClient], no client-side upload error occurred: [obtainActiveRead] throws
     * [InterruptedByHttpEngineException] only to unwind `writeTo`, and [writeBody] catches
     * [InterruptedByHttpEngineException] and returns [event] to `execute` *without* cancelling
     * `UrlRequest` so early HTTP responses, redirects, Rewinds, or HttpEngine request
     * failures/cancellations are processed normally by the caller's event loop.
     */
    class InterruptedByHttpEngine(val event: Event) : SinkState

    /**
     * Client-side upload error: entered when a [Sink] method throws any [Throwable] (other than
     * [InterruptedByHttpEngineException]), writes fewer or more bytes than [contentLength], or
     * times out waiting for HttpEngine's next read ([java.net.SocketTimeoutException]).
     *
     * Client-side failures are not recoverable: if we report a read error to HttpEngine, it will
     * immediately fail the entire request. Therefore, [writeBody] rethrows [cause] (even if
     * `writeTo` swallowed the sink's exception) so `execute` immediately cancels `UrlRequest` and
     * propagates [cause] to the caller.
     */
    class InterruptedByClient(val cause: Throwable) : SinkState
  }

  private inner class RequestBodySink : Sink {
    // Exposed via Sink.timeout() as a mutable okio.Timeout so callers can inspect or dynamically
    // adjust per-write timeouts and deadlines (an immutable Duration cannot satisfy
    // Sink.timeout()).
    private val writeTimeout: Timeout = this@RequestBodyWriter.writeTimeout.toOkioTimeout()
    private var totalBytesWritten: Long = 0
    var state: SinkState = SinkState.Open

    private inline fun runSinkOperation(block: () -> Unit) {
      when (val current = state) {
        SinkState.Open ->
          try {
            block()
          } catch (e: InterruptedByHttpEngineException) {
            state = SinkState.InterruptedByHttpEngine(e.event)
            throw e
          } catch (t: Throwable) {
            state = SinkState.InterruptedByClient(t)
            throw t
          }
        SinkState.Closed -> error("closed")
        SinkState.BlackHole -> {}
        is SinkState.InterruptedByHttpEngine ->
          throw InterruptedByHttpEngineException(current.event)
        is SinkState.InterruptedByClient ->
          throw IOException("Upload already failed", current.cause)
      }
    }

    @Throws(IOException::class)
    override fun write(source: Buffer, byteCount: Long) {
      if (state === SinkState.BlackHole) {
        source.skip(byteCount)
        return
      }
      runSinkOperation {
        if (contentLength != -1L && byteCount > contentLength - totalBytesWritten) {
          throw IOException(
            "Expected $contentLength bytes but got at least ${totalBytesWritten + byteCount}"
          )
        }

        var bytesRemaining = byteCount
        while (bytesRemaining > 0L) {
          val read = obtainActiveRead()
          val bytesRead = read.buffer.withMaxRemaining(bytesRemaining) { source.read(it) }
          check(bytesRead > 0) { "Source exhausted unexpectedly" }
          bytesRemaining -= bytesRead
          totalBytesWritten += bytesRead

          // For fixed-length bodies, hold the final read uncommitted when totalBytesWritten reaches
          // contentLength until close() confirms the body has no extra bytes.
          if (contentLength == -1L || totalBytesWritten < contentLength) {
            activeUploadEvent = null
            read.sink.onReadSucceeded(false)
          }
        }
      }
    }

    @Throws(IOException::class)
    override fun flush() = runSinkOperation {
      if (Thread.currentThread().isInterrupted) {
        throw InterruptedIOException("interrupted")
      }
      callTimeout.checkNotExpired()
      if (writeTimeout.isDeadlineExpired(clock)) {
        throw SocketTimeoutException("timeout")
      }
    }

    override fun timeout(): Timeout = writeTimeout

    @Throws(IOException::class)
    override fun close() {
      if (state === SinkState.Closed) return
      runSinkOperation {
        if (contentLength != -1L && totalBytesWritten < contentLength) {
          throw IOException("The source has been exhausted but we expected more data!")
        }

        val read = obtainActiveRead()
        activeUploadEvent = null
        read.sink.onReadSucceeded(contentLength == -1L)
        state = SinkState.Closed
      }
    }

    private fun obtainActiveRead(): Event.UploadRead {
      if (Thread.currentThread().isInterrupted) {
        throw InterruptedIOException("interrupted")
      }
      val read =
        when (val current = activeUploadEvent) {
          null -> pollNextRead()
          is Event.UploadRead -> {
            // Enforce deadlines even when reusing an already-held upload buffer without polling.
            callTimeout.checkNotExpired()
            if (writeTimeout.isDeadlineExpired(clock)) {
              throw SocketTimeoutException("timeout")
            }
            current
          }
          // If a rewind event occurs during the upload phase of the request, we immediately unwind
          // and process the rewind event; it is not supposed to sit in `activeUploadEvent`.
          else -> error("Unexpected active upload event during writeBody: $current")
        }
      // Between obtainActiveRead() calls we run user code (i.e. [RequestBody.writeTo]); therefore,
      // a potentially unbounded amount of time could have elapsed since we last looked at the event
      // queue. During this time, it is quite possible that we may have received an UploadRead event
      // from HttpEngine, followed by an interruption event. We could just let that interruption
      // event sit in the queue until the next call to obtainActiveRead(), but if we do that we may
      // end up letting the user do pointless work on an upload that is actually aborted. So, as an
      // optimization, we check for this case now so that we can report the interruption sooner.
      // This also ensures that, if the interruption is received between the last chunk and close(),
      // close() will correctly report the interruption instead of pretending the upload succeeded.
      eventQueue.poll()?.let { throw InterruptedByHttpEngineException(it) }
      return read
    }

    private fun pollNextRead(): Event.UploadRead {
      val event = eventQueue.pollAndThrowOnTimeout(writeTimeout, clock, callTimeout)
      // We expect to only receive UploadRead events until we have uploaded the entire request body.
      // If we get anything else, it can mean something went wrong, or the server started responding
      // before the upload finished. Note in the latter case, standard OkHttp behavior is to keep
      // uploading anyway, even though the server likely stopped listening. This is arguably a flaw
      // in OkHttp, as it can lead to confusing outcomes (e.g. deadlock while trying to upload as
      // the server is not consuming bytes anymore). Here we diverge from OkHttp behavior and throw
      // an "aborted" exception which is clearer and also allows the user to potentially read the
      // response. We may want to revisit this if this difference in behavior causes breakage for
      // users.
      if (event !is Event.UploadRead) {
        throw InterruptedByHttpEngineException(event)
      }
      setActiveUploadEvent(event)
      return event
    }
  }

  private class InterruptedByHttpEngineException(val event: Event) :
    IOException(
      when (event) {
        is Event.ResponseStarted ->
          "Upload aborted because response started (HTTP ${event.info.httpStatusCode})"
        is Event.RedirectReceived ->
          "Upload aborted because redirect received (HTTP ${event.info.httpStatusCode})"
        is Event.UploadRewind -> "Upload aborted because upload rewind was requested"
        is Event.Failed -> "Upload aborted because request failed"
        Event.Canceled -> "Upload aborted because request was canceled"
        else -> error("Unexpected event during upload: $event")
      },
      (event as? Event.Failed)?.exception,
    )

  companion object {
    /**
     * Invokes [RequestBody.writeTo] on a zero-length [body] against a validating sink on the
     * calling thread.
     *
     * `HttpEngine` requires a non-empty `Content-Type` header whenever an `UploadDataProvider` is
     * attached and never invokes `UploadDataProvider.read()` when `getLength() == 0L`, so
     * zero-length bodies cannot be driven through [handleUploadEvent]. Running
     * [RequestBody.writeTo] directly preserves OkHttp semantics (side effects, validation,
     * `isOneShot()` state transitions, error propagation, and failing with [ProtocolException] if
     * any bytes are written) without attaching an `UploadDataProvider` or injecting a spurious
     * `Content-Type` header.
     */
    @Throws(IOException::class)
    fun writeZeroLengthBody(
      body: RequestBody,
      writeTimeout: Duration,
      isCanceled: () -> Boolean = { false },
      callTimeout: CallTimeout = CallTimeout.NONE,
      clock: MonotonicClock = MonotonicClock.SYSTEM,
    ) {
      val timeout = writeTimeout.toOkioTimeout()

      fun checkActive() {
        callTimeout.checkNotExpired()
        if (isCanceled()) throw IOException("Canceled")
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("interrupted")
        if (timeout.isDeadlineExpired(clock)) throw SocketTimeoutException("timeout")
      }

      val sink =
        object : Sink {
          override fun write(source: Buffer, byteCount: Long) {
            if (byteCount > 0L) {
              throw ProtocolException("expected 0 bytes but received $byteCount")
            }
            checkActive()
          }

          override fun flush() = checkActive()

          override fun timeout(): Timeout = timeout

          override fun close() = checkActive()
        }

      checkActive()
      sink.buffer().use { body.writeTo(it) }
      checkActive()
    }
  }
}
