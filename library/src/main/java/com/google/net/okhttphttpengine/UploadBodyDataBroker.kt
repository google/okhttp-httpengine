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

import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import okio.Buffer
import okio.Sink
import okio.Timeout

internal class UploadBodyDataBroker : Sink {

  /**
   * The read request calls to [android.net.http.UploadDataProvider.read] associated with this
   * broker that we haven't started handling.
   *
   * We don't expect more than one parallel read call for a single request body provider.
   */
  private val pendingRead = ArrayBlockingQueue<Pair<ByteBuffer, CompletableFuture<ReadResult>>>(1)

  /**
   * Whether the sink has been closed.
   *
   * Calling close() has no practical use but we check that nobody tries to write to the sink after
   * closing it, which is an indication of misuse.
   */
  private val isClosed = AtomicBoolean()

  /**
   * The exception thrown by the body reading background thread, if any. The exception will be
   * rethrown every time someone attempts to continue reading the body.
   */
  private val backgroundReadThrowable = AtomicReference<Throwable>()

  /**
   * Indicates that Cronet is ready to receive another body part.
   *
   * This method is executed by Cronet's upload data provider and does not block. [callback] is
   * invoked when the read completes or fails.
   */
  fun enqueueBodyRead(
    readBuffer: ByteBuffer,
    timeoutMillis: Int,
    callback: (ReadResult?, Throwable?) -> Unit,
  ) {
    var backgroundThrowable = backgroundReadThrowable.get()
    if (backgroundThrowable != null) {
      callback(null, backgroundThrowable)
      return
    }
    val future = CompletableFuture<ReadResult>()
    future.whenComplete(callback)
    val entry = Pair(readBuffer, future)
    pendingRead.add(entry)

    if (timeoutMillis > 0 && !future.isDone) {
      val timer = CompletableFuture<Void?>().orTimeout(timeoutMillis.toLong(), MILLISECONDS)
      future.whenComplete { _, _ -> timer.cancel(false) }
      timer.whenComplete { _, throwable ->
        if (throwable is TimeoutException && pendingRead.remove(entry)) {
          future.completeExceptionally(throwable)
        }
      }
    }

    // Properly handle interleaving setBackgroundReadError / enqueueBodyRead calls.
    backgroundThrowable = backgroundReadThrowable.get()
    if (backgroundThrowable != null && pendingRead.remove(entry)) {
      future.completeExceptionally(backgroundThrowable)
    }
  }

  /**
   * Signals that reading the OkHttp body failed with the given throwable.
   *
   * This method is executed by the background OkHttp body reading thread.
   */
  fun setBackgroundReadError(t: Throwable) {
    backgroundReadThrowable.set(t)
    pendingRead.poll()?.second?.completeExceptionally(t)
  }

  /** This method is executed by the background OkHttp body reading thread. */
  @Throws(IOException::class)
  override fun write(source: Buffer, byteCount: Long) {
    // This is just a safeguard, close() is a no-op if the body length contract is honored.
    check(!isClosed.get())

    var bytesRemaining = byteCount

    while (bytesRemaining != 0L) {
      val (readBuffer, future) = getPendingCronetRead()

      val originalBufferLimit = readBuffer.limit()
      val bytesToDrain = minOf(originalBufferLimit.toLong(), bytesRemaining).toInt()

      readBuffer.limit(bytesToDrain)

      try {
        val bytesRead = source.read(readBuffer).toLong()
        if (bytesRead == -1L) {
          val e = IOException("The source has been exhausted but we expected more!")
          future.completeExceptionally(e)
          throw e
        }
        bytesRemaining -= bytesRead
        readBuffer.limit(originalBufferLimit)
        future.complete(ReadResult.SUCCESS)
      } catch (e: IOException) {
        future.completeExceptionally(e)
        throw e
      }
    }
  }

  private fun getPendingCronetRead(): Pair<ByteBuffer, CompletableFuture<ReadResult>> =
    try {
      pendingRead.take()
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
      throw IOException(
        "Interrupted while uploading request body - this may be due to the request body being rewinded"
      )
    }

  /**
   * Signals that we're done writing the request body and no future bytes will be sent.
   *
   * This method is idempotent. Upon the first call, this will signal Cronet that we're done writing
   * the request body. Subsequent calls are no-ops. It is crucial to call close() at least once.
   * Otherwise, Cronet will be stuck waiting for more data to come, which will eventually result in
   * a timeout.
   */
  @Throws(IOException::class)
  override fun close() {
    if (!isClosed.getAndSet(true)) {
      getPendingCronetRead().second.complete(ReadResult.END_OF_BODY)
    }
  }

  @Throws(IOException::class)
  override fun flush() {
    // Not necessary, we "flush" by sending the data to Cronet straight away when write() is called.
    // Note that this class is wrapped with a okio buffer so writes to the outer layer won't be
    // seen by this class immediately.
  }

  override fun timeout(): Timeout = Timeout.NONE

  enum class ReadResult {
    SUCCESS,
    END_OF_BODY,
  }
}
