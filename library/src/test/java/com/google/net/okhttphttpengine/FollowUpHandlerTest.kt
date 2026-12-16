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
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.Route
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
class FollowUpHandlerTest {

  private val defaultRequest = Request.Builder().url("https://example.test/resource").build()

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
      executeFollowUpHandler(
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
      executeFollowUpHandler(request = Request.Builder().url("https://example.test/a").build()) {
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
      executeFollowUpHandler(request = Request.Builder().url("https://example.test/1").build()) {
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
      executeFollowUpHandler(request = Request.Builder().url("https://example.test/0").build()) {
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
      executeFollowUpHandler(request = Request.Builder().url("https://example.test/a").build()) {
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
        val unused =
          executeFollowUpHandler(
            request = Request.Builder().url("https://example.test/a").build()
          ) { request ->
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
        val unused =
          executeFollowUpHandler(
            request = Request.Builder().url("https://example.test/a").build()
          ) { request ->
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
        val unused =
          executeFollowUpHandler(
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
      executeFollowUpHandler(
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
      executeFollowUpHandler(request = Request.Builder().url("https://example.test/a").build()) {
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

    val response =
      executeFollowUpHandler(
        request =
          Request.Builder().url("https://example.test/upload").post(oneShotBody("payload")).build()
      ) { request ->
        fakeResponse(request = request, code = 307, location = "/other", body = body)
      }

    assertThat(response.code).isEqualTo(307)
    assertThat(body.closeCount).isEqualTo(0)
    assertThat(response.body.string()).isEqualTo("cannot replay")
  }

  @Test
  fun testRedirect_302WithOneShotPostBody_convertsToGetAndFollows() {
    val seenRequests = mutableListOf<Request>()
    val request =
      Request.Builder().url("https://example.test/upload").post(oneShotBody("stream")).build()

    val response =
      executeFollowUpHandler(request = request) { req ->
        seenRequests.add(req)
        if (seenRequests.size == 1) {
          fakeResponse(request = req, code = 302, location = "/done")
        } else {
          fakeResponse(request = req, code = 200, body = TrackingResponseBody("ok"))
        }
      }

    assertThat(response.code).isEqualTo(200)
    assertThat(seenRequests).hasSize(2)
    assertThat(seenRequests[1].method).isEqualTo("GET")
    assertThat(seenRequests[1].body).isNull()
  }

  @Test
  fun test401_defaultAuthenticatorNone_returns401BodyIntact() {
    val body = TrackingResponseBody("unauthorized", UTF_8_TEXT)
    val decisions = mutableListOf<Pair<Int, Request?>>()
    val attempts = AtomicInteger()

    val response =
      executeFollowUpHandler(
        configureClient = { eventListener(recordingFollowUpListener(decisions)) }
      ) { req ->
        attempts.incrementAndGet()
        fakeResponse(
          request = req,
          code = 401,
          headers = Headers.headersOf("WWW-Authenticate", "Bearer realm=\"api\""),
          body = body,
        )
      }

    assertThat(attempts.get()).isEqualTo(1)
    assertThat(response.code).isEqualTo(401)
    assertThat(response.priorResponse).isNull()
    assertThat(body.closeCount).isEqualTo(0)
    assertThat(response.body.string()).isEqualTo("unauthorized")
    assertThat(decisions).containsExactly(401 to null)
  }

  @Test
  fun test401_customAuthenticator_retriesWithCredentialsClosesAndStripsPriorBody() {
    val firstBody = TrackingResponseBody("expired token", UTF_8_TEXT)
    val secondBody = TrackingResponseBody("secret payload", UTF_8_TEXT)
    val seenRoute = AtomicReference<Route?>(null)
    var routeObserved = false
    val seenChallenges = mutableListOf<Pair<String, String?>>()
    val seenRequests = mutableListOf<Request>()
    val decisions = mutableListOf<Pair<Int, Request?>>()

    val authenticator = Authenticator { route, response ->
      routeObserved = true
      seenRoute.set(route)
      for (challenge in response.challenges()) {
        seenChallenges.add(challenge.scheme to challenge.realm)
      }
      assertThat(firstBody.closeCount).isEqualTo(0)
      response.request.newBuilder().header("Authorization", "Bearer fresh-token").build()
    }

    val response =
      executeFollowUpHandler(
        configureClient = {
          authenticator(authenticator)
          eventListener(recordingFollowUpListener(decisions))
        }
      ) { req ->
        seenRequests.add(req)
        if (seenRequests.size == 1) {
          fakeResponse(
            request = req,
            code = 401,
            headers =
              Headers.headersOf(
                "WWW-Authenticate",
                "Bearer realm=\"api\"",
                "WWW-Authenticate",
                "Basic realm=\"fallback\"",
              ),
            body = firstBody,
          )
        } else {
          // Intermediate 401 body must be closed before issuing the follow-up request.
          assertThat(firstBody.closeCount).isEqualTo(1)
          fakeResponse(request = req, code = 200, body = secondBody)
        }
      }

    assertThat(routeObserved).isTrue()
    assertThat(seenRoute.get()).isNull()
    assertThat(seenChallenges).containsExactly("Bearer" to "api", "Basic" to "fallback").inOrder()
    assertThat(seenRequests).hasSize(2)
    assertThat(seenRequests[0].header("Authorization")).isNull()
    assertThat(seenRequests[1].header("Authorization")).isEqualTo("Bearer fresh-token")

    assertThat(response.code).isEqualTo(200)
    assertThat(response.body.string()).isEqualTo("secret payload")
    assertThat(decisions).hasSize(2)
    assertThat(decisions[0].first).isEqualTo(401)
    assertThat(decisions[0].second?.header("Authorization")).isEqualTo("Bearer fresh-token")
    assertThat(decisions[1]).isEqualTo(200 to null)

    val prior = checkNotNull(response.priorResponse)
    assertThat(prior.code).isEqualTo(401)
    assertThat(prior.priorResponse).isNull()
    assertThat(prior.body.contentType()).isEqualTo(UTF_8_TEXT)
    assertThat(prior.body.contentLength()).isEqualTo("expired token".length.toLong())
    assertUnreadableBodyException { prior.body.string() }
    prior.close()
    assertThat(firstBody.closeCount).isEqualTo(1)
  }

  @Test
  fun test401_authenticatorReturnsNull_returns401BodyIntact() {
    val body = TrackingResponseBody("auth declined", UTF_8_TEXT)
    val decisions = mutableListOf<Pair<Int, Request?>>()
    val attempts = AtomicInteger()

    val response =
      executeFollowUpHandler(
        configureClient = {
          authenticator { _, _ -> null }
          eventListener(recordingFollowUpListener(decisions))
        }
      ) { req ->
        attempts.incrementAndGet()
        fakeResponse(request = req, code = 401, body = body)
      }

    assertThat(attempts.get()).isEqualTo(1)
    assertThat(response.code).isEqualTo(401)
    assertThat(body.closeCount).isEqualTo(0)
    assertThat(response.body.string()).isEqualTo("auth declined")
    assertThat(decisions).containsExactly(401 to null)
  }

  @Test
  fun test401_authenticatorUsesPriorResponseCountToGiveUp() {
    val body1 = TrackingResponseBody("attempt 1", UTF_8_TEXT)
    val body2 = TrackingResponseBody("attempt 2", UTF_8_TEXT)
    val attempts = AtomicInteger()

    val authenticator = Authenticator { _, response ->
      var count = 1
      var cursor = response.priorResponse
      while (cursor != null) {
        count++
        cursor = cursor.priorResponse
      }
      if (count >= 2) {
        null
      } else {
        response.request.newBuilder().header("Authorization", "Bearer try-$count").build()
      }
    }

    val response =
      executeFollowUpHandler(configureClient = { authenticator(authenticator) }) { req ->
        val n = attempts.incrementAndGet()
        fakeResponse(request = req, code = 401, body = if (n == 1) body1 else body2)
      }

    assertThat(attempts.get()).isEqualTo(2)
    assertThat(body1.closeCount).isEqualTo(1)
    assertThat(body2.closeCount).isEqualTo(0)
    assertThat(response.code).isEqualTo(401)
    assertThat(response.body.string()).isEqualTo("attempt 2")
    val prior = checkNotNull(response.priorResponse)
    assertThat(prior.code).isEqualTo(401)
    assertUnreadableBodyException { prior.body.string() }
  }

  @Test
  fun test401_authenticatorReadsBodyAndReturnsNull_bodyRemainsConsistent() {
    val body = TrackingResponseBody("{\"error\":\"invalid_scope\"}", UTF_8_TEXT)
    var peekedInAuthenticator: String? = null

    val response =
      executeFollowUpHandler(
        configureClient = {
          authenticator { _, resp ->
            peekedInAuthenticator = resp.peekBody(1024).string()
            null
          }
        }
      ) { req ->
        fakeResponse(request = req, code = 401, body = body)
      }

    assertThat(peekedInAuthenticator).isEqualTo("{\"error\":\"invalid_scope\"}")
    assertThat(body.closeCount).isEqualTo(0)
    assertThat(response.body.string()).isEqualTo("{\"error\":\"invalid_scope\"}")
  }

  @Test
  fun test401_authenticatorThrowsIOException_closes401BodyAndPropagates() {
    val body = TrackingResponseBody("unauthorized", UTF_8_TEXT)
    val expected = IOException("token refresh failed")

    val thrown =
      assertThrows(IOException::class.java) {
        val unused =
          executeFollowUpHandler(configureClient = { authenticator { _, _ -> throw expected } }) {
            req ->
            fakeResponse(request = req, code = 401, body = body)
          }
      }

    assertThat(thrown).isSameInstanceAs(expected)
    assertThat(body.closeCount).isEqualTo(1)
  }

  @Test
  fun test401_authenticatorThrowsNullPointerException_closes401BodyAndPropagates() {
    val body = TrackingResponseBody("unauthorized", UTF_8_TEXT)

    assertThrows(NullPointerException::class.java) {
      val unused =
        executeFollowUpHandler(
          configureClient = { authenticator { route, _ -> route!!.address.let { null } } }
        ) { req ->
          fakeResponse(request = req, code = 401, body = body)
        }
    }

    assertThat(body.closeCount).isEqualTo(1)
  }

  @Test
  fun test401_followUpHasOneShotBody_doesNotRetryAndReturns401Intact() {
    val body = TrackingResponseBody("need auth", UTF_8_TEXT)
    val decisions = mutableListOf<Pair<Int, Request?>>()
    val authenticateCalls = AtomicInteger()
    val proceedCalls = AtomicInteger()
    val oneShotRequest =
      Request.Builder().url("https://example.test/upload").post(oneShotBody("stream")).build()

    val response =
      executeFollowUpHandler(
        request = oneShotRequest,
        configureClient = {
          authenticator { _, resp ->
            authenticateCalls.incrementAndGet()
            resp.request.newBuilder().header("Authorization", "Bearer tok").build()
          }
          eventListener(recordingFollowUpListener(decisions))
        },
      ) { req ->
        proceedCalls.incrementAndGet()
        fakeResponse(request = req, code = 401, body = body)
      }

    assertThat(authenticateCalls.get()).isEqualTo(1)
    assertThat(proceedCalls.get()).isEqualTo(1)
    assertThat(body.closeCount).isEqualTo(0)
    assertThat(response.code).isEqualTo(401)
    assertThat(response.body.string()).isEqualTo("need auth")
    assertThat(decisions).containsExactly(401 to null)
  }

  @Test
  fun test401_authenticatorReplacesOneShotBodyWithRepeatableBody_retries() {
    val firstBody = TrackingResponseBody("need auth", UTF_8_TEXT)
    val secondBody = TrackingResponseBody("uploaded", UTF_8_TEXT)
    val seenRequests = mutableListOf<Request>()
    val oneShotRequest =
      Request.Builder().url("https://example.test/upload").post(oneShotBody("stream")).build()

    val response =
      executeFollowUpHandler(
        request = oneShotRequest,
        configureClient = {
          authenticator { _, resp ->
            resp.request
              .newBuilder()
              .header("Authorization", "Bearer tok")
              .post("buffered".toRequestBody(UTF_8_TEXT))
              .build()
          }
        },
      ) { req ->
        seenRequests.add(req)
        if (seenRequests.size == 1) {
          fakeResponse(request = req, code = 401, body = firstBody)
        } else {
          fakeResponse(request = req, code = 200, body = secondBody)
        }
      }

    assertThat(seenRequests).hasSize(2)
    assertThat(firstBody.closeCount).isEqualTo(1)
    assertThat(response.code).isEqualTo(200)
    assertThat(response.body.string()).isEqualTo("uploaded")
  }

  @Test
  fun test401_infiniteLoop_hitsMaxFollowUpsAndClosesFinalBody() {
    val bodies = mutableListOf<TrackingResponseBody>()
    val decisions = mutableListOf<Pair<Int, Request?>>()

    val thrown =
      assertThrows(ProtocolException::class.java) {
        val unused =
          executeFollowUpHandler(
            configureClient = {
              authenticator { _, resp ->
                resp.request.newBuilder().header("Authorization", "Bearer retry").build()
              }
              eventListener(recordingFollowUpListener(decisions))
            }
          ) { req ->
            val body = TrackingResponseBody("still 401", UTF_8_TEXT)
            bodies.add(body)
            fakeResponse(request = req, code = 401, body = body)
          }
      }

    assertThat(thrown).hasMessageThat().isEqualTo("Too many follow-up requests: 21")
    assertThat(bodies).hasSize(21)
    assertThat(bodies.all { it.closeCount == 1 }).isTrue()
    assertThat(decisions).hasSize(21)
    assertThat(decisions.take(20).all { it.first == 401 && it.second != null }).isTrue()
    assertThat(decisions.last()).isEqualTo(401 to null)
  }

  @Test
  fun testMaxFollowUps_sharedAcrossRedirectsAnd401Challenges_20Succeeds21Fails() {
    // 10 redirects + 10 auth challenges = 20 follow-ups (21 total requests) succeeds.
    val successAttempts = AtomicInteger()
    val okResponse =
      executeFollowUpHandler(
        configureClient = {
          authenticator { _, resp ->
            resp.request.newBuilder().header("Authorization", "Bearer tok").build()
          }
        }
      ) { req ->
        val n = successAttempts.incrementAndGet()
        when {
          n <= 10 -> fakeResponse(request = req, code = 302, location = "/hop-$n")
          n <= 20 -> fakeResponse(request = req, code = 401)
          else -> fakeResponse(request = req, code = 200, body = TrackingResponseBody("ok"))
        }
      }
    assertThat(successAttempts.get()).isEqualTo(21)
    assertThat(okResponse.code).isEqualTo(200)
    assertThat(okResponse.body.string()).isEqualTo("ok")

    // 10 redirects + 11 auth challenges = 21 follow-ups throws ProtocolException.
    val failAttempts = AtomicInteger()
    val thrown =
      assertThrows(ProtocolException::class.java) {
        val unused =
          executeFollowUpHandler(
            configureClient = {
              authenticator { _, resp ->
                resp.request.newBuilder().header("Authorization", "Bearer tok").build()
              }
            }
          ) { req ->
            val n = failAttempts.incrementAndGet()
            if (n <= 10) {
              fakeResponse(request = req, code = 302, location = "/hop-$n")
            } else {
              fakeResponse(request = req, code = 401)
            }
          }
      }
    assertThat(failAttempts.get()).isEqualTo(21)
    assertThat(thrown).hasMessageThat().isEqualTo("Too many follow-up requests: 21")
  }

  @Test
  fun test407ProxyAuth_returns407WithoutCallingAuthenticatorsOrThrowingNpe() {
    val body = TrackingResponseBody("proxy auth required", UTF_8_TEXT)
    val originAuthCalls = AtomicInteger()
    val proxyAuthCalls = AtomicInteger()
    val decisions = mutableListOf<Pair<Int, Request?>>()

    val response =
      executeFollowUpHandler(
        configureClient = {
          authenticator { _, _ ->
            originAuthCalls.incrementAndGet()
            null
          }
          proxyAuthenticator { _, _ ->
            proxyAuthCalls.incrementAndGet()
            null
          }
          eventListener(recordingFollowUpListener(decisions))
        }
      ) { req ->
        fakeResponse(
          request = req,
          code = 407,
          headers = Headers.headersOf("Proxy-Authenticate", "Basic realm=\"proxy\""),
          body = body,
        )
      }

    assertThat(originAuthCalls.get()).isEqualTo(0)
    assertThat(proxyAuthCalls.get()).isEqualTo(0)
    assertThat(response.code).isEqualTo(407)
    assertThat(body.closeCount).isEqualTo(0)
    assertThat(response.body.string()).isEqualTo("proxy auth required")
    assertThat(decisions).containsExactly(407 to null)
  }

  @Test
  fun test401_thenCrossOriginRedirect_stripsAuthorizationHeader() {
    val seenRequests = mutableListOf<Request>()

    val response =
      executeFollowUpHandler(
        configureClient = {
          authenticator { _, resp ->
            resp.request.newBuilder().header("Authorization", "Bearer secret").build()
          }
        }
      ) { req ->
        seenRequests.add(req)
        when (seenRequests.size) {
          1 -> fakeResponse(request = req, code = 401)
          2 -> fakeResponse(request = req, code = 302, location = "https://other.test/final")
          else -> fakeResponse(request = req, code = 200, body = TrackingResponseBody("done"))
        }
      }

    assertThat(response.code).isEqualTo(200)
    assertThat(seenRequests).hasSize(3)
    assertThat(seenRequests[0].header("Authorization")).isNull()
    assertThat(seenRequests[1].header("Authorization")).isEqualTo("Bearer secret")
    assertThat(seenRequests[2].url.toString()).isEqualTo("https://other.test/final")
    assertThat(seenRequests[2].header("Authorization")).isNull()
  }

  @Test
  fun test401_chainWithAuthenticatorOverride_usesOverriddenAuthenticator() {
    val seenRequests = mutableListOf<Request>()
    val overrideAuthenticator = Authenticator { _, resp ->
      resp.request.newBuilder().header("Authorization", "Bearer overridden").build()
    }

    val response =
      executeFollowUpHandler(
        upstreamInterceptor = { chain ->
          chain.withAuthenticator(overrideAuthenticator).proceed(chain.request())
        }
      ) { req ->
        seenRequests.add(req)
        if (seenRequests.size == 1) {
          fakeResponse(request = req, code = 401)
        } else {
          fakeResponse(request = req, code = 200, body = TrackingResponseBody("ok"))
        }
      }

    assertThat(response.code).isEqualTo(200)
    assertThat(seenRequests).hasSize(2)
    assertThat(seenRequests[1].header("Authorization")).isEqualTo("Bearer overridden")
  }

  @Test
  fun testExecute_callAlreadyCanceled_throwsCanceledWithoutInvokingProceed() {
    val proceedCalls = AtomicInteger()

    val thrown =
      assertThrows(IOException::class.java) {
        val unused =
          executeFollowUpHandler(
            upstreamInterceptor = { chain ->
              chain.call().cancel()
              chain.proceed(chain.request())
            }
          ) { req ->
            proceedCalls.incrementAndGet()
            fakeResponse(request = req, code = 200)
          }
      }

    assertThat(thrown).hasMessageThat().isEqualTo("Canceled")
    assertThat(proceedCalls.get()).isEqualTo(0)
  }

  @Test
  fun test401_callCanceledDuringAuthenticate_throwsCanceledWithoutSendingFollowUp() {
    val firstBody = TrackingResponseBody("unauthorized", UTF_8_TEXT)
    val proceedCalls = AtomicInteger()
    val callRef = AtomicReference<Call>()

    val client =
      OkHttpClient.Builder()
        .authenticator { _, resp ->
          checkNotNull(callRef.get()).cancel()
          resp.request.newBuilder().header("Authorization", "Bearer tok").build()
        }
        .addInterceptor { chain ->
          FollowUpHandler.execute(chain, CallTimeout.NONE) { req ->
            proceedCalls.incrementAndGet()
            fakeResponse(request = req, code = 401, body = firstBody)
          }
        }
        .build()

    val call = client.newCall(defaultRequest)
    callRef.set(call)

    val thrown = assertThrows(IOException::class.java) { call.execute() }

    assertThat(thrown).hasMessageThat().isEqualTo("Canceled")
    assertThat(proceedCalls.get()).isEqualTo(1)
    assertThat(firstBody.closeCount).isEqualTo(1)
  }

  @Test
  fun test401_followUpIsOneShotThrows_closes401BodyAndPropagates() {
    val body = TrackingResponseBody("need auth", UTF_8_TEXT)
    val expected = IllegalStateException("isOneShot failed")
    val proceedCalls = AtomicInteger()
    val throwingOneShotBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun isOneShot(): Boolean = throw expected

        override fun writeTo(sink: BufferedSink) {
          sink.writeUtf8("payload")
        }
      }
    val request =
      Request.Builder().url("https://example.test/upload").post(throwingOneShotBody).build()

    val thrown =
      assertThrows(IllegalStateException::class.java) {
        val unused =
          executeFollowUpHandler(
            request = request,
            configureClient = {
              authenticator { _, resp ->
                resp.request.newBuilder().header("Authorization", "Bearer tok").build()
              }
            },
          ) { req ->
            proceedCalls.incrementAndGet()
            fakeResponse(request = req, code = 401, body = body)
          }
      }

    assertThat(thrown).isSameInstanceAs(expected)
    assertThat(proceedCalls.get()).isEqualTo(1)
    assertThat(body.closeCount).isEqualTo(1)
  }

  @Test
  fun testRedirect_307FollowUpIsOneShotThrows_closesResponseBodyAndPropagates() {
    val body = TrackingResponseBody("temp redirect", UTF_8_TEXT)
    val expected = IllegalStateException("isOneShot failed")
    val proceedCalls = AtomicInteger()
    val throwingOneShotBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun isOneShot(): Boolean = throw expected

        override fun writeTo(sink: BufferedSink) {
          sink.writeUtf8("payload")
        }
      }
    val request =
      Request.Builder().url("https://example.test/upload").post(throwingOneShotBody).build()

    val thrown =
      assertThrows(IllegalStateException::class.java) {
        val unused =
          executeFollowUpHandler(request = request) { req ->
            proceedCalls.incrementAndGet()
            fakeResponse(request = req, code = 307, location = "/other", body = body)
          }
      }

    assertThat(thrown).isSameInstanceAs(expected)
    assertThat(proceedCalls.get()).isEqualTo(1)
    assertThat(body.closeCount).isEqualTo(1)
  }

  @Test
  fun test401_checkedExceptionOnClose_ignoredQuietly() {
    val throwingBody =
      TrackingResponseBody(
        content = "unauthorized",
        mediaType = UTF_8_TEXT,
        onClose = { throw IOException("close failed") },
      )
    val attempts = AtomicInteger()

    val response =
      executeFollowUpHandler(
        configureClient = {
          authenticator { _, resp ->
            resp.request.newBuilder().header("Authorization", "Bearer tok").build()
          }
        }
      ) { req ->
        if (attempts.incrementAndGet() == 1) {
          fakeResponse(request = req, code = 401, body = throwingBody)
        } else {
          fakeResponse(request = req, code = 200, body = TrackingResponseBody("ok"))
        }
      }

    assertThat(throwingBody.closeCount).isEqualTo(1)
    assertThat(response.code).isEqualTo(200)
    assertThat(response.body.string()).isEqualTo("ok")
  }

  @Test
  fun testExecute_callTimeoutExpiresBeforeFollowUp_closesIntermediateBodyOnceAndThrowsTimeout() {
    val startNanos = System.nanoTime()
    val nowNanos = AtomicLong(startNanos)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val firstBody = TrackingResponseBody(content = "redirect", mediaType = UTF_8_TEXT)
    val decisions = mutableListOf<Pair<Int, Request?>>()
    var proceedCalls = 0

    val client =
      OkHttpClient.Builder()
        .eventListener(recordingFollowUpListener(decisions))
        .addInterceptor { chain ->
          val callTimeout = CallTimeout.from(chain.call(), clock)
          FollowUpHandler.execute(chain, callTimeout) { request ->
            proceedCalls++
            nowNanos.set(startNanos + SECONDS.toNanos(120))
            fakeResponse(request = request, code = 300, location = "/next", body = firstBody)
          }
        }
        .build()
    val call = client.newCall(Request.Builder().url("https://example.test/start").build())
    // Place the real deadline in the future so OkHttp's own AsyncTimeout does not fire before
    // FollowUpHandler runs, while advancing our fake clock past it inside proceed().
    call.timeout().deadlineNanoTime(startNanos + SECONDS.toNanos(60))

    val thrown = assertThrows(InterruptedIOException::class.java) { call.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(proceedCalls).isEqualTo(1)
    assertThat(firstBody.closeCount).isEqualTo(1)
    assertThat(decisions).isEmpty()
  }

  @Test
  fun test401_callTimeoutAlreadyExpiredBeforeAuthenticate_skipsAuthenticatorAndThrowsTimeout() {
    val startNanos = System.nanoTime()
    val nowNanos = AtomicLong(startNanos)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val firstBody = TrackingResponseBody(content = "unauthorized", mediaType = UTF_8_TEXT)
    val decisions = mutableListOf<Pair<Int, Request?>>()
    var authenticateCalls = 0

    val client =
      OkHttpClient.Builder()
        .authenticator { _, resp ->
          authenticateCalls++
          resp.request.newBuilder().header("Authorization", "Bearer tok").build()
        }
        .eventListener(recordingFollowUpListener(decisions))
        .addInterceptor { chain ->
          val callTimeout = CallTimeout.from(chain.call(), clock)
          FollowUpHandler.execute(chain, callTimeout) { request ->
            nowNanos.set(startNanos + SECONDS.toNanos(120))
            fakeResponse(request = request, code = 401, body = firstBody)
          }
        }
        .build()
    val call = client.newCall(defaultRequest)
    call.timeout().deadlineNanoTime(startNanos + SECONDS.toNanos(60))

    val thrown = assertThrows(InterruptedIOException::class.java) { call.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(authenticateCalls).isEqualTo(0)
    assertThat(firstBody.closeCount).isEqualTo(1)
    assertThat(decisions).isEmpty()
  }

  @Test
  fun test401_callTimeoutExpiresDuringAuthenticate_closes401BodyAndThrowsTimeout() {
    val startNanos = System.nanoTime()
    val nowNanos = AtomicLong(startNanos)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val firstBody = TrackingResponseBody(content = "unauthorized", mediaType = UTF_8_TEXT)
    val decisions = mutableListOf<Pair<Int, Request?>>()
    var proceedCalls = 0

    val client =
      OkHttpClient.Builder()
        .authenticator { _, resp ->
          nowNanos.set(startNanos + SECONDS.toNanos(120))
          resp.request.newBuilder().header("Authorization", "Bearer tok").build()
        }
        .eventListener(recordingFollowUpListener(decisions))
        .addInterceptor { chain ->
          val callTimeout = CallTimeout.from(chain.call(), clock)
          FollowUpHandler.execute(chain, callTimeout) { request ->
            proceedCalls++
            fakeResponse(request = request, code = 401, body = firstBody)
          }
        }
        .build()
    val call = client.newCall(defaultRequest)
    call.timeout().deadlineNanoTime(startNanos + SECONDS.toNanos(60))

    val thrown = assertThrows(InterruptedIOException::class.java) { call.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(proceedCalls).isEqualTo(1)
    assertThat(firstBody.closeCount).isEqualTo(1)
    assertThat(decisions).isEmpty()
  }

  @Test
  fun test401_callTimeoutExpiresDuringAuthenticateAtMaxFollowUps_throwsTimeoutNotProtocolException() {
    val startNanos = System.nanoTime()
    val nowNanos = AtomicLong(startNanos)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val bodies = mutableListOf<TrackingResponseBody>()
    val decisions = mutableListOf<Pair<Int, Request?>>()
    var proceedCalls = 0

    val client =
      OkHttpClient.Builder()
        .authenticator { _, resp ->
          if (proceedCalls == 21) {
            nowNanos.set(startNanos + SECONDS.toNanos(120))
          }
          resp.request.newBuilder().header("Authorization", "Bearer tok-$proceedCalls").build()
        }
        .eventListener(recordingFollowUpListener(decisions))
        .addInterceptor { chain ->
          val callTimeout = CallTimeout.from(chain.call(), clock)
          FollowUpHandler.execute(chain, callTimeout) { request ->
            proceedCalls++
            val body = TrackingResponseBody(content = "unauthorized", mediaType = UTF_8_TEXT)
            bodies.add(body)
            fakeResponse(request = request, code = 401, body = body)
          }
        }
        .build()
    val call = client.newCall(defaultRequest)
    call.timeout().deadlineNanoTime(startNanos + SECONDS.toNanos(60))

    val thrown = assertThrows(InterruptedIOException::class.java) { call.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(proceedCalls).isEqualTo(21)
    assertThat(bodies).hasSize(21)
    assertThat(bodies.last().closeCount).isEqualTo(1)
    assertThat(decisions).hasSize(20)
  }

  @Test
  fun testExecute_callTimeoutExpiresDuringProceedForTerminalResponse_closesBodyAndThrowsTimeout() {
    val startNanos = System.nanoTime()
    val nowNanos = AtomicLong(startNanos)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val decisions = mutableListOf<Pair<Int, Request?>>()
    var watcher: CallTimeout.Watcher? = null
    val responseBody =
      TrackingResponseBody(content = "ok", mediaType = UTF_8_TEXT, onClose = { watcher?.exit() })

    val client =
      OkHttpClient.Builder()
        .eventListener(recordingFollowUpListener(decisions))
        .addInterceptor { chain ->
          val callTimeout = CallTimeout.from(chain.call(), clock)
          FollowUpHandler.execute(chain, callTimeout) { request ->
            nowNanos.set(startNanos + SECONDS.toNanos(120))
            // Mirrors HttpEngineBodySource starting CallTimeout.Watcher right as the deadline
            // elapses, which synchronously latches timedOut and cancels the call.
            watcher = callTimeout.startWatcher {}
            fakeResponse(request = request, code = 200, body = responseBody)
          }
        }
        .build()
    val call = client.newCall(defaultRequest)
    // Place the real deadline in the future so OkHttp's own AsyncTimeout does not fire before
    // FollowUpHandler runs; without FollowUpHandler's pre-return checkNotExpired(), RealCall
    // would observe call.isCanceled() == true and throw IOException("Canceled") instead of timeout.
    call.timeout().deadlineNanoTime(startNanos + SECONDS.toNanos(60))

    val thrown = assertThrows(InterruptedIOException::class.java) { call.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(responseBody.closeCount).isEqualTo(1)
    assertThat(decisions).isEmpty()
  }

  @Test
  fun test401_callTimeoutExpiresDuringAuthenticateReturningNull_closes401BodyAndThrowsTimeout() {
    val startNanos = System.nanoTime()
    val nowNanos = AtomicLong(startNanos)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val firstBody = TrackingResponseBody(content = "unauthorized", mediaType = UTF_8_TEXT)
    val decisions = mutableListOf<Pair<Int, Request?>>()

    val client =
      OkHttpClient.Builder()
        .authenticator { _, _ ->
          nowNanos.set(startNanos + SECONDS.toNanos(120))
          null
        }
        .eventListener(recordingFollowUpListener(decisions))
        .addInterceptor { chain ->
          val callTimeout = CallTimeout.from(chain.call(), clock)
          FollowUpHandler.execute(chain, callTimeout) { request ->
            fakeResponse(request = request, code = 401, body = firstBody)
          }
        }
        .build()
    val call = client.newCall(defaultRequest)
    call.timeout().deadlineNanoTime(startNanos + SECONDS.toNanos(60))

    val thrown = assertThrows(InterruptedIOException::class.java) { call.execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(firstBody.closeCount).isEqualTo(1)
    assertThat(decisions).isEmpty()
  }

  private fun executeFollowUpHandler(
    request: Request = defaultRequest,
    configureClient: OkHttpClient.Builder.() -> Unit = {},
    upstreamInterceptor: ((Interceptor.Chain) -> Response)? = null,
    proceed: (Request) -> Response,
  ): Response {
    val client =
      OkHttpClient.Builder()
        .apply(configureClient)
        .apply {
          if (upstreamInterceptor != null) {
            addInterceptor(upstreamInterceptor)
          }
        }
        .addInterceptor { chain ->
          FollowUpHandler.execute(chain, CallTimeout.NONE, proceed = proceed)
        }
        .build()
    return client.newCall(request).execute()
  }

  private fun recordingFollowUpListener(
    decisions: MutableList<Pair<Int, Request?>>
  ): EventListener =
    object : EventListener() {
      override fun followUpDecision(call: Call, networkResponse: Response, nextRequest: Request?) {
        decisions.add(networkResponse.code to nextRequest)
      }
    }

  private fun oneShotBody(content: String): RequestBody =
    object : RequestBody() {
      override fun contentType(): MediaType = UTF_8_TEXT

      override fun isOneShot(): Boolean = true

      override fun writeTo(sink: BufferedSink) {
        sink.writeUtf8(content)
      }
    }

  private fun fakeResponse(
    request: Request,
    code: Int,
    location: String? = null,
    headers: Headers = Headers.headersOf(),
    body: ResponseBody = TrackingResponseBody("", UTF_8_TEXT),
  ): Response =
    Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(code)
      .message("Status $code")
      .headers(headers)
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
      // FollowUpHandler's closeQuietly() behavior directly.
      source.close()
    }
  }

  companion object {
    private val UTF_8_TEXT = "text/plain; charset=UTF-8".toMediaType()
  }
}
