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
import android.net.http.UrlRequest
import android.util.Log
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import okhttp3.Request
import okhttp3.Response

/** Converts OkHttp requests to Cronet requests. */
internal class RequestResponseConverter(
  private val cronetEngine: HttpEngine,
  private val requestBodyReaderExecutor: ExecutorService,
  private val responseConverter: ResponseConverter,
) {
  /**
   * Converts OkHttp's [Request] to a corresponding Cronet's [UrlRequest].
   *
   * Since Cronet doesn't have a notion of a Response, which is handled entirely from the callbacks,
   * this method also returns a [java.util.concurrent.Future] like object the caller should use to
   * obtain the matching [Response] for the given request. For example:
   * ```
   * RequestResponseConverter converter = ...
   * CronetRequestAndOkHttpResponse reqResp = converter.convert(okHttpRequest);
   * reqResp.getRequest.start();
   *
   * // Will block until status code, headers... are available
   * Response okHttpResponse = reqResp.getResponse();
   *
   * // use OkHttp Response as usual
   * ```
   */
  fun convert(
    okHttpRequest: Request,
    readTimeoutMillis: Int,
    writeTimeoutMillis: Int,
  ): CronetRequestAndOkHttpResponse {
    val callback = OkHttpBridgeRequestCallback(readTimeoutMillis.toLong())

    // The OkHttp request callback methods are lightweight, the heavy lifting is done by OkHttp /
    // app owned threads. Use a direct executor to avoid extra thread hops.
    val builder =
      cronetEngine
        .newUrlRequestBuilder(okHttpRequest.url.toString(), DIRECT_EXECUTOR, callback)
        .setDirectExecutorAllowed(true)

    builder.setHttpMethod(okHttpRequest.method)

    for (i in 0 until okHttpRequest.headers.size) {
      builder.addHeader(okHttpRequest.headers.name(i), okHttpRequest.headers.value(i))
    }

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
        // If UploadDataProvider is set, Cronet requires a non-empty Content-Type header.
        val contentTypeHeader = okHttpRequest.header(CONTENT_TYPE_HEADER_NAME)
        if (contentType == null && contentTypeHeader.isNullOrBlank()) {
          Log.w(
            TAG,
            "Cronet OkHttp transport was passed a request body with a missing or empty" +
              " Content-Type header. This is not supported by Cronet. Content-Type has been" +
              " overridden to \"$CONTENT_TYPE_HEADER_DEFAULT_VALUE\"",
            Exception(),
          )
          builder.addHeader(CONTENT_TYPE_HEADER_NAME, CONTENT_TYPE_HEADER_DEFAULT_VALUE)
        }

        // RequestBodyConverter methods are non-blocking (reads complete asynchronously from
        // requestBodyReaderExecutor), so use a direct executor to avoid extra thread hops.
        builder.setUploadDataProvider(
          RequestBodyConverter(body, contentLength, requestBodyReaderExecutor, writeTimeoutMillis),
          DIRECT_EXECUTOR,
        )
      }
    }

    val urlRequest = builder.build()
    return CronetRequestAndOkHttpResponse(
      urlRequest,
      createResponseSupplier(okHttpRequest, urlRequest, callback),
    )
  }

  private fun createResponseSupplier(
    request: Request,
    urlRequest: UrlRequest,
    callback: OkHttpBridgeRequestCallback,
  ): ResponseSupplier = ResponseSupplier {
    val (responseInfo, bodySource) = callback.waitForResponseHeaders(urlRequest)
    responseConverter.toResponse(request, responseInfo, bodySource)
  }

  /** A [java.util.concurrent.Future] like holder for OkHttp's [Response]. */
  fun interface ResponseSupplier {
    fun getResponse(): Response
  }

  /** A simple data class for bundling Cronet request and OkHttp response. */
  class CronetRequestAndOkHttpResponse(
    val request: UrlRequest,
    private val responseSupplier: ResponseSupplier,
  ) {
    fun getResponse(): Response = responseSupplier.getResponse()
  }

  private companion object {
    private val DIRECT_EXECUTOR = Executor(Runnable::run)
    private const val CONTENT_LENGTH_HEADER_NAME = "Content-Length"
    private const val CONTENT_TYPE_HEADER_NAME = "Content-Type"
    private const val CONTENT_TYPE_HEADER_DEFAULT_VALUE = "application/octet-stream"
    private const val TAG = "CronetTransportForOkHttp"
  }
}
