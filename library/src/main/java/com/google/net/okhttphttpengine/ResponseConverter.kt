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

import android.net.http.UrlResponseInfo
import android.os.Build
import androidx.annotation.RequiresExtension
import java.net.ProtocolException
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Source
import okio.buffer

/**
 * Converts HttpEngine's responses (or, more precisely, its chunks as they come from HttpEngine's
 * [android.net.http.UrlRequest.Callback]), to OkHttp's [Response].
 */
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
internal object ResponseConverter {
  private const val CONTENT_LENGTH_HEADER_NAME = "Content-Length"
  private const val CONTENT_TYPE_HEADER_NAME = "Content-Type"
  private const val CONTENT_ENCODING_HEADER_NAME = "Content-Encoding"

  // https://source.chromium.org/search?q=symbol:FilterSourceStream::ParseEncodingType%20f:cc
  private val ENCODINGS_HANDLED_BY_HTTP_ENGINE = setOf("br", "deflate", "gzip", "x-gzip")

  /**
   * Creates an OkHttp's Response from the HttpEngine [UrlResponseInfo] and body [Source].
   *
   * This method doesn't fetch the entire body response. As a result, subsequent calls to the
   * result's [Response.body] methods might block further.
   */
  fun toResponse(request: Request, responseInfo: UrlResponseInfo, bodySource: Source): Response =
    createResponse(request, responseInfo, bodySource).build()

  private fun createResponse(
    request: Request,
    responseInfo: UrlResponseInfo,
    bodySource: Source,
  ): Response.Builder {
    val responseBuilder = Response.Builder()

    val contentType = getLastHeaderValue(CONTENT_TYPE_HEADER_NAME, responseInfo)

    // If all content encodings are those known to HttpEngine natively, HttpEngine decodes the body
    // stream. Otherwise, it's sent to the callbacks verbatim. For consistency with OkHttp, we
    // only leave the Content-Encoding headers if HttpEngine didn't decode the request. Similarly,
    // for consistency, we strip the Content-Length header of decoded responses.

    // Theoretically, the content encodings can be scattered across multiple comma separated
    // Content-Encoding headers. This list contains individual encodings.
    val contentEncodingItems =
      responseInfo.headers.asMap[CONTENT_ENCODING_HEADER_NAME]
        .orEmpty()
        .flatMap { it.split(',') }
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    val keepEncodingAffectedHeaders =
      contentEncodingItems.isEmpty() ||
        !ENCODINGS_HANDLED_BY_HTTP_ENGINE.containsAll(contentEncodingItems)

    val contentLengthString =
      if (keepEncodingAffectedHeaders) {
        getLastHeaderValue(CONTENT_LENGTH_HEADER_NAME, responseInfo)
      } else {
        null
      }

    responseBuilder
      .request(request)
      .code(responseInfo.httpStatusCode)
      .message(responseInfo.httpStatusText)
      .protocol(convertProtocol(responseInfo.negotiatedProtocol))
      .body(
        createResponseBody(
          request,
          responseInfo.httpStatusCode,
          contentType,
          contentLengthString,
          bodySource,
        )
      )

    for ((key, value) in responseInfo.headers.asList) {
      val copyHeader =
        keepEncodingAffectedHeaders ||
          (!key.equals(CONTENT_LENGTH_HEADER_NAME, ignoreCase = true) &&
            !key.equals(CONTENT_ENCODING_HEADER_NAME, ignoreCase = true))
      if (copyHeader) {
        responseBuilder.addHeader(key, value)
      }
    }

    return responseBuilder
  }

  /**
   * Creates an OkHttp's ResponseBody from the OkHttp-HttpEngine bridging callback.
   *
   * As long as the callback's `UrlResponseInfo` is available this method is non-blocking. However,
   * this method doesn't fetch the entire body response. As a result, subsequent calls to
   * [ResponseBody] methods might block further to fetch parts of the body.
   */
  private fun createResponseBody(
    request: Request,
    httpStatusCode: Int,
    contentType: String?,
    contentLengthString: String?,
    bodySource: Source,
  ): ResponseBody {
    // Ignore content-length header for HEAD requests (consistency with OkHttp)
    val contentLength: Long =
      if (request.method == "HEAD") {
        0
      } else {
        // TODO: add logging on NumberFormatException
        contentLengthString?.toLongOrNull() ?: -1
      }

    // Check for absence of body in No Content / Reset Content responses (OkHttp consistency)
    if ((httpStatusCode == 204 || httpStatusCode == 205) && contentLength > 0) {
      throw ProtocolException(
        "HTTP $httpStatusCode had non-zero Content-Length: $contentLengthString"
      )
    }

    return bodySource.buffer().asResponseBody(contentType?.toMediaTypeOrNull(), contentLength)
  }

  /** Converts HttpEngine's negotiated protocol string to OkHttp's [Protocol]. */
  private fun convertProtocol(negotiatedProtocol: String): Protocol =
    // See
    // https://www.iana.org/assignments/tls-extensiontype-values/tls-extensiontype-values.xhtml#alpn-protocol-ids
    when {
      // TODO: Should be h3 for newer OkHttp
      "quic" in negotiatedProtocol || "h3" in negotiatedProtocol -> Protocol.QUIC
      "spdy" in negotiatedProtocol || "h2" in negotiatedProtocol -> Protocol.HTTP_2
      "http/1.1" in negotiatedProtocol -> Protocol.HTTP_1_1
      else -> Protocol.HTTP_1_0
    }

  /** Returns the last header value for the given name, or null if the header isn't present. */
  private fun getLastHeaderValue(name: String, responseInfo: UrlResponseInfo): String? =
    responseInfo.headers.asMap[name]?.lastOrNull()
}
