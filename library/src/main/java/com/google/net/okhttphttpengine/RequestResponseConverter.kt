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

import android.net.TrafficStats
import android.net.http.HttpEngine
import android.net.http.UploadDataProvider
import android.net.http.UrlRequest
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresExtension
import androidx.annotation.VisibleForTesting
import java.io.IOException
import java.util.concurrent.Executor
import kotlin.time.Duration
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response

/**
 * Minimal handle over HttpEngine's [UrlRequest.Builder] configuration operations needed by
 * [RequestResponseConverter], enabling deterministic unit testing without mocking platform
 * [UrlRequest.Builder] instances.
 */
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
internal interface UrlRequestBuilderHandle {
  fun setHttpMethod(httpMethod: String)

  fun addHeader(header: String, value: String)

  fun setUploadDataProvider(uploadDataProvider: UploadDataProvider, executor: Executor)

  fun setTrafficStatsTag(tag: Int)

  fun setTrafficStatsUid(uid: Int)
}

@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
private class PlatformUrlRequestBuilderHandle(private val delegate: UrlRequest.Builder) :
  UrlRequestBuilderHandle {
  override fun setHttpMethod(httpMethod: String) {
    val unused = delegate.setHttpMethod(httpMethod)
  }

  override fun addHeader(header: String, value: String) {
    val unused = delegate.addHeader(header, value)
  }

  override fun setUploadDataProvider(uploadDataProvider: UploadDataProvider, executor: Executor) {
    val unused = delegate.setUploadDataProvider(uploadDataProvider, executor)
  }

  override fun setTrafficStatsTag(tag: Int) {
    val unused = delegate.setTrafficStatsTag(tag)
  }

  override fun setTrafficStatsUid(uid: Int) {
    val unused = delegate.setTrafficStatsUid(uid)
  }
}

/**
 * Reads [TrafficStats.getThreadStatsUid] with a runtime API 28 check to satisfy Android Lint's
 * `NewApi` check.
 *
 * Although [RequestResponseConverter] is only reachable on devices with S extension 7+ (API 31+),
 * `NewApi` does not infer `SDK_INT >= 31` from `@RequiresExtension(S, 7)`. Keeping this helper
 * outside the `@RequiresExtension`-annotated class also avoids Android Lint's `ObsoleteSdkInt`
 * false positive on `SDK_INT >= P` checks nested inside `@RequiresExtension`.
 */
