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

import android.net.http.HttpException
import android.net.http.UploadDataProvider
import android.net.http.UploadDataSink
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.MILLISECONDS
import okhttp3.RequestBody
import okio.Buffer
import okio.Source
import okio.Timeout

/** Events posted from Cronet callbacks to the user thread. */
internal sealed interface Event {
  /** Terminal [UrlRequest.Callback] events after which Cronet emits no further callbacks. */
  sealed interface Terminal : Event

  /** [UploadDataProvider] callbacks that require a matching completion call on [sink]. */
  sealed interface Upload : Event {
    val sink: UploadDataSink
  }

  class UploadRead(override val sink: UploadDataSink, val buffer: ByteBuffer) : Upload

  class UploadRewind(override val sink: UploadDataSink) : Upload

  class ResponseStarted(val info: UrlResponseInfo) : Event

  class RedirectReceived(val info: UrlResponseInfo) : Event

  object ReadCompleted : Event

  object Succeeded : Terminal

  class Failed(val exception: HttpException) : Terminal

  object Canceled : Terminal
}

/**
 * An implementation of Cronet's callback. This is the heart of the bridge and deals with most of
 * the async-sync paradigm translation.
 *
 * Translating the UrlResponseInfo is relatively straightforward as the entire object is available
 * immediately and is relatively small, so it can easily fit in memory.
 *
 * Translating the body is a bit more tricky because of the mismatch between OkHttp and Cronet
 * designs. We invoke Cronet's read and wait for the result using synchronization primitives (see
 * BodySource implementation). The implementation is assuming that there's always at most one read()
 * request in flight (which is safe to assume), and relies on reasonable fairness of thread
 * scheduling, especially when handling cancellations.
 */
internal class OkHttpBridgeRequestCallback(readTimeoutMillis: Long) : UrlRequest.Callback {

  /** Signal whether the request is finished and the response has been fully read. */
  private var finished = false

  /** Signal whether the request was canceled. */
  private var canceled = false

  /**
   * An internal, blocking, thread-safe queue passing events between Cronet callbacks and the user
   * thread.
   */
  private val events =
    object : LinkedBlockingQueue<Event>() {
      override fun take(): Event = super.take().also(::onEventDequeued)

      override fun poll(): Event? = super.poll()?.also(::onEventDequeued)

      override fun poll(timeout: Long, unit: TimeUnit): Event? =
        super.poll(timeout, unit)?.also(::onEventDequeued)
    }

  private fun onEventDequeued(event: Event) {
    if (event is Event.Terminal) {
      finished = true
    }
    if (event is Event.Canceled) {
      canceled = true
    }
  }

  /** The converter handling request body uploads on the user thread, if the request has a body. */
  private var requestBodyConverter: RequestBodyConverter? = null

  /** The read timeout as specified by OkHttp. */
  // So that we don't have to special case infinity. Int.MAX_VALUE is ~infinity for all practical
  // use cases.
  private val readTimeoutMillis: Long =
    if (readTimeoutMillis == 0L) Int.MAX_VALUE.toLong() else readTimeoutMillis

  /** The request being processed. */
  @Volatile private var request: UrlRequest? = null

  init {
    require(readTimeoutMillis >= 0)
  }

  fun attachRequestBody(
    body: RequestBody,
    contentLength: Long,
    writeTimeoutMillis: Long,
  ): UploadDataProvider =
    RequestBodyConverter(body, contentLength, writeTimeoutMillis, events).also {
      requestBodyConverter = it
    }

  /**
   * Drives any request body upload on the calling thread and blocks until the response headers are
   * available (or the request fails/is canceled), returning the [UrlResponseInfo] along with the
   * response body [Source].
   */
  @Throws(IOException::class)
  fun waitForResponseHeaders(urlRequest: UrlRequest): Pair<UrlResponseInfo, Source> {
    request = urlRequest
    var responseStarted = false
    try {
      var nextEvent: Event? = null
      while (true) {
        val event = nextEvent ?: takeEventUninterruptibly()
        nextEvent = null
        when (event) {
          is Event.Upload -> nextEvent = checkNotNull(requestBodyConverter).handleUploadEvent(event)
          is Event.ResponseStarted -> {
            responseStarted = true
            return Pair(event.info, CronetBodySource())
          }
          is Event.RedirectReceived -> {
            // We want to bypass the HttpEngine redirect logic and handle redirects ourselves in
            // RedirectHandler. Surface the redirect result and let the finally block cancel the
            // HttpEngine request.
            return Pair(event.info, RedirectBodySource)
          }
          is Event.Failed -> throw IOException(event.exception)
          is Event.Canceled -> throw IOException("The request was canceled!")
          else -> error("Unexpected event before response headers: $event")
        }
      }
    } finally {
      if (!responseStarted) {
        // Make sure the request is cancelled if anything unexpected occurs, especially if the user
        // throws during upload in handleUploadEvent(). (There is no point in letting the request
        // continue if upload fails because HttpEngine does not support continuing on a failed
        // upload - it will immediately fail the request anyway. Cancelling allows us to fail
        // faster: the alternative would be to wait for the next UploadRead event and fail that,
        // which could take an unbounded amount of time.)
        cancelAndDrain(urlRequest)
      }
    }
  }

