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
import com.google.net.okhttphttpengine.UploadBodyDataBroker.ReadResult
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeoutException
import okhttp3.RequestBody
import okio.buffer

/**
 * An [UploadDataProvider] that bridges OkHttp's [RequestBody] to Cronet without holding the entire
 * request body in memory.
 * 1. [RequestBody.writeTo] is invoked on the body, but the sink doesn't accept any data
 * 2. A call to [UploadDataProvider.read] unblocks the sink, which accepts a part of the body (size
 *    depends on the buffer's capacity), then blocks again. Buffer is sent to Cronet.
 *
 * This is repeated until the entire body has been read.
 */
internal class RequestBodyConverter(
  private val okHttpRequestBody: RequestBody,
  private val readTaskExecutor: ExecutorService,
  writeTimeoutMillis: Int,
) : UploadDataProvider() {
  // So that we don't have to special case infinity. Int.MAX_VALUE is ~infinity for all
  // practical use cases.
  private val writeTimeoutMillis: Long =
    if (writeTimeoutMillis == 0) Int.MAX_VALUE.toLong() else writeTimeoutMillis.toLong()

  private var broker = UploadBodyDataBroker()

  /** The future for the task that reads the OkHttp request body in the background. */
  private var readTaskFuture: Future<*>? = null

  /** The number of bytes we read from the OkHttp body thus far. */
  private var totalBytesReadFromOkHttp: Long = 0

  @Throws(IOException::class) override fun getLength(): Long = okHttpRequestBody.contentLength()

  @Throws(IOException::class)
  override fun read(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
    ensureReadTaskStarted()

    if (length == -1L) {
      readUnknownBodyLength(uploadDataSink, byteBuffer)
    } else {
      readKnownBodyLength(uploadDataSink, byteBuffer)
    }
  }

  // We deliberately interrupt the background body-reading task on timeout so
  // UploadBodyDataBroker#getPendingCronetRead (which blocks on pendingRead.take()) unblocks
  // and terminates instead of leaking the executor thread.
  @SuppressWarnings("Interruption")
  private fun readKnownBodyLength(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
    try {
      val readResult = readFromOkHttp(byteBuffer)

      if (totalBytesReadFromOkHttp > length) {
        throw prepareBodyTooLongException(length, totalBytesReadFromOkHttp)
      }

      if (totalBytesReadFromOkHttp < length) {
        when (readResult) {
          ReadResult.SUCCESS -> uploadDataSink.onReadSucceeded(false)
          ReadResult.END_OF_BODY ->
            throw IOException("The source has been exhausted but we expected more data!")
        }
        return
      }
      // Else we're handling what's supposed to be the last chunk
      handleLastBodyRead(uploadDataSink, byteBuffer)
    } catch (e: TimeoutException) {
      readTaskFuture!!.cancel(true)
      uploadDataSink.onReadError(IOException(e))
    } catch (e: ExecutionException) {
      readTaskFuture!!.cancel(true)
      uploadDataSink.onReadError(IOException(e))
    }
  }

  /**
   * The last body read is special for fixed length bodies - if Cronet receives exactly the right
   * amount of data it won't ask for more, even if there is more data in the stream. As a result,
   * when we read the advertised number of bytes, we need to make sure that the stream is indeed
   * finished.
   */
  private fun handleLastBodyRead(uploadDataSink: UploadDataSink, filledByteBuffer: ByteBuffer) {
    // We reuse the same buffer for the END_OF_DATA read (it should be non-destructive and if
    // it overwrites what's in there we don't mind as that's an error anyway). We just need
    // to make sure we restore the original position afterwards. We don't use mark() / reset()
    // as the mark position can be invalidated by limit manipulation.
    val bufferPosition = filledByteBuffer.position()
    filledByteBuffer.position(0)

    val readResult = readFromOkHttp(filledByteBuffer)

    if (readResult != ReadResult.END_OF_BODY) {
      throw prepareBodyTooLongException(length, totalBytesReadFromOkHttp)
    }

    check(filledByteBuffer.position() == 0) {
      "END_OF_BODY reads shouldn't write anything to the buffer"
    }

    // revert the position change
    filledByteBuffer.position(bufferPosition)

    uploadDataSink.onReadSucceeded(false)
  }

  @SuppressWarnings("Interruption") // See comment on readKnownBodyLength.
  private fun readUnknownBodyLength(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
    try {
      val readResult = readFromOkHttp(byteBuffer)
      uploadDataSink.onReadSucceeded(readResult == ReadResult.END_OF_BODY)
    } catch (e: TimeoutException) {
      readTaskFuture!!.cancel(true)
      uploadDataSink.onReadError(IOException(e))
    } catch (e: ExecutionException) {
      readTaskFuture!!.cancel(true)
      uploadDataSink.onReadError(IOException(e))
    }
  }

  /**
   * Starts a background task to write OkHttp's request body to Cronet.
   *
   * Calling this method will start a background task in which OkHttp will start writing the request
   * body to Cronet.
   *
   * This method is idempotent. Calling it more than once has no effect. It is crucial, however, to
   * ensure it is called at least once - otherwise the request body will never be written to Cronet.
   *
   * This method is not thread-safe and is not expected to be called concurrently.
   */
  private fun ensureReadTaskStarted() {
    // We don't expect concurrent calls so a simple flag is sufficient
    if (readTaskFuture == null) {
      val currentBroker = broker
      readTaskFuture = readTaskExecutor.submit {
        try {
          val bufferedSink = currentBroker.buffer()
          okHttpRequestBody.writeTo(bufferedSink)
          // The user (RequestBody#writeTo) is done writing the request body.
          // At this point, the user might or might not have closed the sink.
          // Assume the sink might be already closed, so flush() cannot be called.

          // Close the sink. Upon the first call, close() will flush any
          // bytes remaining in the buffer, and will signal Cronet that we're done
          // writing the request body. Subsequent calls are no-ops. It is crucial to
          // call close() at least once. Otherwise, Cronet will be stuck waiting for
          // more data to come, which will never come. This will result in a timeout.
          bufferedSink.close()
        } catch (t: Throwable) {
          currentBroker.setBackgroundReadError(t)
        }
      }
    }
  }

  private fun readFromOkHttp(byteBuffer: ByteBuffer): ReadResult {
    val positionBeforeRead = byteBuffer.position()
    val readResult = getUninterruptibly(broker.enqueueBodyRead(byteBuffer), writeTimeoutMillis)
    val bytesRead = byteBuffer.position() - positionBeforeRead
    totalBytesReadFromOkHttp += bytesRead
    return readResult
  }

  @SuppressWarnings("Interruption") // See comment on readKnownBodyLength.
  override fun rewind(uploadDataSink: UploadDataSink) {
    if (okHttpRequestBody.isOneShot()) {
      uploadDataSink.onRewindError(UnsupportedOperationException("Body is one-shot"))
      return
    }

    // Interrupt the okHttpRequestBody.writeTo() call, if any. This hopefully compels the user's
    // RequestBody.writeTo() implementation to stop producing data that's going nowhere.
    //
    // Note: there may be subtle differences in behaviour with OkHttp here. If the thread gets
    // interrupted in UploadDataBodyBroker.write() while waiting for the next read() call from
    // HttpEngine (getPendingCronetRead())) then write() will throw, which is similar to what
    // OkHttp would do (although the exception type may differ). On the other hand, if the
    // thread is interrupted while UploadDataBodyBroker is waiting for the next write() call,
    // then it's the user code (okHttpRequestBody.writeTo()) that gets interrupted, which is
    // something that would not happen in standard OkHttp. This approach is a bit more efficient
    // because it stops user code from producing a pointless chunk that's going nowhere, at the
    // cost of a small deviation from standard OkHttp behavior.
    readTaskFuture?.cancel(true)
    readTaskFuture = null
    totalBytesReadFromOkHttp = 0
    // Swap out the broker so that any ongoing writes or errors (especially interruption errors)
    // are thrown away and do not affect the post-rewind state.
    broker = UploadBodyDataBroker()

    uploadDataSink.onRewindSucceeded()
  }

  companion object {
    private fun <T> getUninterruptibly(future: Future<T>, timeoutMillis: Long): T {
      var interrupted = false
      try {
        var remainingNanos = MILLISECONDS.toNanos(timeoutMillis)
        val end = System.nanoTime() + remainingNanos
        while (true) {
          try {
            return future.get(remainingNanos, NANOSECONDS)
          } catch (_: InterruptedException) {
            interrupted = true
            remainingNanos = end - System.nanoTime()
          }
        }
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt()
        }
      }
    }

    private fun prepareBodyTooLongException(
      expectedLength: Long,
      minActualLength: Long,
    ): IOException = IOException("Expected $expectedLength bytes but got at least $minActualLength")
  }
}