private fun defaultThreadStatsUid(): Int =
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
    TrafficStats.getThreadStatsUid()
  } else {
    error("HttpEngine requires API 31+, got API ${Build.VERSION.SDK_INT}")
  }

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
    connectTimeout: Duration,
    readTimeout: Duration,
    writeTimeout: Duration,
    call: Call,
    callTimeout: CallTimeout,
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

    val upload =
      configureRequest(
        PlatformUrlRequestBuilderHandle(builder),
        okHttpRequest,
        writeTimeout,
        eventQueue,
        callTimeout,
      )

    val urlRequest = builder.build()
    // Avoid starting a UrlRequest if the call timed out during request setup (e.g. body sizing).
    callTimeout.checkNotExpired()
    if (call.isCanceled()) {
      throw IOException("Canceled")
    }
    val requestBodyWriter: RequestBodyWriter? =
      when (upload) {
        ConfiguredUpload.None -> null
        is ConfiguredUpload.ZeroLength -> {
          // HttpEngine requires a non-empty Content-Type header whenever an UploadDataProvider is
          // attached and never invokes UploadDataProvider.read() when getLength() == 0L. Drive
          // writeTo() directly on the calling thread before starting UrlRequest so side effects,
          // validation, isOneShot() state transitions, and errors match OkHttp without injecting a
          // spurious Content-Type header.
          RequestBodyWriter.writeZeroLengthBody(
            upload.body,
            writeTimeout,
            call::isCanceled,
            callTimeout,
          )
          null
        }
        is ConfiguredUpload.Streaming -> upload.writer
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
      RequestRunner(
          urlRequest,
          connectTimeout,
          readTimeout,
          writeTimeout,
          eventQueue,
          requestBodyWriter,
          callTimeout,
          expectsEmptyBody = { ResponseConverter.expectsEmptyBody(okHttpRequest, it) },
        )
        .execute()
    return bodySource.closeQuietlyOnThrow {
      ResponseConverter.toResponse(okHttpRequest, responseInfo, bodySource)
    }
  }

  internal sealed interface ConfiguredUpload {
    data object None : ConfiguredUpload

    class ZeroLength(val body: RequestBody) : ConfiguredUpload

    class Streaming(val writer: RequestBodyWriter) : ConfiguredUpload
  }

  companion object {
    private val globalHttpEngine: HttpEngine by lazy {
      HttpEngine.Builder(Config.getContext()).build()
    }
    private val DIRECT_EXECUTOR = Executor(Runnable::run)
    private const val CONTENT_LENGTH_HEADER_NAME = "Content-Length"
    private const val CONTENT_TYPE_HEADER_NAME = "Content-Type"
    private const val TRANSFER_ENCODING_HEADER_NAME = "Transfer-Encoding"
    private const val CONTENT_TYPE_HEADER_DEFAULT_VALUE = "application/octet-stream"
    private const val TAG = "HttpEngineTransportForOkHttp"

    /**
     * Configures [builder] from [okHttpRequest] (HTTP method, active thread [TrafficStats] tag and
     * UID, sanitized request headers, and upload data provider when a non-empty request body is
     * present) and returns the [ConfiguredUpload] describing how any request body should be driven.
     */
    @VisibleForTesting
    @Throws(IOException::class)
    internal fun configureRequest(
      builder: UrlRequestBuilderHandle,
      okHttpRequest: Request,
      writeTimeout: Duration,
      eventQueue: CallbackEventQueue,
      callTimeout: CallTimeout,
      getThreadStatsTag: () -> Int = TrafficStats::getThreadStatsTag,
      getThreadStatsUid: () -> Int = ::defaultThreadStatsUid,
    ): ConfiguredUpload {
      builder.setHttpMethod(okHttpRequest.method)
      applyTrafficStats(builder, getThreadStatsTag, getThreadStatsUid)

      val body = okHttpRequest.body
      if (body == null) {
        addHeaders(builder, buildRequestHeaders(okHttpRequest.headers))
        return ConfiguredUpload.None
      }

      // Evaluate contentLength() once so headers, UploadDataProvider, and RequestBodyWriter all
      // observe a single consistent value (avoiding duplicate work for bodies like FormBody or
      // file-backed bodies and TOCTOU mismatches between headers and upload framing).
      val contentLength = body.contentLength()
      addHeaders(builder, buildRequestHeaders(okHttpRequest.headers, body, contentLength))

      if (contentLength == 0L) {
        return ConfiguredUpload.ZeroLength(body)
      }

      // UploadDataProvider methods are lightweight and only enqueue events onto eventQueue, while
      // the actual RequestBody reading runs on the caller's thread. Use a direct executor to
      // avoid extra thread hops.
      builder.setUploadDataProvider(eventQueue.UploadDataProvider(contentLength), DIRECT_EXECUTOR)
      return ConfiguredUpload.Streaming(
        RequestBodyWriter(body, contentLength, writeTimeout, eventQueue, callTimeout)
      )
    }

    /**
     * Forwards the calling thread's active [TrafficStats] tag and UID to [builder] when set (i.e.
     * not [TrafficStats.UNSUPPORTED]), emulating standard OkHttp's inheritance of thread-local
     * socket tags.
     *
     * Leaving [builder] unset when the thread-local value is [TrafficStats.UNSUPPORTED] (`-1`, the
     * default and the sentinel written by [TrafficStats.clearThreadStatsTag] /
     * [TrafficStats.clearThreadStatsUid]) preserves `HttpEngine`'s default untagged socket state
     * and avoids unnecessary socket-tagging overhead.
     */
    private fun applyTrafficStats(
      builder: UrlRequestBuilderHandle,
      getThreadStatsTag: () -> Int,
      getThreadStatsUid: () -> Int,
    ) {
      val tag = getThreadStatsTag()
      if (tag != TrafficStats.UNSUPPORTED) {
        builder.setTrafficStatsTag(tag)
      }
      val uid = getThreadStatsUid()
      if (uid != TrafficStats.UNSUPPORTED) {
        builder.setTrafficStatsUid(uid)
      }
    }

    private fun addHeaders(builder: UrlRequestBuilderHandle, headers: Headers) {
      for (i in 0 until headers.size) {
        builder.addHeader(headers.name(i), headers.value(i))
      }
    }

    /**
     * Resolves the outgoing request headers for a bodyless `HttpEngine` request by stripping
     * framing headers (`Transfer-Encoding` and `Content-Length`).
     */
    @VisibleForTesting
    internal fun buildRequestHeaders(requestHeaders: Headers): Headers =
      stripFramingHeaders(requestHeaders).build()

    /**
     * Resolves the outgoing request headers for an `HttpEngine` request with [body] and its
     * pre-evaluated [contentLength], reconciling OkHttp's `BridgeInterceptor` semantics with
     * `HttpEngine`'s header-handling quirks.
     */
    @VisibleForTesting
    internal fun buildRequestHeaders(
      requestHeaders: Headers,
      body: RequestBody,
      contentLength: Long,
    ): Headers {
      val headersBuilder = stripFramingHeaders(requestHeaders)
      applyContentTypeHeader(headersBuilder, body, contentLength)
      applyContentLengthHeader(headersBuilder, contentLength)
      return headersBuilder.build()
    }

    /**
     * Copies [requestHeaders] into a [Headers.Builder] with `Transfer-Encoding` and
     * `Content-Length` stripped:
     * - When a body is present, stripping matches OkHttp (`BridgeInterceptor` overrides user
     *   `Transfer-Encoding` and `Content-Length`) and works around `HttpEngine`
     *   (`HttpNetworkTransaction`) merging caller-supplied `UrlRequest` headers over its own
     *   framing headers; once stripped, `HttpEngine` automatically emits `Transfer-Encoding:
     *   chunked` for unknown-length (`-1L`) uploads on HTTP/1.1 and omits it on HTTP/2 and HTTP/3.
     * - When no body is present, stripping works around `HttpEngine` forwarding caller-supplied
     *   `Transfer-Encoding` (on HTTP/1.1) and `Content-Length` (on HTTP/1.1, HTTP/2, and HTTP/3)
     *   verbatim even though no `UploadDataProvider` is attached, preventing TE.0 / CL.0 framing
     *   desynchronization and RFC 9113 §8.1.1 violations (consistent with [FollowUpHandler]).
     */
    private fun stripFramingHeaders(requestHeaders: Headers): Headers.Builder =
      requestHeaders
        .newBuilder()
        .removeAll(TRANSFER_ENCODING_HEADER_NAME)
        .removeAll(CONTENT_LENGTH_HEADER_NAME)

    /**
     * Resolves the `Content-Type` header on [headersBuilder] for a request with [body]:
     * - Overriding with `RequestBody.contentType()` when non-null is for consistency with OkHttp
     *   (`BridgeInterceptor`).
     * - Defaulting to `application/octet-stream` when an upload provider will be attached
     *   (`contentLength != 0L`) and no non-blank `Content-Type` header is present works around an
     *   `HttpEngine` limitation: `HttpEngine` requires a non-empty `Content-Type` whenever an
     *   `UploadDataProvider` is set.
     */
    private fun applyContentTypeHeader(
      headersBuilder: Headers.Builder,
      body: RequestBody,
      contentLength: Long,
    ) {
      val contentType = body.contentType()
      if (contentType != null) {
        headersBuilder[CONTENT_TYPE_HEADER_NAME] = contentType.toString()
      } else if (contentLength != 0L && headersBuilder[CONTENT_TYPE_HEADER_NAME].isNullOrBlank()) {
        Log.w(
          TAG,
          "HttpEngine OkHttp transport was passed a request body with a missing or empty" +
            " Content-Type header. This is not supported by HttpEngine. Content-Type has been" +
            " overridden to \"$CONTENT_TYPE_HEADER_DEFAULT_VALUE\"",
          Exception(),
        )
        headersBuilder[CONTENT_TYPE_HEADER_NAME] = CONTENT_TYPE_HEADER_DEFAULT_VALUE
      }
    }

    /**
     * Sets the `Content-Length` header on [headersBuilder] when [contentLength] is known (`!=
     * -1L`).
     *
     * When a body has a known length, setting `Content-Length` matches OkHttp (`BridgeInterceptor`)
     * and works around `HttpEngine` both merging conflicting user `Content-Length` headers over its
     * own upload framing (`contentLength > 0L`) and omitting `Content-Length: 0` when no
     * `UploadDataProvider` is attached (`contentLength == 0L`). When [contentLength] is `-1L`,
     * `Content-Length` remains stripped (matching OkHttp and preventing `HttpEngine` from emitting
     * a user-supplied `Content-Length` alongside chunked/streaming upload framing).
     */
    private fun applyContentLengthHeader(headersBuilder: Headers.Builder, contentLength: Long) {
      if (contentLength != -1L) {
        headersBuilder[CONTENT_LENGTH_HEADER_NAME] = contentLength.toString()
      }
    }

    @Throws(IOException::class)
    fun execute(
      okHttpRequest: Request,
      connectTimeout: Duration,
      readTimeout: Duration,
      writeTimeout: Duration,
      call: Call,
      callTimeout: CallTimeout,
    ): Response =
      RequestResponseConverter(globalHttpEngine)
        .convert(okHttpRequest, connectTimeout, readTimeout, writeTimeout, call, callTimeout)
  }
}