  private fun cancelAndDrain(urlRequest: UrlRequest) {
    try {
      if (!finished) {
        urlRequest.cancel()
        drainUntilTerminalEvent()
      }
    } finally {
      requestBodyConverter?.onTerminalEvent()
    }
  }

  private fun drainUntilTerminalEvent() {
    while (!finished) {
      val event = takeEventUninterruptibly()
      if (event is Event.Upload) {
        // Record any unanswered upload callback so it is failed on termination.
        checkNotNull(requestBodyConverter).setActiveUploadEvent(event)
      }
    }
  }

  private fun pollEvent(timeoutMillis: Long): Event? =
    try {
      events.poll(timeoutMillis, MILLISECONDS)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      null
    }

  private fun takeEventUninterruptibly(): Event {
    var interrupted = false
    try {
      while (true) {
        try {
          return events.take()
        } catch (_: InterruptedException) {
          interrupted = true
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt()
      }
    }
  }

  override fun onRedirectReceived(
    urlRequest: UrlRequest,
    urlResponseInfo: UrlResponseInfo,
    nextUrl: String,
  ) {
    events.add(Event.RedirectReceived(urlResponseInfo))
  }

  override fun onResponseStarted(urlRequest: UrlRequest, urlResponseInfo: UrlResponseInfo) {
    events.add(Event.ResponseStarted(urlResponseInfo))
  }

  override fun onReadCompleted(
    urlRequest: UrlRequest,
    urlResponseInfo: UrlResponseInfo,
    byteBuffer: ByteBuffer,
  ) {
    events.add(Event.ReadCompleted)
  }

  override fun onSucceeded(urlRequest: UrlRequest, urlResponseInfo: UrlResponseInfo) {
    events.add(Event.Succeeded)
  }

  override fun onFailed(
    urlRequest: UrlRequest,
    urlResponseInfo: UrlResponseInfo?,
    e: HttpException,
  ) {
    events.add(Event.Failed(e))
  }

  override fun onCanceled(urlRequest: UrlRequest, responseInfo: UrlResponseInfo?) {
    events.add(Event.Canceled)
  }

  private inner class CronetBodySource : Source {

    /** This buffer is used for reading data from the network and for writing it downstream. */
    private var buffer: ByteBuffer? = ByteBuffer.allocateDirect(CRONET_BYTE_BUFFER_CAPACITY)

    /** Whether the close() method has been called. */
    @Volatile private var closed = false

    @Throws(IOException::class)
    override fun read(sink: Buffer, byteCount: Long): Long {
      if (canceled) {
        throw IOException("The request was canceled!")
      }

      require(byteCount >= 0) { "byteCount < 0: $byteCount" }
      check(!closed) { "closed" }

      if (finished) {
        return -1
      }

      // If the caller requested 0 bytes, then we don't need to read from the network. Technically,
      // reading 0 bytes doesn't make sense, but we'll still support this case.
      if (byteCount == 0L) {
        return 0
      }

      val localBuffer = buffer!!

      // Attempt to read from the network to fill the empty buffer.
      //
      // When we enter Source#read() method and the buffer.position() is 0, then we definitely know
      // that the buffer is empty and we need to read from the network.
      //
      // Technically, in the general case, buffer.position() == 0 check is ambiguous, and could mean
      // one of the two things:
      // 1. After buffer.clear() was called – the buffer is empty.
      // 2. After buffer.flip() was called – the buffer was just written to, but not yet read from.
      //
      // However, in the context of this method, buffer.position() == 0 check is unambiguous.
      // Because as soon as we read from the network, we write downstream which always increases the
      // buffer.position(). Thus, the next time we enter this method, the buffer.position() will
      // either be > 0 if there's still data in the buffer, so we can't read from the network yet.
      // Or it will be 0 if the buffer was emptied in one read, so we need to read from the network.
      if (localBuffer.position() == 0) {
        if (fillBuffer()) {
          localBuffer.flip() // Flip the buffer so that it can be used for writing downstream.
          check(localBuffer.hasRemaining()) { "Buffer should have remaining bytes after flip" }
        } else {
          return -1 // End of stream
        }
      }

      // Now that the buffer is non-empty, write as much data as possible downstream.
      val bytesWritten = copyByteBufferToOkioBuffer(localBuffer, sink, byteCount)
      check(bytesWritten > 0) { "Bytes written should be positive" }

      // In case the buffer became empty again, clear it so that it can be used for reading from the
      // network next time Source#read() is called.
      if (!localBuffer.hasRemaining()) {
        localBuffer.clear()
      }

      return bytesWritten.toLong()
    }

    /**
     * Reads data from the network to fill the buffer.
     *
     * Note we always request Cronet to read up to the entire buffer capacity. This will normally be
     * larger than the caller's sink buffer size, as (at the time of writing) OkIo only reads in
     * hardcoded fixed 8 KiB "segments". This is a performance optimization - it would be simpler to
     * read up to the caller's buffer size, but 8 KiB is too small for efficient Cronet operation
     * due to large per-read overhead. Instead, we read larger buffers which are then split and
     * handed off chunk by chunk to the caller. See
     * https://github.com/google/cronet-transport-for-okhttp/issues/47.
     *
     * This method blocks until the read is completed or a timeout occurs.
     *
     * @return Whether any bytes were read. Returns true if the UrlRequest.read() was followed by
     *   UrlRequest.Callback.onReadCompleted(). Returns false for any other outcome: onCanceled(),
     *   onFailed(), onSucceeded() callbacks, or timeout.
     */
    private fun fillBuffer(): Boolean {
      val localBuffer = buffer!!
      check(localBuffer.position() == 0) { "Buffer position is not 0" }
      check(localBuffer.limit() == localBuffer.capacity()) { "Buffer limit is not capacity" }

      val localRequest = request!!
      localRequest.read(localBuffer)

      var readCompleted = false
      try {
        while (true) {
          // If pollEvent returns null, either events.poll() was interrupted or it timed out.
          val event = pollEvent(readTimeoutMillis) ?: throw CronetTimeoutException()
          when (event) {
            is Event.Failed -> throw IOException(event.exception)
            is Event.Succeeded -> return false
            is Event.Canceled -> throw IOException("The request was canceled!")
            is Event.ReadCompleted -> {
              readCompleted = true
              return true
            }
            else -> error("Unexpected event while reading body: $event")
          }
        }
      } finally {
        if (!readCompleted) {
          // We null the buffer in final statuses to allow fast GC of the buffer even if the
          // callback is still in use.
          buffer = null
          cancelAndDrain(localRequest)
        }
      }
    }

    override fun timeout(): Timeout =
      // TODO: This should likely respect the OkHttp timeout somehow
      Timeout.NONE

    override fun close() {
      if (closed) {
        return
      }
      closed = true
      cancelAndDrain(request!!)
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
     * The byte buffer capacity for reading Cronet response bodies. Each response callback will
     * allocate its own buffer of this size once the response starts being processed.
     */
    // If you change this value, make sure to reflect the change in ReadIntegrityTest.
    private const val CRONET_BYTE_BUFFER_CAPACITY = 32 * 1024

    /**
     * Copies the data from a [ByteBuffer] to a [Buffer]. Equivalent to calling [Buffer.write], but
     * only copies up to `byteCount` bytes.
     *
     * @param from The ByteBuffer to read from.
     * @param to The Buffer to write to.
     * @param byteCount The maximum number of bytes to copy.
     * @return the number of bytes written to the buffer.
     */
    private fun copyByteBufferToOkioBuffer(from: ByteBuffer, to: Buffer, byteCount: Long): Int =
      if (from.remaining() <= byteCount) {
        to.write(from)
      } else {
        val originalLimit = from.limit()
        try {
          // Sadly, Buffer#write() does not take a byteCount when writing to a ByteBuffer. We work
          // around this limitation by temporarily adjusting the limit.
          from.limit(from.position() + byteCount.toInt())
          to.write(from)
        } finally {
          // Restore the original limit to preserve buffer state
          from.limit(originalLimit)
        }
      }
  }
}
