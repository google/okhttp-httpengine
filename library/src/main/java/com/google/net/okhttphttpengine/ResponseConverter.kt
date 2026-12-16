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
  private const val TRANSFER_ENCODING_HEADER_NAME = "Transfer-Encoding"

  private const val HTTP_CONTINUE = 100
  private const val HTTP_OK = 200
  private const val HTTP_NO_CONTENT = 204
  private const val HTTP_RESET_CONTENT = 205
  private const val HTTP_NOT_MODIFIED = 304

  // https://source.chromium.org/search?q=symbol:FilterSourceStream::ParseEncodingType%20f:cc
  private val ENCODINGS_HANDLED_BY_HTTP_ENGINE = setOf("br", "deflate", "gzip", "x-gzip")

  /**
   * Returns `true` if the response is known from the request method and response headers to have an
   * empty body (`HEAD`, `1xx`, `204`, `304`, or `Content-Length: 0`), matching OkHttp's
   * `promisesBody()` / `reportedContentLength() == 0L` semantics.
   *
   * Returns `false` for invalid combinations that must fail later during response conversion (such
   * as `204`/`205` with positive `Content-Length`), HTTP/1.x `Transfer-Encoding: chunked`, and
   * responses whose `Content-Length` applies to a compressed stream decoded by HttpEngine.
   */
  fun expectsEmptyBody(request: Request, responseInfo: UrlResponseInfo): Boolean {
    val protocol = convertProtocol(responseInfo.negotiatedProtocol)
    val isChunked = isHttp1Chunked(protocol, responseInfo)
    val contentLengthString =
      if (keepEncodingAffectedHeaders(responseInfo)) {
        getLastHeaderValue(CONTENT_LENGTH_HEADER_NAME, responseInfo)
      } else {
        null
      }
    return reportedContentLength(
      request,
      responseInfo.httpStatusCode,
      contentLengthString,
      isChunked,
    ) == 0L
  }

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

    val keepEncodingAffectedHeaders = keepEncodingAffectedHeaders(responseInfo)

    val contentLengthString =
      if (keepEncodingAffectedHeaders) {
        getLastHeaderValue(CONTENT_LENGTH_HEADER_NAME, responseInfo)
      } else {
        null
      }

    val protocol = convertProtocol(responseInfo.negotiatedProtocol)
    val isChunked = isHttp1Chunked(protocol, responseInfo)

    responseBuilder
      .request(request)
      .code(responseInfo.httpStatusCode)
      .message(responseInfo.httpStatusText)
      .protocol(protocol)
      .body(
        createResponseBody(
          request,
          responseInfo.httpStatusCode,
          contentType,
          contentLengthString,
          isChunked,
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
    isChunked: Boolean,
    bodySource: Source,
  ): ResponseBody {
    val contentLength =
      reportedContentLength(request, httpStatusCode, contentLengthString, isChunked)

    // Check for absence of body in No Content / Reset Content responses (OkHttp consistency)
    if (
      (httpStatusCode == HTTP_NO_CONTENT || httpStatusCode == HTTP_RESET_CONTENT) &&
        contentLength > 0
    ) {
      val exception =
        ProtocolException("HTTP $httpStatusCode had non-zero Content-Length: $contentLength")
      try {
        bodySource.close()
      } catch (suppressed: Throwable) {
        exception.addSuppressed(suppressed)
      }
      throw exception
    }

    return bodySource.buffer().asResponseBody(contentType?.toMediaTypeOrNull(), contentLength)
  }

  /**
   * Computes [ResponseBody.contentLength] matching OkHttp's `ExchangeCodec.reportedContentLength`
   * and `Response.promisesBody` semantics:
   * - `HEAD` responses never promise a body and always report `0L`, ignoring `Content-Length`.
   * - `1xx`, `204`, and `304` responses report `0L` unless a parseable `Content-Length` header
   *   (other than `-1`) or HTTP/1.x `Transfer-Encoding: chunked` header is present, in which case
   *   the framing header is honored (e.g., `304` with `Content-Length` reporting the selected
   *   representation's length, or `204` with a positive `Content-Length` subsequently rejected with
   *   `ProtocolException`).
   * - Non-`HEAD` HTTP/1.x responses with `Transfer-Encoding: chunked` report `-1L`, overriding any
   *   conflicting `Content-Length` header (RFC 9112 §6.3).
   * - All other responses (including `205 Reset Content`, which OkHttp frames normally) report the
   *   parsed `Content-Length` header value, or `-1L` if absent or unparseable.
   */
  private fun reportedContentLength(
    request: Request,
    httpStatusCode: Int,
    contentLengthString: String?,
    isChunked: Boolean,
  ): Long {
    // HEAD requests never yield a body regardless of the response headers (consistency with
    // OkHttp's Response.promisesBody()).
    if (request.method == "HEAD") {
      return 0L
    }

    // TODO: add logging on NumberFormatException
    val headerContentLength: Long = contentLengthString?.toLongOrNull() ?: -1L
    val isBodylessStatusCode =
      httpStatusCode in HTTP_CONTINUE until HTTP_OK ||
        httpStatusCode == HTTP_NO_CONTENT ||
        httpStatusCode == HTTP_NOT_MODIFIED
    val promisesBody = !isBodylessStatusCode || headerContentLength != -1L || isChunked

    return when {
      !promisesBody -> 0L
      isChunked -> -1L
      else -> headerContentLength
    }
  }

  /** Converts HttpEngine's negotiated protocol string to OkHttp's [Protocol]. */
  private fun convertProtocol(negotiatedProtocol: String): Protocol =
    // See Chromium's net/http/http_connection_info.cc and net/socket/next_proto.cc for the
    // strings emitted by HttpEngine's UrlResponseInfo.getNegotiatedProtocol(), and
    // https://www.iana.org/assignments/tls-extensiontype-values/tls-extensiontype-values.xhtml#alpn-protocol-ids.
    when {
      // Check "h3" before "quic" because Chromium reports IETF QUIC v2 (RFC 9369) HTTP/3 as
      // "h3/quic2draft08". Matches OkHttp's Protocol.get() prefix matching for "h3" drafts.
      negotiatedProtocol.startsWith("h3") -> Protocol.HTTP_3
      // Check "quic" before "spdy" because legacy Cronet strings like "quic/1+spdy/3" contain
      // both, and gQUIC strings like "http/2+quic/46" do not start with "quic".
      "quic" in negotiatedProtocol -> Protocol.QUIC
      negotiatedProtocol.startsWith("h2") || negotiatedProtocol.startsWith("spdy") ->
        Protocol.HTTP_2
      negotiatedProtocol == "http/1.0" -> Protocol.HTTP_1_0
      // Includes "http/1.1", as well as "unknown" (from NextProtoToString(kProtoUnknown)) and ""
      // (per UrlResponseInfo.getNegotiatedProtocol() docs / non-ALPN cache entries), which
      // HttpEngine reports whenever ALPN was not negotiated (all cleartext HTTP/1.x and HTTPS
      // without ALPN). HttpEngine does not expose the response status-line HTTP version, so
      // default to HTTP_1_1 to match OkHttp's behavior when ALPN is absent.
      else -> Protocol.HTTP_1_1
    }

  private fun keepEncodingAffectedHeaders(responseInfo: UrlResponseInfo): Boolean {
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

    return contentEncodingItems.isEmpty() ||
      !ENCODINGS_HANDLED_BY_HTTP_ENGINE.containsAll(contentEncodingItems)
  }

  private fun isHttp1Chunked(protocol: Protocol, responseInfo: UrlResponseInfo): Boolean =
    (protocol == Protocol.HTTP_1_0 || protocol == Protocol.HTTP_1_1) &&
      getLastHeaderValue(TRANSFER_ENCODING_HEADER_NAME, responseInfo)
        .equals("chunked", ignoreCase = true)

  /** Returns the last header value for the given name, or null if the header isn't present. */
  private fun getLastHeaderValue(name: String, responseInfo: UrlResponseInfo): String? =
    responseInfo.headers.asMap[name]?.lastOrNull()
}
