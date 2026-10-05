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
import com.google.common.base.Ascii
import com.google.common.base.Splitter
import com.google.common.collect.ImmutableSet
import com.google.common.collect.Iterables
import com.google.common.util.concurrent.Uninterruptibles
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Source
import okio.buffer

/**
 * Converts Cronet's responses (or, more precisely, its chunks as they come from Cronet's
 * [android.net.http.UrlRequest.Callback]), to OkHttp's [Response].
 */
class ResponseConverter {
  /**
   * Creates an OkHttp's Response from the OkHttp-Cronet bridging callback.
   *
   * As long as the callback's `UrlResponseInfo` is available this method is non-blocking. However,
   * this method doesn't fetch the entire body response. As a result, subsequent calls to the
   * result's [Response.body] methods might block further.
   */
  @Throws(IOException::class)
  fun toResponse(request: Request, callback: OkHttpBridgeRequestCallback): Response {
    val cronetResponseInfo = getFutureValue(callback.getUrlResponseInfo())
    val responseBuilder =
      createResponse(request, cronetResponseInfo, getFutureValue(callback.getBodySource()))

    val redirectResponseInfos = callback.getUrlResponseInfoChain()
    val urlChain = cronetResponseInfo.urlChain

    if (redirectResponseInfos.isNotEmpty()) {
      require(urlChain.size == redirectResponseInfos.size + 1) {
        "The number of redirects should be consistent across URLs and headers!"
      }

      var priorResponse: Response? = null
      for (i in redirectResponseInfos.indices) {
        val redirectedRequest = request.newBuilder().url(urlChain[i]).build()
        priorResponse =
          createResponse(redirectedRequest, redirectResponseInfos[i], null)
            .priorResponse(priorResponse)
            .build()
      }

      responseBuilder
        .request(request.newBuilder().url(urlChain.last()).build())
        .priorResponse(priorResponse)
    }

    return responseBuilder.build()
  }

  companion object {
    private const val CONTENT_LENGTH_HEADER_NAME = "Content-Length"
    private const val CONTENT_TYPE_HEADER_NAME = "Content-Type"
    private const val CONTENT_ENCODING_HEADER_NAME = "Content-Encoding"

    // https://source.chromium.org/search?q=symbol:FilterSourceStream::ParseEncodingType%20f:cc
    private val ENCODINGS_HANDLED_BY_CRONET: ImmutableSet<String> =
      ImmutableSet.of("br", "deflate", "gzip", "x-gzip")

    private val COMMA_SPLITTER: Splitter = Splitter.on(',').trimResults().omitEmptyStrings()

    @Throws(IOException::class)
    private fun createResponse(
      request: Request,
      cronetResponseInfo: UrlResponseInfo,
      bodySource: Source?,
    ): Response.Builder {
      val responseBuilder = Response.Builder()

      val contentType = getLastHeaderValue(CONTENT_TYPE_HEADER_NAME, cronetResponseInfo)

      // If all content encodings are those known to Cronet natively, Cronet decodes the body
      // stream. Otherwise, it's sent to the callbacks verbatim. For consistency with OkHttp, we
      // only leave the Content-Encoding headers if Cronet didn't decode the request. Similarly, for
      // consistency, we strip the Content-Length header of decoded responses.

      var contentLengthString: String? = null

      // Theoretically, the content encodings can be scattered across multiple comma separated
      // Content-Encoding headers. This list contains individual encodings.
      val contentEncodingItems = mutableListOf<String>()

      for (contentEncodingHeaderValue in
        cronetResponseInfo.headers.asMap[CONTENT_ENCODING_HEADER_NAME].orEmpty()) {
        Iterables.addAll(contentEncodingItems, COMMA_SPLITTER.split(contentEncodingHeaderValue))
      }

      val keepEncodingAffectedHeaders =
        contentEncodingItems.isEmpty() ||
          !ENCODINGS_HANDLED_BY_CRONET.containsAll(contentEncodingItems)

      if (keepEncodingAffectedHeaders) {
        contentLengthString = getLastHeaderValue(CONTENT_LENGTH_HEADER_NAME, cronetResponseInfo)
      }

      responseBuilder
        .request(request)
        .code(cronetResponseInfo.httpStatusCode)
        .message(cronetResponseInfo.httpStatusText)
        .protocol(convertProtocol(cronetResponseInfo.negotiatedProtocol))

      // See https://github.com/google/cronet-transport-for-okhttp/issues/52
      // For compatibility with older and newer versions of OkHttp, if there's no response body,
      // don't set anything at all into the response builder. This will allow it to keep the correct
      // default value for the OkHttp version in use. This will be null for OkHttp 4, and
      // ResponseBody.EMPTY for OkHttp 5.
      // TODO: This comment can be removed after we start depending on OkHttp 5.
      if (bodySource != null) {
        val responseBody =
          createResponseBody(
            request,
            cronetResponseInfo.httpStatusCode,
            contentType,
            contentLengthString,
            bodySource,
          )

        responseBuilder.body(responseBody)
      }

      for ((key, value) in cronetResponseInfo.headers.asList) {
        var copyHeader = true
        if (!keepEncodingAffectedHeaders) {
          if (
            Ascii.equalsIgnoreCase(key, CONTENT_LENGTH_HEADER_NAME) ||
              Ascii.equalsIgnoreCase(key, CONTENT_ENCODING_HEADER_NAME)
          ) {
            copyHeader = false
          }
        }
        if (copyHeader) {
          responseBuilder.addHeader(key, value)
        }
      }

      return responseBuilder
    }

    /**
     * Creates an OkHttp's ResponseBody from the OkHttp-Cronet bridging callback.
     *
     * As long as the callback's `UrlResponseInfo` is available this method is non-blocking.
     * However, this method doesn't fetch the entire body response. As a result, subsequent calls to
     * [ResponseBody] methods might block further to fetch parts of the body.
     */
    @Throws(IOException::class)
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
          // TODO(danstahr): add logging on NumberFormatException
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

    /** Converts Cronet's negotiated protocol string to OkHttp's [Protocol]. */
    private fun convertProtocol(negotiatedProtocol: String): Protocol =
      // See
      // https://www.iana.org/assignments/tls-extensiontype-values/tls-extensiontype-values.xhtml#alpn-protocol-ids
      when {
        "quic" in negotiatedProtocol -> Protocol.QUIC
        // TODO(danstahr): Should be h3 for newer OkHttp
        "h3" in negotiatedProtocol -> Protocol.QUIC
        "spdy" in negotiatedProtocol -> Protocol.HTTP_2
        "h2" in negotiatedProtocol -> Protocol.HTTP_2
        "http/1.1" in negotiatedProtocol -> Protocol.HTTP_1_1
        else -> Protocol.HTTP_1_0
      }

    /** Returns the last header value for the given name, or null if the header isn't present. */
    private fun getLastHeaderValue(name: String, responseInfo: UrlResponseInfo): String? =
      responseInfo.headers.asMap[name]?.lastOrNull()

    @Throws(IOException::class)
    private fun <T> getFutureValue(future: Future<T>): T {
      try {
        return Uninterruptibles.getUninterruptibly(future)
      } catch (e: ExecutionException) {
        throw IOException(e)
      }
    }
  }
}
