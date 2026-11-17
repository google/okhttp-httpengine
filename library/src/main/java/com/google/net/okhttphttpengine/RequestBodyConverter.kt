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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import okhttp3.RequestBody
import okio.buffer

/**
 * An [UploadDataProvider] that bridges OkHttp's [RequestBody] to Cronet without holding the entire
 * request body in memory.
 * 1. [RequestBody.writeTo] is invoked on the body in a background task, where the sink blocks until
 *    Cronet requests data.
 * 2. A non-blocking call to [UploadDataProvider.read] enqueues Cronet's buffer, unblocking the
 *    background sink to copy a chunk of the body into the buffer and invoke
 *    [UploadDataSink.onReadSucceeded], before blocking again until the next read.
 *
 * This is repeated until the entire body has been read.
 */
internal class RequestBodyConverter(
  private val okHttpRequestBody: RequestBody,
  private val readTaskExecutor: ExecutorService,
  private val writeTimeoutMillis: Int,
) : UploadDataProvider() {
  @Volatile private var broker = UploadBodyDataBroker()

  /** The future for the task that reads the OkHttp request body in the background. */
  @Volatile private var readTaskFuture: Future<*>? = null

  /** The number of bytes we read from the OkHttp body thus far. */
  @Volatile private var totalBytesReadFromOkHttp: Long = 0

  init {
    require(writeTimeoutMillis >= 0)
  }

  @Throws(IOException::class) override fun getLength(): Long = okHttpRequestBody.contentLength()

  @Throws(IOException::class)
  override fun read(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
    ensureReadTaskStarted()

    val expectedLength = length
    if (expectedLength == -1L) {
      readUnknownBodyLength(uploadDataSink, byteBuffer)
    } else {
      readKnownBodyLength(uploadDataSink, byteBuffer, expectedLength)
    }
  }

  private fun readKnownBodyLength(
    uploadDataSink: UploadDataSink,
    byteBuffer: ByteBuffer,
    expectedLength: Long,
  ) {
    val currentReadTask = readTaskFuture
    readFromOkHttp(uploadDataSink, byteBuffer) { readResult ->
      if (totalBytesReadFromOkHttp > expectedLength) {
        failRead(
          uploadDataSink,
          currentReadTask,
          prepareBodyTooLongException(expectedLength, totalBytesReadFromOkHttp),
        )
        return@readFromOkHttp
      }

      if (totalBytesReadFromOkHttp < expectedLength) {
        when (readResult) {
          ReadResult.SUCCESS -> uploadDataSink.onReadSucceeded(false)
          ReadResult.END_OF_BODY ->
            failRead(
              uploadDataSink,
              currentReadTask,
              IOException("The source has been exhausted but we expected more data!"),
            )
        }
        return@readFromOkHttp
      }
      // Else we're handling what's supposed to be the last chunk
      handleLastBodyRead(uploadDataSink, byteBuffer, expectedLength)
    }
  }

  /**
   * The last body read is special for fixed length bodies - if Cronet receives exactly the right
   * amount of data it won't ask for more, even if there is more data in the stream. As a result,
   * when we read the advertised number of bytes, we need to make sure that the stream is indeed
   * finished.
   */
  private fun handleLastBodyRead(
    uploadDataSink: UploadDataSink,
    filledByteBuffer: ByteBuffer,
    expectedLength: Long,
  ) {
    // We reuse the same buffer for the END_OF_DATA read (it should be non-destructive and if
    // it overwrites what's in there we don't mind as that's an error anyway). We just need
    // to make sure we restore the original position afterwards. We don't use mark() / reset()
    // as the mark position can be invalidated by limit manipulation.
    val currentReadTask = readTaskFuture
    val bufferPosition = filledByteBuffer.position()
    filledByteBuffer.position(0)

    readFromOkHttp(uploadDataSink, filledByteBuffer) { readResult ->
      if (readResult != ReadResult.END_OF_BODY) {
        failRead(
          uploadDataSink,
          currentReadTask,
          prepareBodyTooLongException(expectedLength, totalBytesReadFromOkHttp),
        )
        return@readFromOkHttp
      }

      check(filledByteBuffer.position() == 0) {
        "END_OF_BODY reads shouldn't write anything to the buffer"
      }

      // revert the position change
      filledByteBuffer.position(bufferPosition)

      uploadDataSink.onReadSucceeded(false)
    }
  }

  private fun readUnknownBodyLength(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
    readFromOkHttp(uploadDataSink, byteBuffer) { readResult ->
      uploadDataSink.onReadSucceeded(readResult == ReadResult.END_OF_BODY)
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

  private fun readFromOkHttp(
    uploadDataSink: UploadDataSink,
    byteBuffer: ByteBuffer,
    onSuccess: (ReadResult) -> Unit,
  ) {
    val currentBroker = broker
    val currentReadTask = readTaskFuture
    val positionBeforeRead = byteBuffer.position()
    currentBroker.enqueueBodyRead(byteBuffer, writeTimeoutMillis) { readResult, throwable ->
      if (currentBroker !== broker) {
        return@enqueueBodyRead
      }
      if (throwable != null) {
        failRead(uploadDataSink, currentReadTask, throwable)
        return@enqueueBodyRead
      }
      val bytesRead = byteBuffer.position() - positionBeforeRead
      totalBytesReadFromOkHttp += bytesRead
      onSuccess(checkNotNull(readResult))
    }
  }

  // We deliberately interrupt the background body-reading task on error/timeout so
  // UploadBodyDataBroker#getPendingCronetRead (which blocks on pendingRead.take()) unblocks
  // and terminates instead of leaking the executor thread.
  @SuppressWarnings("Interruption")
  private fun failRead(uploadDataSink: UploadDataSink, readTask: Future<*>?, cause: Throwable) {
    uploadDataSink.onReadError(cause as? IOException ?: IOException(cause))
    readTask?.cancel(true)
  }

  @SuppressWarnings("Interruption") // See comment on failRead.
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

  @SuppressWarnings("Interruption") // See comment on failRead.
  override fun close() {
    readTaskFuture?.cancel(true)
  }

  companion object {
    private fun prepareBodyTooLongException(
      expectedLength: Long,
      minActualLength: Long,
    ): IOException = IOException("Expected $expectedLength bytes but got at least $minActualLength")
  }
}
