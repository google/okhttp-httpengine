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
import android.net.http.UploadDataProvider as HttpEngineUploadDataProvider
import android.net.http.UploadDataSink
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import android.os.Build
import androidx.annotation.RequiresExtension
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS

/** Events posted from HttpEngine callbacks to the user thread. */
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
internal sealed interface Event {
  /** Terminal [UrlRequest.Callback] events after which HttpEngine emits no further callbacks. */
  sealed interface Terminal : Event

  /** [UploadDataProvider] callbacks that require a matching completion call on [sink]. */
  sealed interface Upload : Event {
    val sink: UploadDataSink
  }

  data class UploadRead(override val sink: UploadDataSink, val buffer: ByteBuffer) : Upload

  data class UploadRewind(override val sink: UploadDataSink) : Upload

  data class ResponseStarted(val info: UrlResponseInfo) : Event

  data class RedirectReceived(val info: UrlResponseInfo) : Event

  data object ReadCompleted : Event

  data object Succeeded : Terminal

  data class Failed(val exception: HttpException) : Terminal

  data object Canceled : Terminal
}

/**
 * Isolates all HttpEngine callbacks ([UrlRequest.Callback] and [UploadDataProvider]) and the
 * [Event] queue connecting the HttpEngine thread to the user thread:
 * 1. The [UrlRequest.Callback] and [UploadDataProvider] methods run on the HttpEngine thread (via a
 *    direct executor), hold no mutable state, and only enqueue [Event]s onto [events].
 * 2. The dequeue methods ([take], [takeUninterruptibly], [poll], [pollWithTimeout]) and state
 *    properties ([finished], [canceled]) are accessed exclusively on the user thread.
 */
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
internal class CallbackEventQueue : UrlRequest.Callback {
  /**
   * Events that HttpEngine reported through callbacks on the HttpEngine network thread, but have
   * not yet been dequeued by the user thread.
   *
   * In general, HttpEngine does not fire multiple callbacks in a row; the next callback can only
   * fire if we asked HttpEngine to continue. For this reason, this queue is expected to contain at
   * most one event at all times. The only exception is UploadRead events, which can be immediately
   * followed by another event if the upload is interrupted.
   */
  private val events = LinkedBlockingQueue<Event>()

  /** Signal whether the request is finished and no further callbacks will be emitted. */
  var finished = false
    private set

  /** Signal whether the request was canceled. */
  var canceled = false
    private set

  /**
   * Dequeues the next [Event], blocking until one is available or throwing [InterruptedIOException]
   * if the calling thread is interrupted.
   */
  @Throws(InterruptedIOException::class)
  fun take(): Event = runInterruptibly { events.take().also(::onEventDequeued) }

  /**
   * Dequeues the next [Event], blocking uninterruptibly until one is available.
   *
   * This should only be used during cancellation cleanup when we must wait for HttpEngine's
   * terminal callback even if the calling thread is already interrupted.
   */
  fun takeUninterruptibly(): Event {
    var interrupted = false
    try {
      while (true) {
        try {
          return events.take().also(::onEventDequeued)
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

  /** Dequeues the next [Event] if one is immediately available, or returns `null` if empty. */
  fun poll(): Event? = events.poll()?.also(::onEventDequeued)

  /**
   * Dequeues the next [Event] using an OkHttp timeout (`0L` means no timeout), throwing
   * [SocketTimeoutException] if the poll times out or [InterruptedIOException] if the calling
   * thread is interrupted.
   */
  @Throws(SocketTimeoutException::class, InterruptedIOException::class)
  fun pollWithTimeout(timeoutMillis: Long): Event {
    if (timeoutMillis == 0L) {
      return take()
    }
    return runInterruptibly { events.poll(timeoutMillis, MILLISECONDS)?.also(::onEventDequeued) }
      ?: throw SocketTimeoutException("timeout")
  }

  private inline fun <T> runInterruptibly(block: () -> T): T =
    try {
      block()
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
      throw InterruptedIOException("interrupted").apply { initCause(e) }
    }

  private fun onEventDequeued(event: Event) {
    if (event is Event.Terminal) {
      finished = true
    }
    if (event is Event.Canceled) {
      canceled = true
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

  inner class UploadDataProvider(private val contentLength: Long) : HttpEngineUploadDataProvider() {
    override fun getLength(): Long = contentLength

    override fun read(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
      events.add(Event.UploadRead(uploadDataSink, byteBuffer))
    }

    override fun rewind(uploadDataSink: UploadDataSink) {
      events.add(Event.UploadRewind(uploadDataSink))
    }
  }
}
