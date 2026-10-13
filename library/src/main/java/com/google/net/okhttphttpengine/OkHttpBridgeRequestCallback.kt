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
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.io.IOException
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean
import okio.Buffer
import okio.Source
import okio.Timeout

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
internal class OkHttpBridgeRequestCallback(
  readTimeoutMillis: Long,
  private val redirectStrategy: RedirectStrategy,
) : UrlRequest.Callback {

  internal constructor(
    responseInfo: UrlResponseInfo,
    bodySource: Source,
  ) : this(readTimeoutMillis = 0, redirectStrategy = RedirectStrategy.defaultStrategy()) {
    check(headersFuture.set(responseInfo))
    check(bodySourceFuture.set(bodySource))
  }

  /** A bridge between Cronet's asynchronous callbacks and OkHttp's blocking stream-like reads. */
  private val bodySourceFuture: SettableFuture<Source> = SettableFuture.create()

  /** Signal whether the request is finished and the response has been fully read. */
  private val finished = AtomicBoolean(false)

  /** Signal whether the request was canceled. */
  private val canceled = AtomicBoolean(false)

  /**
   * An internal, blocking, thread safe way of passing data between the callback methods and
   * [bodySourceFuture].
   *
   * Has a capacity of 2 - at most one slot for a read result and at most 1 slot for cancellation
   * signal, this guarantees that all inserts are non blocking.
   */
  private val callbackResults: BlockingQueue<CallbackResult> = ArrayBlockingQueue(2)

  /** The response headers. */
  private val headersFuture: SettableFuture<UrlResponseInfo> = SettableFuture.create()

  /** The read timeout as specified by OkHttp. */
  private val readTimeoutMillis: Long

  /** The previous responses as reported to [onRedirectReceived], from oldest to newest. */
  private val urlResponseInfoChain = mutableListOf<UrlResponseInfo>()

  /** The request being processed. Set when the request is first seen by the callback. */
  @Volatile private var request: UrlRequest? = null

  init {
    require(readTimeoutMillis >= 0)

    // So that we don't have to special case infinity. Int.MAX_VALUE is ~infinity for all practical
    // use cases.
    if (readTimeoutMillis == 0L) {
      this.readTimeoutMillis = Int.MAX_VALUE.toLong()
    } else {
      this.readTimeoutMillis = readTimeoutMillis
    }
  }

  /** Returns the [UrlResponseInfo] for the request associated with this callback. */
  fun getUrlResponseInfo(): ListenableFuture<UrlResponseInfo> = headersFuture

  /**
   * Returns the OkHttp [Source] for the request associated with this callback.
   *
   * Note that retrieving data from the `Source` instance might block further as the response body
   * is streamed.
   */
  fun getBodySource(): ListenableFuture<Source> = bodySourceFuture

  fun getUrlResponseInfoChain(): List<UrlResponseInfo> =
    Collections.unmodifiableList(urlResponseInfoChain)

  override fun onRedirectReceived(
    urlRequest: UrlRequest,
    urlResponseInfo: UrlResponseInfo,
    nextUrl: String,
  ) {
    // We shouldn't follow redirects - pass the given UrlResponseInfo as the ultimate result
    if (!redirectStrategy.followRedirects()) {
      check(headersFuture.set(urlResponseInfo))
      // Note: This might not match the content length headers but we have no way of accessing
      // the actual body with current Cronet's APIs (see RedirectStrategy).
      check(bodySourceFuture.set(Buffer()))
      urlRequest.cancel()
      return
    }

    // We should follow redirects and we haven't hit the cap yet
    urlResponseInfoChain.add(urlResponseInfo)
    if (urlResponseInfo.urlChain.size <= redirectStrategy.numberOfRedirectsToFollow()) {
      urlRequest.followRedirect()
      return
    }

    // Cap reached - cancel the request and fail. Exception crafted to match OkHttp.
    urlRequest.cancel()

    val e =
      ProtocolException(
        "Too many follow-up requests: ${redirectStrategy.numberOfRedirectsToFollow() + 1}"
      )
    headersFuture.setException(e)
    bodySourceFuture.setException(e)
  }

  override fun onResponseStarted(urlRequest: UrlRequest, urlResponseInfo: UrlResponseInfo) {
    request = urlRequest

    check(headersFuture.set(urlResponseInfo))
    check(bodySourceFuture.set(CronetBodySource()))
  }

  override fun onReadCompleted(
    urlRequest: UrlRequest,
    urlResponseInfo: UrlResponseInfo,
    byteBuffer: ByteBuffer,
  ) {
    callbackResults.add(CallbackResult(CallbackStep.ON_READ_COMPLETED))
  }

  override fun onSucceeded(urlRequest: UrlRequest, urlResponseInfo: UrlResponseInfo) {
    callbackResults.add(CallbackResult(CallbackStep.ON_SUCCESS))
  }

  override fun onFailed(
    urlRequest: UrlRequest,
    urlResponseInfo: UrlResponseInfo?,
    e: HttpException,
  ) {
    // If this was called before we start reading the body, the exception will
    // propagate in the future providing headers and the body wrapper.
    if (headersFuture.setException(e) && bodySourceFuture.setException(e)) {
      return
    }

    // If this was called as a reaction to a read() call, the read result will propagate
    // the exception.
    callbackResults.add(CallbackResult(CallbackStep.ON_FAILED, e))
  }

  override fun onCanceled(urlRequest: UrlRequest, responseInfo: UrlResponseInfo?) {
    canceled.set(true)
    callbackResults.add(CallbackResult(CallbackStep.ON_CANCELED))

    // If there's nobody listening it's possible that the cancellation happened before we even
    // received anything from the server. In that case inform the thread that's awaiting server
    // response about the cancellation as well. This becomes a no-op if the futures
    // were already set.
    val e = IOException("The request was canceled!")
    headersFuture.setException(e)
    bodySourceFuture.setException(e)
  }

  private inner class CronetBodySource : Source {

    /** This buffer is used for reading data from the network and for writing it downstream. */
    private var buffer: ByteBuffer? = ByteBuffer.allocateDirect(CRONET_BYTE_BUFFER_CAPACITY)

    /** Whether the close() method has been called. */
    @Volatile private var closed = false

    @Throws(IOException::class)
    override fun read(sink: Buffer, byteCount: Long): Long {
      if (canceled.get()) {
        throw IOException("The request was canceled!")
      }

      require(byteCount >= 0) { "byteCount < 0: $byteCount" }
      check(!closed) { "closed" }

      if (finished.get()) {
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
    @Throws(IOException::class)
    private fun fillBuffer(): Boolean {
      val localBuffer = buffer!!
      check(localBuffer.position() == 0) { "Buffer position is not 0" }
      check(localBuffer.limit() == localBuffer.capacity()) { "Buffer limit is not capacity" }

      val localRequest = request!!
      localRequest.read(localBuffer)

      val result: CallbackResult? =
        try {
          callbackResults.poll(readTimeoutMillis, MILLISECONDS)
        } catch (e: InterruptedException) {
          Thread.currentThread().interrupt()
          null
        }

      if (result == null) {
        // Either readResult.poll() was interrupted or it timed out.
        localRequest.cancel()
        throw CronetTimeoutException()
      }

      return when (result.callbackStep) {
        // We null the buffer in final statuses to allow fast GC of the buffer even if the callback
        // is still in use.
        CallbackStep.ON_FAILED -> {
          finished.set(true)
          buffer = null
          throw IOException(result.exception)
        }
        CallbackStep.ON_SUCCESS -> {
          finished.set(true)
          buffer = null
          false
        }
        CallbackStep.ON_CANCELED -> {
          // The canceled flag is already set by the onCanceled method
          // so not setting it here.
          buffer = null
          throw IOException("The request was canceled!")
        }
        CallbackStep.ON_READ_COMPLETED -> true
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
      if (!finished.get()) {
        request!!.cancel()
      }
    }
  }

  private class CallbackResult(val callbackStep: CallbackStep, val exception: HttpException? = null)

  private enum class CallbackStep {
    ON_READ_COMPLETED,
    ON_SUCCESS,
    ON_FAILED,
    ON_CANCELED,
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
    @Throws(IOException::class)
    private fun copyByteBufferToOkioBuffer(from: ByteBuffer, to: Buffer, byteCount: Long): Int {
      return if (from.remaining() <= byteCount) {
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
}
