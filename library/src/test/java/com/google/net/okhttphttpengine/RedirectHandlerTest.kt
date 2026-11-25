/*
 * Copyright 2026 Google LLC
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

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.net.ProtocolException
import java.nio.charset.StandardCharsets.UTF_8
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.ForwardingSource
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RedirectHandlerTest {

  @Test
  fun testExecute_http300Redirect_closesIntermediateBodyBeforeFollowUpAndStripsPriorResponse() {
    val events = mutableListOf<String>()
    val firstBody =
      TrackingResponseBody(
        content = "Multiple choices",
        mediaType = UTF_8_TEXT,
        onClose = { events.add("close:/start") },
      )
    val finalBody =
      TrackingResponseBody(
        content = "final",
        mediaType = UTF_8_TEXT,
        onClose = { events.add("close:/target") },
      )

    val response =
      executeRedirectHandler(
        request = Request.Builder().url("https://example.test/start").build(),
        configureClient = {
          eventListener(
            object : EventListener() {
              override fun followUpDecision(
                call: Call,
                networkResponse: Response,
                nextRequest: Request?,
              ) {
                events.add(
                  "followUpDecision:${networkResponse.request.url.encodedPath}->${nextRequest?.url?.encodedPath}"
                )
              }
            }
          )
        },
      ) { request ->
        events.add("proceed:${request.url.encodedPath}")
        when (request.url.encodedPath) {
          "/start" ->
            fakeResponse(request = request, code = 300, location = "/target", body = firstBody)
          "/target" -> fakeResponse(request = request, code = 200, body = finalBody)
          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }

    assertThat(events)
      .containsExactly(
        "proceed:/start",
        "close:/start",
        "followUpDecision:/start->/target",
        "proceed:/target",
        "followUpDecision:/target->null",
      )
      .inOrder()
    assertThat(firstBody.closeCount).isEqualTo(1)
    assertThat(finalBody.closeCount).isEqualTo(0)

    assertThat(response.code).isEqualTo(200)
    assertThat(response.body.string()).isEqualTo("final")
    assertThat(finalBody.closeCount).isEqualTo(1)

    val priorResponse = checkNotNull(response.priorResponse)
    assertThat(priorResponse.code).isEqualTo(300)
    assertThat(priorResponse.body).isNotSameInstanceAs(firstBody)
    assertThat(priorResponse.body.contentType()).isEqualTo(UTF_8_TEXT)
    assertThat(priorResponse.body.contentLength()).isEqualTo(16L)

    // Closing the stripped priorResponse is a no-op and does not re-close the original body.
    priorResponse.close()
    priorResponse.body.close()
    assertThat(firstBody.closeCount).isEqualTo(1)

    // Reading the stripped priorResponse still throws the unreadable-body exception even after
    // close().
    val thrown = assertThrows(IllegalStateException::class.java) { priorResponse.body.string() }
    assertThat(thrown).hasMessageThat().contains("Unreadable ResponseBody!")
  }

  @Test
  fun testExecute_priorResponseBody_unreadableAcrossAllReadMethods() {
    val jsonMediaType = "application/json; charset=UTF-8".toMediaType()
    val redirectBody =
      TrackingResponseBody(
        content = "{\"moved\":true}",
        mediaType = jsonMediaType,
        declaredLength = 42L,
      )

    val response =
      executeRedirectHandler(request = Request.Builder().url("https://example.test/a").build()) {
        request ->
        when (request.url.encodedPath) {
          "/a" -> fakeResponse(request = request, code = 301, location = "/b", body = redirectBody)
          "/b" -> fakeResponse(request = request, code = 200, body = TrackingResponseBody("ok"))
          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }

    val priorResponse = checkNotNull(response.priorResponse)
    val priorBody = priorResponse.body
    assertThat(priorBody.contentType()).isEqualTo(jsonMediaType)
    assertThat(priorBody.contentLength()).isEqualTo(42L)
    assertThat(priorBody.source().timeout()).isSameInstanceAs(Timeout.NONE)

    assertUnreadableBodyException { priorBody.string() }
    assertUnreadableBodyException { priorBody.bytes() }
    assertUnreadableBodyException { priorBody.byteString() }
    assertUnreadableBodyException { priorBody.source().readUtf8() }
    assertUnreadableBodyException { priorBody.byteStream().read() }
    assertUnreadableBodyException { priorBody.charStream().read() }
    assertUnreadableBodyException { priorResponse.peekBody(10) }

    priorBody.close()
    priorBody.source().close()
    assertThat(redirectBody.closeCount).isEqualTo(1)
    assertUnreadableBodyException { priorBody.string() }
  }

  @Test
  fun testExecute_priorResponseBody_preservesNullContentTypeAndUnknownOrZeroLength() {
    val firstBody =
      TrackingResponseBody(content = "chunked", mediaType = null, declaredLength = -1L)
    val secondBody =
      TrackingResponseBody(content = "", mediaType = "text/html".toMediaType(), declaredLength = 0L)

    val response =
      executeRedirectHandler(request = Request.Builder().url("https://example.test/1").build()) {
        request ->
        when (request.url.encodedPath) {
          "/1" -> fakeResponse(request = request, code = 300, location = "/2", body = firstBody)
          "/2" -> fakeResponse(request = request, code = 302, location = "/3", body = secondBody)
          "/3" -> fakeResponse(request = request, code = 200, body = TrackingResponseBody("done"))
          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }

    assertThat(firstBody.closeCount).isEqualTo(1)
    assertThat(secondBody.closeCount).isEqualTo(1)

    val secondPrior = checkNotNull(response.priorResponse)
    assertThat(secondPrior.code).isEqualTo(302)
    assertThat(secondPrior.body.contentType()).isEqualTo("text/html".toMediaType())
    assertThat(secondPrior.body.contentLength()).isEqualTo(0L)
    assertUnreadableBodyException { secondPrior.body.string() }

    val firstPrior = checkNotNull(secondPrior.priorResponse)
    assertThat(firstPrior.code).isEqualTo(300)
    assertThat(firstPrior.body.contentType()).isNull()
    assertThat(firstPrior.body.contentLength()).isEqualTo(-1L)
    assertUnreadableBodyException { firstPrior.body.string() }
  }

  @Test
  fun testExecute_allRedirectStatusCodes_closeIntermediateBodiesAndStripPriorResponses() {
    val redirectCodes = listOf(300, 301, 302, 303, 307, 308)
    val bodies = redirectCodes.mapIndexed { index, code ->
      TrackingResponseBody(
        content = "redirect-$code",
        mediaType = "text/plain; charset=UTF-8".toMediaType(),
        declaredLength = (index + 1) * 10L,
      )
    }

    val response =
      executeRedirectHandler(request = Request.Builder().url("https://example.test/0").build()) {
        request ->
        val hop = request.url.encodedPath.removePrefix("/").toInt()
        if (hop < redirectCodes.size) {
          fakeResponse(
            request = request,
            code = redirectCodes[hop],
            location = "/${hop + 1}",
            body = bodies[hop],
          )
        } else {
          fakeResponse(request = request, code = 200, body = TrackingResponseBody("final"))
        }
      }

    assertThat(response.code).isEqualTo(200)
    assertThat(response.body.string()).isEqualTo("final")
    assertThat(bodies.map(TrackingResponseBody::closeCount)).containsExactly(1, 1, 1, 1, 1, 1)

    val actualPriorCodes = mutableListOf<Int>()
    val actualPriorLengths = mutableListOf<Long>()
    var prior = response.priorResponse
    while (prior != null) {
      val currentPrior = prior
      actualPriorCodes.add(currentPrior.code)
      actualPriorLengths.add(currentPrior.body.contentLength())
      assertThat(currentPrior.body.contentType()).isEqualTo(UTF_8_TEXT)
      assertUnreadableBodyException { currentPrior.body.string() }
      prior = currentPrior.priorResponse
    }
    assertThat(actualPriorCodes).containsExactly(308, 307, 303, 302, 301, 300).inOrder()
    assertThat(actualPriorLengths).containsExactly(60L, 50L, 40L, 30L, 20L, 10L).inOrder()
  }

  @Test
  fun testExecute_intermediateBodyCloseThrowsIOException_ignoredAndFollowUpSucceeds() {
    val failingCloseBody =
      TrackingResponseBody(
        content = "redirect",
        mediaType = UTF_8_TEXT,
        onClose = { throw IOException("simulated close failure") },
      )

    val response =
      executeRedirectHandler(request = Request.Builder().url("https://example.test/a").build()) {
        request ->
        when (request.url.encodedPath) {
          "/a" ->
            fakeResponse(request = request, code = 300, location = "/b", body = failingCloseBody)
          "/b" -> fakeResponse(request = request, code = 200, body = TrackingResponseBody("ok"))
          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }

    assertThat(failingCloseBody.closeCount).isEqualTo(1)
    assertThat(response.code).isEqualTo(200)
    assertThat(response.body.string()).isEqualTo("ok")
    assertUnreadableBodyException { checkNotNull(response.priorResponse).body.string() }
  }

  @Test
  fun testExecute_intermediateBodyCloseThrowsRuntimeException_propagatesWithoutFollowUp() {
    val expected = IllegalArgumentException("close bug")
    val failingCloseBody =
      TrackingResponseBody(
        content = "redirect",
        mediaType = UTF_8_TEXT,
        onClose = { throw expected },
      )
    var requestCount = 0

    val thrown =
      assertThrows(IllegalArgumentException::class.java) {
        executeRedirectHandler(request = Request.Builder().url("https://example.test/a").build()) {
          request ->
          requestCount++
          fakeResponse(request = request, code = 300, location = "/b", body = failingCloseBody)
        }
      }

    assertThat(thrown).isSameInstanceAs(expected)
    assertThat(failingCloseBody.closeCount).isEqualTo(1)
    assertThat(requestCount).isEqualTo(1)
  }

  @Test
  fun testExecute_followUpProceedThrowsIOException_previousBodyAlreadyClosed() {
    val firstBody = TrackingResponseBody(content = "redirect", mediaType = UTF_8_TEXT)
    val expected = IOException("network error")
    var closedBeforeSecondProceed = false

    val thrown =
      assertThrows(IOException::class.java) {
        executeRedirectHandler(request = Request.Builder().url("https://example.test/a").build()) {
          request ->
          when (request.url.encodedPath) {
            "/a" -> fakeResponse(request = request, code = 300, location = "/b", body = firstBody)
            "/b" -> {
              closedBeforeSecondProceed = firstBody.closeCount == 1
              throw expected
            }
            else -> error("Unexpected path: ${request.url.encodedPath}")
          }
        }
      }

    assertThat(thrown).isSameInstanceAs(expected)
    assertThat(closedBeforeSecondProceed).isTrue()
    assertThat(firstBody.closeCount).isEqualTo(1)
  }

  @Test
  fun testExecute_maxFollowUpsExceeded_closesAllIntermediateBodiesIncludingLast() {
    val bodies = mutableListOf<TrackingResponseBody>()
    var lastDecisionResponse: Response? = null
    var lastDecisionNextRequest: Request? =
      Request.Builder().url("https://example.test/init").build()

    val thrown =
      assertThrows(ProtocolException::class.java) {
        executeRedirectHandler(
          request = Request.Builder().url("https://example.test/0").build(),
          configureClient = {
            eventListener(
              object : EventListener() {
                override fun followUpDecision(
                  call: Call,
                  networkResponse: Response,
                  nextRequest: Request?,
                ) {
                  lastDecisionResponse = networkResponse
                  lastDecisionNextRequest = nextRequest
                }
              }
            )
          },
        ) { request ->
          val hop = request.url.encodedPath.removePrefix("/").toInt()
          val body = TrackingResponseBody(content = "hop-$hop", mediaType = UTF_8_TEXT)
          bodies.add(body)
          fakeResponse(request = request, code = 300, location = "/${hop + 1}", body = body)
        }
      }

    assertThat(thrown).hasMessageThat().isEqualTo("Too many follow-up requests: 21")
    assertThat(bodies).hasSize(21)
    assertThat(bodies.all { it.closeCount == 1 }).isTrue()
    assertThat(lastDecisionNextRequest).isNull()
    assertUnreadableBodyException {
      checkNotNull(checkNotNull(lastDecisionResponse).priorResponse).body.string()
    }
  }

  @Test
  fun testExecute_followRedirectsFalse_doesNotCloseOrStripResponseBody() {
    val body = TrackingResponseBody(content = "choose one", mediaType = UTF_8_TEXT)

    val response =
      executeRedirectHandler(
        request = Request.Builder().url("https://example.test/a").build(),
        configureClient = { followRedirects(false) },
      ) { request ->
        fakeResponse(request = request, code = 300, location = "/b", body = body)
      }

    assertThat(response.code).isEqualTo(300)
    assertThat(response.priorResponse).isNull()
    assertThat(body.closeCount).isEqualTo(0)
    assertThat(response.body.string()).isEqualTo("choose one")
    assertThat(body.closeCount).isEqualTo(1)
  }

  @Test
  fun testExecute_followedRedirectThenUnfollowedRedirect_stripsPriorButLeavesFinalReadable() {
    val firstBody = TrackingResponseBody(content = "first", mediaType = UTF_8_TEXT)
    val secondBody = TrackingResponseBody(content = "choose manually", mediaType = UTF_8_TEXT)

    val response =
      executeRedirectHandler(request = Request.Builder().url("https://example.test/a").build()) {
        request ->
        when (request.url.encodedPath) {
          "/a" -> fakeResponse(request = request, code = 300, location = "/b", body = firstBody)
          // No Location header -> redirect is not followed.
          "/b" -> fakeResponse(request = request, code = 300, body = secondBody)
          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }

    assertThat(firstBody.closeCount).isEqualTo(1)
    assertThat(secondBody.closeCount).isEqualTo(0)
    assertThat(response.code).isEqualTo(300)
    assertThat(response.body.string()).isEqualTo("choose manually")
    assertThat(secondBody.closeCount).isEqualTo(1)

    val priorResponse = checkNotNull(response.priorResponse)
    assertThat(priorResponse.code).isEqualTo(300)
    assertThat(priorResponse.body.contentType()).isEqualTo(UTF_8_TEXT)
    assertThat(priorResponse.body.contentLength()).isEqualTo(5L)
    assertUnreadableBodyException { priorResponse.body.string() }
  }

  @Test
  fun testExecute_oneShotRequestBodyOn307_doesNotCloseOrStripUnfollowedResponse() {
    val body = TrackingResponseBody(content = "cannot replay", mediaType = UTF_8_TEXT)
    val oneShotBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
          sink.writeUtf8("payload")
        }
      }

    val response =
      executeRedirectHandler(
        request = Request.Builder().url("https://example.test/upload").post(oneShotBody).build()
      ) { request ->
        fakeResponse(request = request, code = 307, location = "/other", body = body)
      }

    assertThat(response.code).isEqualTo(307)
    assertThat(body.closeCount).isEqualTo(0)
    assertThat(response.body.string()).isEqualTo("cannot replay")
  }

  private fun executeRedirectHandler(
    request: Request,
    configureClient: OkHttpClient.Builder.() -> Unit = {},
    proceed: (Request) -> Response,
  ): Response {
    val client =
      OkHttpClient.Builder()
        .apply(configureClient)
        .addInterceptor { chain -> RedirectHandler.execute(chain, proceed) }
        .build()
    return client.newCall(request).execute()
  }

  private fun fakeResponse(
    request: Request,
    code: Int,
    location: String? = null,
    body: ResponseBody,
  ): Response =
    Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(code)
      .message("Status $code")
      .apply {
        if (location != null) {
          header("Location", location)
        }
      }
      .body(body)
      .build()

  private fun assertUnreadableBodyException(block: () -> Unit) {
    val thrown = assertThrows(IllegalStateException::class.java) { block() }
    assertThat(thrown).hasMessageThat().contains("Unreadable ResponseBody!")
  }

  private class TrackingResponseBody(
    content: String,
    private val mediaType: MediaType? = null,
    private val declaredLength: Long = content.toByteArray(UTF_8).size.toLong(),
    private val onClose: () -> Unit = {},
  ) : ResponseBody() {
    var closeCount: Int = 0
      private set

    private val source: BufferedSource =
      object : ForwardingSource(Buffer().writeUtf8(content)) {
          override fun close() {
            closeCount++
            super.close()
            onClose()
          }
        }
        .buffer()

    override fun contentType(): MediaType? = mediaType

    override fun contentLength(): Long = declaredLength

    override fun source(): BufferedSource = source

    override fun close() {
      // Delegate through source.close() without swallowing checked exceptions so tests can verify
      // RedirectHandler's closeQuietly() behavior directly.
      source.close()
    }
  }

  companion object {
    private val UTF_8_TEXT = "text/plain; charset=UTF-8".toMediaType()
  }
}
