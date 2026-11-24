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

import android.net.http.HttpEngine
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresExtension
import java.io.IOException
import java.util.concurrent.Executor
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Request
import okhttp3.Response

/** Converts OkHttp requests to HttpEngine requests and executes them. */
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
internal class RequestResponseConverter(private val httpEngine: HttpEngine) {
  /**
   * Converts OkHttp's [Request] to a corresponding HttpEngine `UrlRequest`, starts it on [call],
   * drives any request body upload on the calling thread, and blocks until the OkHttp [Response]
   * headers are available.
   */
  @Throws(IOException::class)
  fun convert(
    okHttpRequest: Request,
    readTimeoutMillis: Int,
    writeTimeoutMillis: Int,
    call: Call,
  ): Response {
    if (call.isCanceled()) {
      throw IOException("Canceled")
    }

    val eventQueue = CallbackEventQueue()

    // The CallbackEventQueue methods are lightweight and only enqueue events onto the queue; the
    // heavy lifting is done by OkHttp / app owned threads. Use a direct executor to avoid extra
    // thread hops.
    val builder =
      httpEngine
        .newUrlRequestBuilder(okHttpRequest.url.toString(), DIRECT_EXECUTOR, eventQueue)
        .setDirectExecutorAllowed(true)

    builder.setHttpMethod(okHttpRequest.method)

    for (i in 0 until okHttpRequest.headers.size) {
      builder.addHeader(okHttpRequest.headers.name(i), okHttpRequest.headers.value(i))
    }

    var requestBodyWriter: RequestBodyWriter? = null
    val body = okHttpRequest.body
    if (body != null) {
      val contentLength = body.contentLength()
      // If provided by the user, set the RequestBody.contentType(). This matches OkHttp behavior.
      val contentType = body.contentType()
      if (contentType != null) {
        builder.addHeader(CONTENT_TYPE_HEADER_NAME, contentType.toString())
      }

      if (okHttpRequest.header(CONTENT_LENGTH_HEADER_NAME) == null && contentLength != -1L) {
        builder.addHeader(CONTENT_LENGTH_HEADER_NAME, contentLength.toString())
      }

      if (contentLength != 0L) {
        // If UploadDataProvider is set, HttpEngine requires a non-empty Content-Type header.
        val contentTypeHeader = okHttpRequest.header(CONTENT_TYPE_HEADER_NAME)
        if (contentType == null && contentTypeHeader.isNullOrBlank()) {
          Log.w(
            TAG,
            "HttpEngine OkHttp transport was passed a request body with a missing or empty" +
              " Content-Type header. This is not supported by HttpEngine. Content-Type has been" +
              " overridden to \"$CONTENT_TYPE_HEADER_DEFAULT_VALUE\"",
            Exception(),
          )
          builder.addHeader(CONTENT_TYPE_HEADER_NAME, CONTENT_TYPE_HEADER_DEFAULT_VALUE)
        }

        // UploadDataProvider methods are lightweight and only enqueue events onto eventQueue, while
        // the actual RequestBody reading runs on the caller's thread. Use a direct executor to
        // avoid extra thread hops.
        builder.setUploadDataProvider(eventQueue.UploadDataProvider(contentLength), DIRECT_EXECUTOR)
        requestBodyWriter =
          RequestBodyWriter(body, contentLength, writeTimeoutMillis.toLong(), eventQueue)
      }
    }

    val urlRequest = builder.build()
    if (call.isCanceled()) {
      throw IOException("Canceled")
    }
    // Register the cancellation listener only after starting the request because
    // UrlRequest.start() must not be called if cancel() has already been called. Then re-check
    // isCanceled() afterwards so a cancellation racing with start()/addEventListener() is not
    // missed. Note calling UrlRequest.cancel() multiple times is always safe - subsequent calls
    // are no-ops.
    urlRequest.start()
    // Performance optimization opportunity: this code runs on every redirect, which may
    // result in an accumulation of "dead" event listeners as everything is happening on the
    // same `Call`. This is likely benign as the objects involved are lightweight and there is
    // a hard limit on the number of redirects.
    call.addEventListener(
      object : EventListener() {
        override fun canceled(call: Call) {
          urlRequest.cancel()
        }
      }
    )
    if (call.isCanceled()) {
      urlRequest.cancel()
    }
    val (responseInfo, bodySource) =
      RequestRunner(urlRequest, readTimeoutMillis.toLong(), eventQueue, requestBodyWriter).execute()
    return ResponseConverter.toResponse(okHttpRequest, responseInfo, bodySource)
  }

  companion object {
    private val globalHttpEngine: HttpEngine by lazy {
      HttpEngine.Builder(Config.getContext()).build()
    }
    private val DIRECT_EXECUTOR = Executor(Runnable::run)
    private const val CONTENT_LENGTH_HEADER_NAME = "Content-Length"
    private const val CONTENT_TYPE_HEADER_NAME = "Content-Type"
    private const val CONTENT_TYPE_HEADER_DEFAULT_VALUE = "application/octet-stream"
    private const val TAG = "HttpEngineTransportForOkHttp"

    @Throws(IOException::class)
    fun execute(
      okHttpRequest: Request,
      readTimeoutMillis: Int,
      writeTimeoutMillis: Int,
      call: Call,
    ): Response =
      RequestResponseConverter(globalHttpEngine)
        .convert(okHttpRequest, readTimeoutMillis, writeTimeoutMillis, call)
  }
}
