/*
 * Copyright (C) 2013 Square, Inc.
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
package okhttp3

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.io.IOException

/** A received response or failure recorded by the response recorder. */
class RecordedResponse(
  @JvmField val request: Request,
  val response: Response?,
  val webSocket: WebSocket?,
  val body: String?,
  val failure: IOException?,
) {
  fun assertRequestUrl(url: HttpUrl): RecordedResponse {
    assertThat(request.url).isEqualTo(url)
    return this
  }

  fun assertRequestMethod(method: String): RecordedResponse {
    assertThat(request.method).isEqualTo(method)
    return this
  }

  fun assertRequestHeader(name: String, vararg values: String): RecordedResponse {
    assertThat(request.headers(name)).containsExactlyElementsIn(values.toList())
    return this
  }

  fun assertRecordedResponseRequestUrlPath(path: String): RecordedResponse {
    assertThat(response!!.request.url.encodedPath).isEqualTo(path)
    return this
  }

  fun assertCode(expectedCode: Int): RecordedResponse {
    assertThat(response!!.code).isEqualTo(expectedCode)
    return this
  }

  fun assertSuccessful(): RecordedResponse {
    assertThat(failure).isNull()
    assertThat(response!!.isSuccessful).isTrue()
    return this
  }

  fun assertNotSuccessful(): RecordedResponse {
    assertThat(response!!.isSuccessful).isFalse()
    return this
  }

  fun assertHeader(name: String, vararg values: String?): RecordedResponse {
    assertThat(response!!.headers(name)).containsExactlyElementsIn(values.toList())
    return this
  }

  fun assertHeaders(headers: Headers): RecordedResponse {
    assertThat(response!!.headers).isEqualTo(headers)
    return this
  }

  fun assertBody(expectedBody: String): RecordedResponse {
    assertThat(body).isEqualTo(expectedBody)
    return this
  }

  fun assertHandshake(): RecordedResponse {
    val handshake = response!!.handshake!!
    assertThat(handshake.tlsVersion).isNotNull()
    assertThat(handshake.cipherSuite).isNotNull()
    assertThat(handshake.peerPrincipal).isNotNull()
    assertThat(handshake.peerCertificates.size).isEqualTo(1)
    assertThat(handshake.localPrincipal).isNull()
    assertThat(handshake.localCertificates.size).isEqualTo(0)
    return this
  }

  /** Asserts that the current response was redirected and returns the prior response. */
  fun priorResponse(): RecordedResponse {
    val priorResponse = response!!.priorResponse!!
    return RecordedResponse(priorResponse.request, priorResponse, null, null, null)
  }

  /** Asserts that the current response used the network and returns the network response. */
  fun networkResponse(): RecordedResponse {
    val networkResponse = response!!.networkResponse!!
    return RecordedResponse(networkResponse.request, networkResponse, null, null, null)
  }

  /** Asserts that the current response didn't use the network. */
  fun assertNoNetworkResponse(): RecordedResponse {
    assertThat(response!!.networkResponse).isNull()
    return this
  }

  /** Asserts that the current response didn't use the cache. */
  fun assertNoCacheResponse(): RecordedResponse {
    assertThat(response!!.cacheResponse).isNull()
    return this
  }

  /** Asserts that the current response used the cache and returns the cache response. */
  fun cacheResponse(): RecordedResponse {
    val cacheResponse = response!!.cacheResponse!!
    return RecordedResponse(cacheResponse.request, cacheResponse, null, null, null)
  }

  fun assertFailure(vararg allowedExceptionTypes: Class<*>): RecordedResponse {
    var found = false
    for (expectedClass in allowedExceptionTypes) {
      if (expectedClass.isInstance(failure)) {
        found = true
        break
      }
    }
    assertWithMessage(
        "Expected exception type among ${allowedExceptionTypes.contentToString()}, got $failure"
      )
      .that(found)
      .isTrue()
    return this
  }

  fun assertFailure(vararg messages: String): RecordedResponse {
    assertWithMessage("No failure found, got $response").that(failure).isNotNull()
    assertThat(messages.toList()).contains(failure!!.message)
    return this
  }

  fun assertFailureMatches(vararg patterns: String): RecordedResponse {
    assertThat(failure).isNotNull()
    val message = failure!!.message!!
    assertWithMessage("Expected \"$message\" to match one of ${patterns.contentToString()}")
      .that(patterns.firstOrNull { pattern -> message.matches(pattern.toRegex()) })
      .isNotNull()
    return this
  }
}
