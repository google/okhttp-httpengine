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
import android.net.http.NetworkException
import android.os.Build
import android.os.Process
import androidx.annotation.RequiresExtension
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.charset.StandardCharsets.UTF_8
import java.security.KeyFactory
import java.security.KeyPair
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.BufferedSink
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.runners.Parameterized.Parameters

@RunWith(Parameterized::class)
class HttpEngineInterceptorEndToEndTest(private val transportMode: TransportMode) {

  @get:Rule val requiresHttpEngine = RequiresHttpEngineRule { transportMode.usesHttpEngine }

  @get:Rule val server = MockWebServer()

  private val underTest: HttpEngineInterceptor = transportMode.createInterceptor()

  @Test
  fun testTrafficStatsTag_syncExecute_succeedsAcrossTagChangesAndPreservesThreadTag() {
    server.enqueue(MockResponse().setBody("first"))
    server.enqueue(MockResponse().setBody("second"))
    server.enqueue(MockResponse().setBody("zero"))
    server.enqueue(MockResponse().setBody("untagged"))
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val previousTag = TrafficStats.getThreadStatsTag()
    try {
      TrafficStats.setThreadStatsTag(0x12345678)
      client.newCall(Request.Builder().url(server.url("/first")).build()).execute().use { response
        ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("first")
      }
      assertThat(TrafficStats.getThreadStatsTag()).isEqualTo(0x12345678)

      // Exercise changing tags across sequential requests to the same host.
      TrafficStats.setThreadStatsTag(0x87654321.toInt())
      client.newCall(Request.Builder().url(server.url("/second")).build()).execute().use { response
        ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("second")
      }
      assertThat(TrafficStats.getThreadStatsTag()).isEqualTo(0x87654321.toInt())

      // Explicit tag 0 is distinct from TrafficStats.UNSUPPORTED (-1).
      TrafficStats.setThreadStatsTag(0)
      client.newCall(Request.Builder().url(server.url("/zero")).build()).execute().use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("zero")
      }
      assertThat(TrafficStats.getThreadStatsTag()).isEqualTo(0)

      TrafficStats.clearThreadStatsTag()
      client.newCall(Request.Builder().url(server.url("/untagged")).build()).execute().use {
        response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("untagged")
      }
      assertThat(TrafficStats.getThreadStatsTag()).isEqualTo(TrafficStats.UNSUPPORTED)
    } finally {
      TrafficStats.setThreadStatsTag(previousTag)
    }
  }

  @Test
  fun testTrafficStatsTag_asyncEnqueueWithUpstreamTaggingInterceptor_succeeds() {
    server.enqueue(MockResponse().setBody("async-tagged"))
    val observedTagInUpstream = AtomicInteger(TrafficStats.UNSUPPORTED)
    val client =
      OkHttpClient.Builder()
        .addInterceptor { chain ->
          val previousTag = TrafficStats.getThreadStatsTag()
          try {
            TrafficStats.setThreadStatsTag(0x12345678)
            observedTagInUpstream.set(TrafficStats.getThreadStatsTag())
            chain.proceed(chain.request())
          } finally {
            TrafficStats.setThreadStatsTag(previousTag)
          }
        }
        .addInterceptor(underTest)
        .build()

    val bodyRef = AtomicReference<String>()
    val failureRef = AtomicReference<IOException>()
    val done = CountDownLatch(1)
    client
      .newCall(Request.Builder().url(server.url("/async")).build())
      .enqueue(
        object : Callback {
          override fun onFailure(call: Call, e: IOException) {
            failureRef.set(e)
            done.countDown()
          }

          override fun onResponse(call: Call, response: Response) {
            try {
              response.use { bodyRef.set(it.body.string()) }
            } catch (e: IOException) {
              failureRef.set(e)
            } finally {
              done.countDown()
            }
          }
        }
      )

    assertThat(done.await(10, SECONDS)).isTrue()
    assertThat(failureRef.get()).isNull()
    assertThat(bodyRef.get()).isEqualTo("async-tagged")
    assertThat(observedTagInUpstream.get()).isEqualTo(0x12345678)
  }

  @Test
  fun testTrafficStatsTag_redirectFollowUp_succeedsAndPreservesThreadTag() {
    server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/final"))
    server.enqueue(MockResponse().setBody("redirected"))
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val previousTag = TrafficStats.getThreadStatsTag()
    try {
      TrafficStats.setThreadStatsTag(0x12345678)
      client.newCall(Request.Builder().url(server.url("/start")).build()).execute().use { response
        ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("redirected")
      }
      assertThat(TrafficStats.getThreadStatsTag()).isEqualTo(0x12345678)
    } finally {
      TrafficStats.setThreadStatsTag(previousTag)
    }
  }

  @Test
  fun testTrafficStatsUid_selfUid_succeedsAndPreservesThreadUid() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
      assumeTrue("TrafficStats.setThreadStatsUid requires API 28+", false)
      return
    }
    server.enqueue(MockResponse().setBody("uid-tagged"))
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val previousTag = TrafficStats.getThreadStatsTag()
    val previousUid = TrafficStats.getThreadStatsUid()
    try {
      TrafficStats.setThreadStatsTag(0x12345678)
      TrafficStats.setThreadStatsUid(Process.myUid())
      client.newCall(Request.Builder().url(server.url("/uid")).build()).execute().use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("uid-tagged")
      }
      assertThat(TrafficStats.getThreadStatsTag()).isEqualTo(0x12345678)
      assertThat(TrafficStats.getThreadStatsUid()).isEqualTo(Process.myUid())
    } finally {
      TrafficStats.setThreadStatsUid(previousUid)
      TrafficStats.setThreadStatsTag(previousTag)
    }
  }

  @Test
  @RequiresHttpEngine(
    "Verifies HttpEngine UrlRequest.Builder.setTrafficStatsTag() HTTP/2 connection isolation"
  )
  fun testTrafficStatsTag_http2ConcurrentRequests_isolatedAcrossTagsAndSharedWithinTag() {
    enableProtocol(Protocol.HTTP_2)

    val tagA = 0x12345678
    val tagB = 0x87654321.toInt()
    val holdArrived = CountDownLatch(1)
    val releaseHold = CountDownLatch(1)
    val holdSeq = AtomicInteger(-1)
    val sameTagSeq = AtomicInteger(-1)
    val otherTagSeq = AtomicInteger(-1)
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
          when (request.path) {
            "/hold" -> {
              holdSeq.set(request.sequenceNumber)
              holdArrived.countDown()
              check(releaseHold.await(10, SECONDS)) { "Timed out waiting to release /hold" }
              MockResponse().setBody("held")
            }
            "/same-tag" -> {
              sameTagSeq.set(request.sequenceNumber)
              MockResponse().setBody("same-tag")
            }
            "/other-tag" -> {
              otherTagSeq.set(request.sequenceNumber)
              MockResponse().setBody("other-tag")
            }
            else -> MockResponse().setResponseCode(404)
          }
      }

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val holdProtocol = AtomicReference<Protocol?>()
    val holdBody = AtomicReference<String?>()
    val holdError = AtomicReference<Throwable?>()
    val holdThread =
      Thread(
        {
          val previousThreadTag = TrafficStats.getThreadStatsTag()
          try {
            TrafficStats.setThreadStatsTag(tagA)
            client.newCall(Request.Builder().url(server.url("/hold")).build()).execute().use {
              response ->
              holdProtocol.set(response.protocol)
              holdBody.set(response.body.string())
            }
          } catch (t: Throwable) {
            holdError.set(t)
          } finally {
            TrafficStats.setThreadStatsTag(previousThreadTag)
          }
        },
        "TrafficStatsHoldThread",
      )

    val previousMainTag = TrafficStats.getThreadStatsTag()
    holdThread.start()
    try {
      assertThat(holdArrived.await(10, SECONDS)).isTrue()

      // Same TrafficStats tag multiplexes onto the active HTTP/2 connection (sequenceNumber == 1).
      TrafficStats.setThreadStatsTag(tagA)
      client.newCall(Request.Builder().url(server.url("/same-tag")).build()).execute().use {
        response ->
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("same-tag")
      }

      // Different TrafficStats tag cannot share the active tagA HTTP/2 connection and must open a
      // separate connection (sequenceNumber == 0).
      TrafficStats.setThreadStatsTag(tagB)
      client.newCall(Request.Builder().url(server.url("/other-tag")).build()).execute().use {
        response ->
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("other-tag")
      }
    } finally {
      TrafficStats.setThreadStatsTag(previousMainTag)
      releaseHold.countDown()
      holdThread.join(SECONDS.toMillis(10))
    }

    assertThat(holdThread.isAlive).isFalse()
    assertThat(holdError.get()).isNull()
    assertThat(holdProtocol.get()).isEqualTo(Protocol.HTTP_2)
    assertThat(holdBody.get()).isEqualTo("held")
    assertThat(holdSeq.get()).isEqualTo(0)
    assertThat(sameTagSeq.get()).isEqualTo(1)
    assertThat(otherTagSeq.get()).isEqualTo(0)
  }

  @Test
  fun testEndToEnd_post() {
    server.dispatcher = ECHO_RESPONSE_DISPATCHER

    assertEchoRequest(
      Request.Builder()
        .post(BODY_CONTENT.toRequestBody(UTF_8_TEXT))
        .url(server.url("/google"))
        .build(),
      BODY_CONTENT,
      underTest,
    )
  }

  @Test
  fun testEndToEnd_get() {
    server.dispatcher = ECHO_RESPONSE_DISPATCHER

    assertEchoRequest(
      Request.Builder().get().url(server.url("/google")).build(),
      ByteArray(0),
      underTest,
    )
  }

  @Test
  fun testCancel() {
    // Delay the server response so we have enough time to cancel.
    server.dispatcher = withBodyDelay(ECHO_RESPONSE_DISPATCHER, 10, SECONDS)

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()

    val request =
      Request.Builder()
        .post(BODY_CONTENT.toRequestBody(UTF_8_TEXT))
        .url(server.url("/google"))
        .build()

    val call = client.newCall(request)

    val latch = CountDownLatch(1)
    val callbackThrowable = AtomicReference<Throwable>()

    call.enqueue(
      object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          callbackThrowable.set(e)
          latch.countDown()
        }

        override fun onResponse(call: Call, response: Response) {
          callbackThrowable.set(AssertionError("The call shouldn't have succeeded!"))
          latch.countDown()
        }
      }
    )

    call.cancel()
    latch.await()

    assertThat(callbackThrowable.get()).isInstanceOf(IOException::class.java)
    assertThat(callbackThrowable.get()).hasMessageThat().containsMatch("(?i)cancell?ed")
  }

  @Test
  fun testRedirect_noRedirects() {
    server.enqueue(
      MockResponse()
        .setResponseCode(303)
        .addHeader("foo", "bar")
        .addHeader("Location", "/greatplace")
    )

    val client = OkHttpClient.Builder().followRedirects(false).addInterceptor(underTest).build()

    val request =
      Request.Builder()
        .post(BODY_CONTENT.toRequestBody(UTF_8_TEXT))
        .url(server.url("/google"))
        .build()

    client.newCall(request).execute().use { response ->
      assertThat(response.protocol).isEqualTo(Protocol.HTTP_1_1)
      assertThat(response.code).isEqualTo(303)

      assertThat(response.headers.toMultimap())
        .containsExactly(
          "foo",
          listOf("bar"),
          "content-length",
          listOf("0"),
          "location",
          listOf("/greatplace"),
        )
    }
  }

  @Test
  @RequiresHttpEngine("HttpEngine does not provide bodies of redirect responses")
  fun testRedirect_noRedirects_bodyNotReadable() {
    server.enqueue(
      MockResponse()
        .setResponseCode(303)
        .addHeader("foo", "bar")
        .addHeader("Location", "/greatplace")
    )

    val client = OkHttpClient.Builder().followRedirects(false).addInterceptor(underTest).build()

    val request =
      Request.Builder()
        .post(BODY_CONTENT.toRequestBody(UTF_8_TEXT))
        .url(server.url("/google"))
        .build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(303)
      val e = assertThrows(IllegalStateException::class.java) { response.body.string() }
      assertThat(e)
        .hasMessageThat()
        .contains("HttpEngine does not provide bodies of redirect responses")
    }
  }

  @Test
  fun testRedirect_withRedirects_success() {
    server.enqueue(
      MockResponse()
        .setResponseCode(301)
        .addHeader("Location: /b")
        .addHeader("Test", "Redirect from /a to /b")
        .setBody("/a has moved!")
    )
    server.enqueue(
      MockResponse()
        .setResponseCode(302)
        .addHeader("Location: /c")
        .addHeader("Test", "Redirect from /b to /c")
        .setBody("/b has moved!")
    )
    server.enqueue(
      MockResponse().setResponseCode(200).addHeader("foo", "bar").setBody("Finally reached /c!")
    )

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()

    val request =
      Request.Builder()
        .post(BODY_CONTENT.toRequestBody(UTF_8_TEXT))
        .url(server.url("/google"))
        .build()

    client.newCall(request).execute().use { response ->
      assertThat(response.protocol).isEqualTo(Protocol.HTTP_1_1)
      assertThat(response.code).isEqualTo(200)

      assertThat(response.headers.toMultimap())
        .containsExactly("content-length", listOf("19"), "foo", listOf("bar"))

      assertThat(response.body.string()).isEqualTo("Finally reached /c!")

      assertThat(response.request.url.encodedPath).isEqualTo("/c")
      val priorResponse = checkNotNull(response.priorResponse)
      assertThat(priorResponse.request.url.encodedPath).isEqualTo("/b")
      assertThat(checkNotNull(priorResponse.priorResponse).request.url.encodedPath)
        .isEqualTo("/google")
    }
  }

  @Test
  fun testRedirect_withRedirects_cycle() {
    for (i in 0 until 11) {
      server.enqueue(
        MockResponse()
          .setResponseCode(301)
          .addHeader("Location: /b")
          .addHeader("Test", "Redirect from /a to /b")
          .setBody("/a has moved!")
      )
      server.enqueue(
        MockResponse()
          .setResponseCode(302)
          .addHeader("Location: /a")
          .addHeader("Test", "Redirect from /b to /a")
          .setBody("/b has moved!")
      )
    }

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()

    val request =
      Request.Builder().post(BODY_CONTENT.toRequestBody(UTF_8_TEXT)).url(server.url("/a")).build()

    val e = assertThrows(IOException::class.java) { client.newCall(request).execute() }

    assertThat(e).hasMessageThat().contains("Too many follow-up requests: 21")
  }

  @Test
  fun testRedirect_307_maintainsPostAndBody() {
    server.enqueue(MockResponse().setResponseCode(307).addHeader("Location: /b"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("Reached /b!"))

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()

    val request =
      Request.Builder().post("Request Body".toRequestBody(UTF_8_TEXT)).url(server.url("/a")).build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("Reached /b!")
    }

    val request1 = server.takeRequest()
    assertThat(request1.method).isEqualTo("POST")
    assertThat(request1.path).isEqualTo("/a")
    assertThat(request1.body.readUtf8()).isEqualTo("Request Body")

    val request2 = server.takeRequest()
    assertThat(request2.method).isEqualTo("POST")
    assertThat(request2.path).isEqualTo("/b")
    assertThat(request2.body.readUtf8()).isEqualTo("Request Body")
  }

  @Test
  fun testRedirect_300_followsRedirectAndStripsPriorResponseBody() {
    server.enqueue(
      MockResponse()
        .setResponseCode(300)
        .addHeader("Location", "/b")
        .addHeader("Content-Type", "text/plain; charset=UTF-8")
        .setBody("Multiple choices")
    )
    server.enqueue(MockResponse().setResponseCode(200).setBody("Reached /b!"))

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/a")).build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("Reached /b!")

      val priorResponse = checkNotNull(response.priorResponse)
      assertThat(priorResponse.code).isEqualTo(300)
      assertThat(priorResponse.body.contentType()).isEqualTo(UTF_8_TEXT)
      assertThat(priorResponse.body.contentLength()).isEqualTo(16L)

      priorResponse.close()
      val e = assertThrows(IllegalStateException::class.java) { priorResponse.body.string() }
      assertThat(e).hasMessageThat().contains("Unreadable ResponseBody!")
    }
  }

  @Test
  fun testRedirect_300_noRedirects_bodyIsReadable() {
    server.enqueue(
      MockResponse()
        .setResponseCode(300)
        .addHeader("Location", "/b")
        .addHeader("Content-Type", "text/plain; charset=UTF-8")
        .setBody("Multiple choices")
    )

    val client = OkHttpClient.Builder().followRedirects(false).addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/a")).build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(300)
      assertThat(response.header("Location")).isEqualTo("/b")
      assertThat(response.priorResponse).isNull()
      assertThat(response.body.contentType()).isEqualTo(UTF_8_TEXT)
      assertThat(response.body.contentLength()).isEqualTo(16L)
      assertThat(response.body.string()).isEqualTo("Multiple choices")
    }
  }

  @Test
  fun testRedirect_300_chainedWithDelayedBodies_closesIntermediateResponses() {
    // Chain more than HttpEngine/Chromium's 6-connection per-host HTTP/1.1 pool limit with long
    // body delays. If intermediate HTTP 300 UrlRequests are not closed before issuing follow-ups,
    // all 6 connection slots are leaked and hop 7 stalls for the full delay.
    val hops = 8
    for (i in 0 until hops) {
      server.enqueue(
        MockResponse()
          .setResponseCode(300)
          .addHeader("Location", "/hop-${i + 1}")
          .addHeader("Content-Type", "text/plain; charset=UTF-8")
          .setBody("choice-$i")
          .setBodyDelay(30, SECONDS)
      )
    }
    server.enqueue(MockResponse().setResponseCode(200).setBody("Reached final!"))

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/hop-0")).build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("Reached final!")

      var priorCount = 0
      var prior = response.priorResponse
      while (prior != null) {
        val currentPrior = prior
        assertThat(currentPrior.code).isEqualTo(300)
        assertThat(currentPrior.body.contentType()).isEqualTo(UTF_8_TEXT)
        val e = assertThrows(IllegalStateException::class.java) { currentPrior.body.string() }
        assertThat(e).hasMessageThat().contains("Unreadable ResponseBody!")
        priorCount++
        prior = currentPrior.priorResponse
      }
      assertThat(priorCount).isEqualTo(hops)
    }
  }

  private data class RedirectHop(val code: Int, val contentType: String?, val body: String)

  @Test
  fun testRedirect_priorResponseBodyNotReadable_preservesMetadataAcrossRedirectCodes() {
    val hops =
      listOf(
        RedirectHop(300, "text/plain; charset=UTF-8", "body-300"),
        RedirectHop(301, "text/html; charset=UTF-8", "body-301-longer"),
        RedirectHop(302, "application/json; charset=UTF-8", "{\"code\":302}"),
        RedirectHop(303, "text/plain; charset=UTF-8", "body-303"),
        RedirectHop(307, "application/octet-stream", "body-307-bytes"),
        RedirectHop(308, null, "body-308-no-type"),
      )
    for ((index, hop) in hops.withIndex()) {
      val (code, contentType, body) = hop
      val mockResponse =
        MockResponse()
          .setResponseCode(code)
          .addHeader("Location", "/hop-${index + 1}")
          .setBody(body)
      if (contentType != null) {
        mockResponse.addHeader("Content-Type", contentType)
      }
      server.enqueue(mockResponse)
    }
    server.enqueue(MockResponse().setResponseCode(200).setBody("done"))

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/hop-0")).build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("done")

      var prior = response.priorResponse
      for ((expectedCode, expectedContentType, expectedBody) in hops.asReversed()) {
        val currentPrior = checkNotNull(prior)
        assertThat(currentPrior.code).isEqualTo(expectedCode)
        assertThat(currentPrior.body.contentType()).isEqualTo(expectedContentType?.toMediaType())
        assertThat(currentPrior.body.contentLength()).isEqualTo(expectedBody.length.toLong())
        currentPrior.close()
        val e = assertThrows(IllegalStateException::class.java) { currentPrior.body.string() }
        assertThat(e).hasMessageThat().contains("Unreadable ResponseBody!")
        prior = currentPrior.priorResponse
      }
      assertThat(prior).isNull()
    }
  }

  @Test
  fun testRequestBodyCallbacks_runOnCallerThread() {
    server.enqueue(MockResponse().setResponseCode(307).addHeader("Location: /b"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("Reached /b!"))

    val callerThread = Thread.currentThread()
    val contentTypeThreads = mutableListOf<Thread>()
    val contentLengthThreads = mutableListOf<Thread>()
    val isOneShotThreads = mutableListOf<Thread>()
    val writeToThreads = mutableListOf<Thread>()
    val delegateBody = "Request Body".toRequestBody(UTF_8_TEXT)

    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType? {
          contentTypeThreads.add(Thread.currentThread())
          return delegateBody.contentType()
        }

        override fun contentLength(): Long {
          contentLengthThreads.add(Thread.currentThread())
          return delegateBody.contentLength()
        }

        override fun isOneShot(): Boolean {
          isOneShotThreads.add(Thread.currentThread())
          return false
        }

        override fun writeTo(sink: BufferedSink) {
          writeToThreads.add(Thread.currentThread())
          delegateBody.writeTo(sink)
        }
      }

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().post(requestBody).url(server.url("/a")).build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("Reached /b!")
    }

    assertThat(server.takeRequest().body.readUtf8()).isEqualTo("Request Body")
    assertThat(server.takeRequest().body.readUtf8()).isEqualTo("Request Body")

    assertThat(contentTypeThreads).isNotEmpty()
    assertThat(contentTypeThreads.distinct()).containsExactly(callerThread)
    assertThat(contentLengthThreads).isNotEmpty()
    assertThat(contentLengthThreads.distinct()).containsExactly(callerThread)
    assertThat(isOneShotThreads).containsExactly(callerThread)
    assertThat(writeToThreads).containsExactly(callerThread, callerThread)
    assertThat(callerThread.isInterrupted).isFalse()
  }

  @Test
  fun testEarlyErrorResponseDuringUpload_deliversErrorResponseEvenIfWriteToSwallowsExceptions() {
    server.enqueue(
      MockResponse()
        .setResponseCode(413)
        .addHeader("Connection", "close")
        .setBody("Payload too large")
        .setSocketPolicy(SocketPolicy.DO_NOT_READ_REQUEST_BODY)
    )

    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun contentLength(): Long = BODY_CONTENT.size.toLong()

        override fun writeTo(sink: BufferedSink) {
          try {
            var offset = 0
            while (offset < BODY_CONTENT.size) {
              val chunk = minOf(8192, BODY_CONTENT.size - offset)
              sink.write(BODY_CONTENT, offset, chunk)
              sink.flush()
              offset += chunk
            }
          } catch (_: IOException) {
            // Swallow abort/socket IOException and attempt extra operations before returning.
          }
          try {
            sink.close()
          } catch (_: IOException) {}
        }
      }

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().post(requestBody).url(server.url("/upload")).build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(413)
      assertThat(response.body.string()).isEqualTo("Payload too large")
    }
    assertThat(Thread.currentThread().isInterrupted).isFalse()
  }

  @Test
  @RequiresHttpEngine("Tests HttpEngine UploadDataProvider flow control and abort exception")
  fun testEarlyResponseBetweenUploadReads_responseCanStillBeRead() {
    enableProtocol(Protocol.HTTP_2)

    val readyForEarlyResponse = CountDownLatch(1)
    server.dispatcher =
      object : Dispatcher() {
        override fun peek(): MockResponse =
          MockResponse().setSocketPolicy(SocketPolicy.DO_NOT_READ_REQUEST_BODY)

        override fun dispatch(request: RecordedRequest): MockResponse {
          assertThat(readyForEarlyResponse.await(5, SECONDS)).isTrue()
          return MockResponse()
            .setResponseCode(413)
            .setBody("Payload too large")
            .setSocketPolicy(SocketPolicy.DO_NOT_READ_REQUEST_BODY)
        }
      }

    val abortException = AtomicReference<IOException>()
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun contentLength(): Long = 128 * 1024L

        override fun writeTo(sink: BufferedSink) {
          // Each 16 KiB write fills one HttpEngine UploadDataProvider.read() buffer and commits it
          // via onReadSucceeded(false), leaving activeRead == null. After 4 writes (64 KiB), the
          // HTTP/2 stream's 65,535-byte flow-control send window is full (since the server does
          // not read the request body), so HttpEngine does not issue a 5th
          // UploadDataProvider.read().
          repeat(4) {
            sink.write(ByteArray(16 * 1024))
            sink.flush()
          }
          readyForEarlyResponse.countDown()
          // This 5th write blocks in obtainActiveRead() with activeRead == null (in-between upload
          // reads) until the server's 413 response triggers onResponseStarted().
          try {
            sink.write(ByteArray(16 * 1024))
            sink.flush()
          } catch (e: IOException) {
            abortException.set(e)
          }
          try {
            sink.close()
          } catch (_: IOException) {}
        }
      }

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().post(requestBody).url(server.url("/upload")).build()

    client.newCall(request).execute().use { response ->
      assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
      assertThat(response.code).isEqualTo(413)
      assertThat(response.body.string()).isEqualTo("Payload too large")
    }
    assertThat(abortException.get())
      .hasMessageThat()
      .contains("Upload aborted because response started (HTTP 413)")
    assertThat(Thread.currentThread().isInterrupted).isFalse()
  }

  @Test
  @RequiresHttpEngine("Tests HttpEngine UploadDataProvider abort exception")
  fun testEarlyResponseInMiddleOfUploadRead_responseCanStillBeRead() {
    val writeToEntered = CountDownLatch(1)
    SingleThreadHttp2EarlyResponseServer(createLocalhostHandshakeCertificates(), writeToEntered)
      .use { http2Server ->
        val client = OkHttpClient.Builder().addInterceptor(underTest).build()
        val abortException = AtomicReference<IOException>()
        val requestBody =
          object : RequestBody() {
            override fun contentType(): MediaType = UTF_8_TEXT

            override fun contentLength(): Long = 64 * 1024L

            override fun writeTo(sink: BufferedSink) {
              // Entering writeTo() means HttpEngine has called the first UploadDataProvider.read()
              // and activeRead is currently held open (uncommitted) waiting for bytes.
              writeToEntered.countDown()
              // Send a barrier request over the same HTTP/2 connection. Because the server handles
              // frames sequentially on one thread, it cannot read or answer /barrier until after it
              // has flushed the 413 HEADERS, DATA(END_STREAM), and RST_STREAM(NO_ERROR) for /upload
              // onto the same socket. When /barrier completes, HttpEngine has therefore already
              // processed /upload's RST_STREAM(NO_ERROR) and invoked onResponseStarted() while the
              // first upload read is still active.
              client
                .newCall(Request.Builder().url(http2Server.url("/barrier")).build())
                .execute()
                .use {
                  assertThat(it.protocol).isEqualTo(Protocol.HTTP_2)
                  assertThat(it.code).isEqualTo(200)
                  assertThat(it.body.string()).isEmpty()
                }

              // Because Event.ResponseStarted is already queued while the first UploadRead is still
              // active, the very first write/flush must immediately throw
              // InterruptedByHttpEngineException without completing the first UploadRead.
              try {
                sink.write(ByteArray(100))
                sink.flush()
              } catch (e: IOException) {
                abortException.set(e)
              }
              try {
                sink.close()
              } catch (_: IOException) {}
            }
          }

        val request = Request.Builder().post(requestBody).url(http2Server.url("/upload")).build()

        client.newCall(request).execute().use { response ->
          assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
          assertThat(response.code).isEqualTo(413)
          assertThat(response.body.string()).isEqualTo("Payload too large")
        }
        assertThat(abortException.get())
          .hasMessageThat()
          .contains("Upload aborted because response started (HTTP 413)")
        assertThat(Thread.currentThread().isInterrupted).isFalse()
      }
  }

  @Test
  @RequiresHttpEngine(
    "Standard OkHttp does not rethrow write timeout when RequestBody.writeTo swallows sink exceptions"
  )
  fun testWriteTimeout_stalledUploadFailsEvenIfWriteToSwallowsExceptions() {
    val releaseServer = CountDownLatch(1)
    server.dispatcher =
      object : Dispatcher() {
        override fun peek(): MockResponse =
          MockResponse().setSocketPolicy(SocketPolicy.DO_NOT_READ_REQUEST_BODY)

        override fun dispatch(request: RecordedRequest): MockResponse {
          releaseServer.await(10, SECONDS)
          return MockResponse().setResponseCode(200)
        }
      }

    val chunk = ByteArray(64 * 1024)
    val totalBytes = 64L * 1024 * 1024
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun contentLength(): Long = totalBytes

        override fun writeTo(sink: BufferedSink) {
          var written = 0L
          while (written < totalBytes) {
            try {
              sink.write(chunk)
              sink.flush()
              written += chunk.size
            } catch (_: Throwable) {
              break
            }
          }
          try {
            sink.close()
          } catch (_: Throwable) {}
        }
      }

    val client =
      OkHttpClient.Builder().writeTimeout(200, MILLISECONDS).addInterceptor(underTest).build()
    val request = Request.Builder().post(requestBody).url(server.url("/upload")).build()

    try {
      val thrown =
        assertThrows(SocketTimeoutException::class.java) { client.newCall(request).execute() }
      assertThat(thrown).hasMessageThat().isEqualTo("timeout")
      assertThat(Thread.currentThread().isInterrupted).isFalse()
    } finally {
      releaseServer.countDown()
    }
  }

  @Test
  fun testReadTimeout_whileReadingResponseBody_throwsSocketTimeoutException() {
    server.enqueue(
      MockResponse().setResponseCode(200).setBody("Slow response body").setBodyDelay(10, SECONDS)
    )

    val client =
      OkHttpClient.Builder().readTimeout(200, MILLISECONDS).addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/slow-body")).build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      val thrown = assertThrows(SocketTimeoutException::class.java) { response.body.string() }
      if (transportMode.usesHttpEngine) {
        assertThat(thrown).hasMessageThat().isEqualTo("timeout")
      }
      assertThat(Thread.currentThread().isInterrupted).isFalse()
    }
  }

  @Test
  fun testReadTimeout_delayedResponseHeaders_timesOutAndCancelsRequest() {
    val releaseServer = CountDownLatch(1)
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          releaseServer.await(10, SECONDS)
          return MockResponse().setResponseCode(200).setBody("late")
        }
      }

    val client =
      OkHttpClient.Builder().readTimeout(200, MILLISECONDS).addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/slow-headers")).build()

    try {
      assertThrows(SocketTimeoutException::class.java) { client.newCall(request).execute() }
      assertThat(Thread.currentThread().isInterrupted).isFalse()
    } finally {
      releaseServer.countDown()
    }
  }

  @Test
  fun testReadTimeout_bodySourceTimeoutReflectsAndOverridesReadTimeout() {
    server.enqueue(
      MockResponse().setResponseCode(200).setBody("slow body").setBodyDelay(5, SECONDS)
    )

    val client = OkHttpClient.Builder().readTimeout(10, SECONDS).addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/slow-body")).build()

    client.newCall(request).execute().use { response ->
      val source = response.body.source()
      assertThat(source.timeout().timeoutNanos()).isEqualTo(SECONDS.toNanos(10))

      source.timeout().timeout(200, MILLISECONDS)
      assertThrows(SocketTimeoutException::class.java) { source.readUtf8() }
    }
  }

  @Test
  fun testCallTimeout_delayedResponseHeaders_timesOut() {
    val releaseServer = CountDownLatch(1)
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          releaseServer.await(10, SECONDS)
          return MockResponse().setResponseCode(200).setBody("late")
        }
      }

    val client =
      OkHttpClient.Builder()
        .callTimeout(300, MILLISECONDS)
        .readTimeout(10, SECONDS)
        .addInterceptor(underTest)
        .build()
    val call = client.newCall(Request.Builder().url(server.url("/slow-headers")).build())

    try {
      val thrown = assertThrows(InterruptedIOException::class.java) { call.execute() }
      assertThat(thrown).hasMessageThat().containsMatch("(?i)timeout")
      assertThat(call.isCanceled()).isTrue()
    } finally {
      releaseServer.countDown()
    }
  }

  @Test
  fun testCallTimeout_delayedResponseBody_timesOut() {
    server.enqueue(
      MockResponse().setResponseCode(200).setBody("slow body").setBodyDelay(5, SECONDS)
    )

    val client =
      OkHttpClient.Builder()
        .callTimeout(500, MILLISECONDS)
        .readTimeout(10, SECONDS)
        .addInterceptor(underTest)
        .build()
    val call = client.newCall(Request.Builder().url(server.url("/slow-body")).build())

    call.execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      val thrown = assertThrows(InterruptedIOException::class.java) { response.body.string() }
      assertThat(thrown).hasMessageThat().containsMatch("(?i)timeout")
      assertThat(call.isCanceled()).isTrue()
    }
  }

  @Test
  fun testCallTimeout_pausedBetweenBodyReads_timesOutEvenWithBufferedData() {
    val payload = ByteArray(64 * 1024) { 'a'.code.toByte() }
    server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))

    val client =
      OkHttpClient.Builder()
        .callTimeout(500, MILLISECONDS)
        .readTimeout(10, SECONDS)
        .addInterceptor(underTest)
        .build()
    val call = client.newCall(Request.Builder().url(server.url("/paused-body")).build())

    call.execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      val source = response.body.source()
      // Read 1 byte so the rest of the first buffer chunk stays buffered.
      assertThat(source.readByte()).isEqualTo('a'.code.toByte())
      Thread.sleep(700)
      val thrown = assertThrows(InterruptedIOException::class.java) { source.readByteArray() }
      assertThat(thrown).hasMessageThat().containsMatch("(?i)timeout")
      assertThat(call.isCanceled()).isTrue()
    }
  }

  @Test
  fun testCallTimeout_spansAcrossRedirects() {
    server.enqueue(
      MockResponse()
        .setResponseCode(302)
        .addHeader("Location", "/hop2")
        .setHeadersDelay(200, MILLISECONDS)
    )
    server.enqueue(
      MockResponse().setResponseCode(200).setBody("done").setHeadersDelay(300, MILLISECONDS)
    )

    val client =
      OkHttpClient.Builder()
        .callTimeout(350, MILLISECONDS)
        .readTimeout(10, SECONDS)
        .addInterceptor(underTest)
        .build()
    val call = client.newCall(Request.Builder().url(server.url("/hop1")).build())

    val thrown = assertThrows(InterruptedIOException::class.java) { call.execute() }
    assertThat(thrown).hasMessageThat().containsMatch("(?i)timeout")
    assertThat(call.isCanceled()).isTrue()
  }

  @Test
  fun testCallTimeout_asyncCallDelayedResponseBody_timesOut() {
    server.enqueue(
      MockResponse().setResponseCode(200).setBody("slow async body").setBodyDelay(5, SECONDS)
    )

    val client =
      OkHttpClient.Builder()
        .callTimeout(500, MILLISECONDS)
        .readTimeout(10, SECONDS)
        .addInterceptor(underTest)
        .build()
    val call = client.newCall(Request.Builder().url(server.url("/async-slow-body")).build())

    val done = CountDownLatch(1)
    val bodyFailure = AtomicReference<Throwable>()
    call.enqueue(
      object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          bodyFailure.set(AssertionError("Expected response headers before timeout", e))
          done.countDown()
        }

        override fun onResponse(call: Call, response: Response) {
          try {
            response.use { it.body.string() }
            bodyFailure.set(AssertionError("Expected body read to time out"))
          } catch (t: Throwable) {
            bodyFailure.set(t)
          } finally {
            done.countDown()
          }
        }
      }
    )

    assertThat(done.await(5, SECONDS)).isTrue()
    assertThat(bodyFailure.get()).isInstanceOf(InterruptedIOException::class.java)
    assertThat(bodyFailure.get()).hasMessageThat().containsMatch("(?i)timeout")
    assertThat(call.isCanceled()).isTrue()
  }

  @Test
  fun testCallTimeout_perCallDeadline_enforcedOnResponseBody() {
    server.enqueue(
      MockResponse().setResponseCode(200).setBody("slow deadline body").setBodyDelay(5, SECONDS)
    )

    val client = OkHttpClient.Builder().readTimeout(10, SECONDS).addInterceptor(underTest).build()
    val call = client.newCall(Request.Builder().url(server.url("/deadline-body")).build())
    call.timeout().deadline(500, MILLISECONDS)

    call.execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      val thrown = assertThrows(InterruptedIOException::class.java) { response.body.string() }
      assertThat(thrown).hasMessageThat().containsMatch("(?i)timeout")
      assertThat(call.isCanceled()).isTrue()
    }
  }

  @Test
  fun testCallTimeout_emptyBodyResponses_doNotCancelOrFailAfterCallTimeoutElapses() {
    val cases =
      listOf(
        Triple(
          Request.Builder().head().url(server.url("/empty-head")).build(),
          MockResponse().setResponseCode(200).setHeader("Content-Length", "1024"),
          200,
        ),
        Triple(
          Request.Builder().url(server.url("/empty-204")).build(),
          MockResponse().setResponseCode(204).removeHeader("Content-Length"),
          204,
        ),
        Triple(
          Request.Builder().url(server.url("/empty-304")).build(),
          MockResponse().setResponseCode(304).removeHeader("Content-Length"),
          304,
        ),
        Triple(
          Request.Builder().url(server.url("/empty-200-cl0")).build(),
          MockResponse().setResponseCode(200).setBody(""),
          200,
        ),
      )

    for ((request, mockResponse, expectedCode) in cases) {
      val canceledCalled = AtomicBoolean(false)
      val client =
        OkHttpClient.Builder()
          .callTimeout(150, MILLISECONDS)
          .readTimeout(10, SECONDS)
          .eventListener(
            object : EventListener() {
              override fun canceled(call: Call) {
                canceledCalled.set(true)
              }
            }
          )
          .addInterceptor(underTest)
          .build()

      server.enqueue(mockResponse)
      server.enqueue(MockResponse().setResponseCode(200).setBody("follow-up ok"))

      val call = client.newCall(request)
      call.execute().use { response ->
        assertThat(response.code).isEqualTo(expectedCode)
        // Sleep past the 150ms callTimeout before reading/closing the empty body.
        Thread.sleep(300)
        assertThat(call.isCanceled()).isFalse()
        assertThat(canceledCalled.get()).isFalse()
        assertThat(response.body.string()).isEmpty()
      }

      // Verify a follow-up request succeeds cleanly on the same client.
      client.newCall(Request.Builder().url(server.url("/follow-up")).build()).execute().use {
        followUpResponse ->
        assertThat(followUpResponse.code).isEqualTo(200)
        assertThat(followUpResponse.body.string()).isEqualTo("follow-up ok")
      }
    }
  }

  @Test
  fun testConnectTimeout_customConnectTimeout_allowsSlowResponseHeaders() {
    server.enqueue(
      MockResponse()
        .setResponseCode(200)
        .setBody("delayed headers ok")
        .setHeadersDelay(500, MILLISECONDS)
    )

    val client =
      OkHttpClient.Builder()
        .connectTimeout(150, MILLISECONDS)
        .readTimeout(10, SECONDS)
        .addInterceptor(underTest)
        .build()

    client
      .newCall(Request.Builder().url(server.url("/slow-headers-after-connect")).build())
      .execute()
      .use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("delayed headers ok")
      }
  }

  @Test
  fun testConnectTimeout_shorterThanReadTimeout_fallsThroughToReadTimeoutAfterConnect() {
    val releaseServer = CountDownLatch(1)
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          releaseServer.await(10, SECONDS)
          return MockResponse().setResponseCode(200).setBody("never")
        }
      }

    val client =
      OkHttpClient.Builder()
        .connectTimeout(150, MILLISECONDS)
        .readTimeout(500, MILLISECONDS)
        .addInterceptor(underTest)
        .build()
    val request = Request.Builder().url(server.url("/connect-then-read-timeout")).build()

    val startNanos = System.nanoTime()
    try {
      assertThrows(SocketTimeoutException::class.java) { client.newCall(request).execute() }
      val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
      // Must not time out at connectTimeout (150ms) once connected; waits for readTimeout (500ms).
      assertThat(elapsedMillis).isAtLeast(350L)
    } finally {
      releaseServer.countDown()
    }
  }

  @Test
  @RequiresHttpEngine("Standard OkHttp blocking socket I/O is not reliably interruptible")
  fun testInterrupt_whileWaitingForResponseHeaders_cancelsRequestAndThrowsInterruptedIOException() {
    val releaseServer = CountDownLatch(1)
    val callerThread = Thread.currentThread()
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          callerThread.interrupt()
          releaseServer.await(10, SECONDS)
          return MockResponse().setResponseCode(200).setBody("Unexpected response")
        }
      }

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/slow-headers")).build()

    try {
      assertThrows(InterruptedIOException::class.java) { client.newCall(request).execute() }
      assertThat(Thread.interrupted()).isTrue()
    } finally {
      Thread.interrupted()
      releaseServer.countDown()
    }
  }

  @Test
  @RequiresHttpEngine("Standard OkHttp blocking socket I/O is not reliably interruptible")
  fun testInterrupt_whileUploadingRequestBody_cancelsRequestAndThrowsInterruptedIOException() {
    val releaseServer = CountDownLatch(1)
    val callerThread = Thread.currentThread()
    server.dispatcher =
      object : Dispatcher() {
        override fun peek(): MockResponse =
          MockResponse().setSocketPolicy(SocketPolicy.DO_NOT_READ_REQUEST_BODY)

        override fun dispatch(request: RecordedRequest): MockResponse {
          callerThread.interrupt()
          releaseServer.await(10, SECONDS)
          return MockResponse().setResponseCode(200)
        }
      }

    val chunk = ByteArray(64 * 1024)
    val totalBytes = 64L * 1024 * 1024
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun contentLength(): Long = totalBytes

        override fun writeTo(sink: BufferedSink) {
          var written = 0L
          while (written < totalBytes) {
            try {
              sink.write(chunk)
              sink.flush()
              written += chunk.size
            } catch (_: Throwable) {
              break
            }
          }
          try {
            sink.close()
          } catch (_: Throwable) {}
        }
      }

    val client = OkHttpClient.Builder().writeTimeout(60, SECONDS).addInterceptor(underTest).build()
    val request = Request.Builder().post(requestBody).url(server.url("/upload")).build()

    try {
      assertThrows(InterruptedIOException::class.java) { client.newCall(request).execute() }
      assertThat(Thread.interrupted()).isTrue()
    } finally {
      Thread.interrupted()
      releaseServer.countDown()
    }
  }

  @Test
  @RequiresHttpEngine("Standard OkHttp blocking socket I/O is not reliably interruptible")
  fun testInterrupt_whileReadingResponseBody_cancelsRequestAndThrowsInterruptedIOException() {
    val releaseBody = CountDownLatch(1)
    server.enqueue(
      MockResponse().setResponseCode(200).setBody("Slow response body").setBodyDelay(10, SECONDS)
    )

    val client = OkHttpClient.Builder().readTimeout(60, SECONDS).addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/slow-body")).build()
    val callerThread = Thread.currentThread()
    val interrupter =
      Thread {
          try {
            releaseBody.await(5, SECONDS)
            Thread.sleep(50)
            callerThread.interrupt()
          } catch (_: InterruptedException) {}
        }
        .apply { start() }

    try {
      client.newCall(request).execute().use { response ->
        assertThat(response.code).isEqualTo(200)
        releaseBody.countDown()
        assertThrows(InterruptedIOException::class.java) { response.body.string() }
        assertThat(Thread.currentThread().isInterrupted).isTrue()
      }
      assertThat(Thread.interrupted()).isTrue()
    } finally {
      Thread.interrupted()
      interrupter.join()
    }
  }

  @Test
  @RequiresHttpEngine("Tests HttpEngineBodySource interrupt handling on buffered reads")
  fun testInterrupt_whileReadingBufferedResponseBody_cancelsRequestAndThrowsInterruptedIOException() {
    server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(BODY_CONTENT)))

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/large-body")).build()

    try {
      client.newCall(request).execute().use { response ->
        assertThat(response.code).isEqualTo(200)
        val source = response.body.source()
        // Read the first 8 KiB segment so that HttpEngineBodySource's 32 KiB direct buffer still
        // holds unread bytes.
        assertThat(source.readByteArray(8 * 1024)).hasLength(8 * 1024)
        Thread.currentThread().interrupt()
        assertThrows(InterruptedIOException::class.java) { source.readByteArray() }
        assertThat(Thread.currentThread().isInterrupted).isTrue()
      }
      assertThat(Thread.interrupted()).isTrue()
    } finally {
      Thread.interrupted()
    }
  }

  @Test
  fun testUploadErrorDuringStalledUpload_cancelsUrlRequestImmediatelyWithoutWaitingForNextRead() {
    val releaseServer = CountDownLatch(1)
    server.dispatcher =
      object : Dispatcher() {
        override fun peek(): MockResponse =
          MockResponse().setSocketPolicy(SocketPolicy.DO_NOT_READ_REQUEST_BODY)

        override fun dispatch(request: RecordedRequest): MockResponse {
          releaseServer.await(10, SECONDS)
          return MockResponse().setResponseCode(200)
        }
      }

    val expectedFailure = FileNotFoundException("Disk read failure mid-upload")
    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun contentLength(): Long = 64L * 1024 * 1024

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(16 * 1024))
          sink.flush()
          throw expectedFailure
        }
      }

    val client =
      OkHttpClient.Builder()
        .writeTimeout(60, SECONDS)
        .readTimeout(60, SECONDS)
        .addInterceptor(underTest)
        .build()
    val request = Request.Builder().post(requestBody).url(server.url("/upload")).build()

    try {
      val thrown =
        assertThrows(FileNotFoundException::class.java) { client.newCall(request).execute() }
      assertThat(thrown).isSameInstanceAs(expectedFailure)
      assertThat(Thread.currentThread().isInterrupted).isFalse()
    } finally {
      releaseServer.countDown()
    }
  }

  @Test
  @RequiresHttpEngine(
    "Asserts HttpEngine bridge length-mismatch error when sink close is swallowed"
  )
  fun testRequestBodySwallowsLengthMismatchException_stillFailsCall() {
    server.enqueue(MockResponse().setResponseCode(200).setBody("Unexpected success"))

    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(8 * 1024))
          try {
            sink.close()
          } catch (_: IOException) {
            // Swallow body-too-short exception and return normally.
          }
        }
      }

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().post(requestBody).url(server.url("/upload")).build()

    val e = assertThrows(IOException::class.java) { client.newCall(request).execute() }
    assertThat(e).hasMessageThat().contains("The source has been exhausted")
    assertThat(Thread.currentThread().isInterrupted).isFalse()
  }

  @Test
  fun testRequestBodyThrowsRuntimeException_cancelsUrlRequestAndPropagates() {
    server.enqueue(MockResponse().setResponseCode(200).setBody("Unexpected success"))

    val requestBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun contentLength(): Long = 16 * 1024L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(8 * 1024))
          sink.flush()
          throw IllegalStateException("writeTo boom")
        }
      }

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().post(requestBody).url(server.url("/upload")).build()

    val thrown =
      assertThrows(IllegalStateException::class.java) { client.newCall(request).execute() }
    assertThat(thrown).hasMessageThat().isEqualTo("writeTo boom")
    assertThat(Thread.currentThread().isInterrupted).isFalse()
  }

  @Test
  fun testRedirect_crossOrigin_stripsAuthorizationHeader() {
    MockWebServer().use { server2 ->
      server2.start()
      server.enqueue(MockResponse().setResponseCode(302).addHeader("Location: /same-origin"))
      server.enqueue(
        MockResponse()
          .setResponseCode(302)
          .addHeader("Location", server2.url("/cross-origin").toString())
      )
      server2.enqueue(MockResponse().setResponseCode(200).setBody("Reached server2!"))

      val client = OkHttpClient.Builder().addInterceptor(underTest).build()

      val request =
        Request.Builder().url(server.url("/start")).header("Authorization", "Bearer secret").build()

      client.newCall(request).execute().use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("Reached server2!")
      }

      val startRequest = server.takeRequest()
      assertThat(startRequest.path).isEqualTo("/start")
      assertThat(startRequest.getHeader("Authorization")).isEqualTo("Bearer secret")

      val sameOriginRequest = server.takeRequest()
      assertThat(sameOriginRequest.path).isEqualTo("/same-origin")
      assertThat(sameOriginRequest.getHeader("Authorization")).isEqualTo("Bearer secret")

      val crossOriginRequest = server2.takeRequest()
      assertThat(crossOriginRequest.path).isEqualTo("/cross-origin")
      assertThat(crossOriginRequest.getHeader("Authorization")).isNull()
    }
  }

  @Test
  fun testCookies_requestAndResponse() {
    server.enqueue(
      MockResponse()
        .setResponseCode(200)
        .addHeader("Set-Cookie", "c=3; Path=/")
        .addHeader("Set-Cookie", "d=4; Path=/google")
        .setBody("OK")
    )

    val savedCookies = mutableListOf<Pair<HttpUrl, List<Cookie>>>()
    val cookieJar =
      object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
          savedCookies.add(url to cookies)
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> =
          listOf(
            Cookie.Builder().name("a").value("1").domain(url.host).build(),
            Cookie.Builder().name("b").value("2").domain(url.host).build(),
          )
      }

    val client = OkHttpClient.Builder().cookieJar(cookieJar).addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/google")).build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("OK")
      assertThat(response.request.header("Cookie")).isNull()
    }

    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.getHeader("Cookie")).isEqualTo("a=1; b=2")

    assertThat(savedCookies).hasSize(1)
    assertThat(savedCookies[0].first).isEqualTo(server.url("/google"))
    assertThat(savedCookies[0].second.map(Cookie::toString))
      .containsExactly("c=3; path=/", "d=4; path=/google")
      .inOrder()
  }

  @Test
  fun testCookies_acrossRedirects() {
    server.enqueue(
      MockResponse()
        .setResponseCode(302)
        .addHeader("Location", "/b")
        .addHeader("Set-Cookie", "session=xyz; Path=/")
    )
    server.enqueue(
      MockResponse().setResponseCode(200).addHeader("Set-Cookie", "step=2; Path=/").setBody("OK")
    )

    val storedCookies = mutableMapOf<String, Cookie>()
    val cookieJar =
      object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
          for (cookie in cookies) {
            storedCookies[cookie.name] = cookie
          }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> =
          storedCookies.values.filter { it.matches(url) }
      }

    val client = OkHttpClient.Builder().cookieJar(cookieJar).addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/a")).build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("OK")
      assertThat(response.request.header("Cookie")).isNull()
      assertThat(checkNotNull(response.priorResponse).request.header("Cookie")).isNull()
    }

    val request1 = server.takeRequest()
    assertThat(request1.path).isEqualTo("/a")
    assertThat(request1.getHeader("Cookie")).isNull()

    val request2 = server.takeRequest()
    assertThat(request2.path).isEqualTo("/b")
    assertThat(request2.getHeader("Cookie")).isEqualTo("session=xyz")

    assertThat(storedCookies.keys).containsExactly("session", "step")
  }

  @Test
  fun testCookies_existingCookieHeaderInRequest() {
    server.enqueue(MockResponse().setResponseCode(200).setBody("1"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("2"))

    var jarCookies = emptyList<Cookie>()
    val cookieJar =
      object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {}

        override fun loadForRequest(url: HttpUrl): List<Cookie> = jarCookies
      }

    val client = OkHttpClient.Builder().cookieJar(cookieJar).addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/google")).header("Cookie", "manual=1").build()

    // When CookieJar returns no cookies, the manual Cookie header is preserved.
    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.request.header("Cookie")).isEqualTo("manual=1")
    }
    assertThat(server.takeRequest().getHeader("Cookie")).isEqualTo("manual=1")

    // When CookieJar returns cookies, the CookieJar header replaces the manual Cookie header on
    // the wire, while response.request retains the original request's header.
    jarCookies = listOf(Cookie.Builder().name("jar").value("2").domain(server.hostName).build())
    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.request.header("Cookie")).isEqualTo("manual=1")
    }
    assertThat(server.takeRequest().getHeader("Cookie")).isEqualTo("jar=2")
  }

  @Test
  fun testFixedLengthPost_stripsUserTransferEncodingAndOverwritesContentLength_http1() {
    assertFixedLengthPostSanitizesFramingHeaders(http2 = false)
  }

  @Test
  fun testFixedLengthPost_stripsUserTransferEncodingAndOverwritesContentLength_http2() {
    enableProtocol(Protocol.HTTP_2)
    assertFixedLengthPostSanitizesFramingHeaders(http2 = true)
  }

  private fun assertFixedLengthPostSanitizesFramingHeaders(http2: Boolean) {
    server.enqueue(MockResponse().setResponseCode(200).setBody("post-ok"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("followup-ok"))

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request =
      Request.Builder()
        .url(server.url("/upload"))
        .post("hello".toRequestBody(UTF_8_TEXT))
        .header("Transfer-Encoding", "chunked")
        .header("Content-Length", "999")
        .build()

    client.newCall(request).execute().use { response ->
      if (http2) {
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
      }
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("post-ok")
    }

    val recorded = server.takeRequest()
    assertThat(recorded.method).isEqualTo("POST")
    assertThat(recorded.body.readUtf8()).isEqualTo("hello")
    assertThat(recorded.getHeader("Transfer-Encoding")).isNull()
    assertThat(recorded.getHeader("Content-Length")).isEqualTo("5")
    assertThat(recorded.chunkSizes).isEmpty()

    // Verify a follow-up request succeeds cleanly without framing corruption on the connection.
    client.newCall(Request.Builder().url(server.url("/followup")).build()).execute().use { response
      ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("followup-ok")
    }
    assertThat(server.takeRequest().path).isEqualTo("/followup")
  }

  @Test
  fun testZeroLengthBody_stripsUserTransferEncodingAndOverwritesContentLength_http1() {
    assertZeroLengthBodySanitizesFramingHeaders(http2 = false)
  }

  @Test
  fun testZeroLengthBody_stripsUserTransferEncodingAndOverwritesContentLength_http2() {
    enableProtocol(Protocol.HTTP_2)
    assertZeroLengthBodySanitizesFramingHeaders(http2 = true)
  }

  private fun assertZeroLengthBodySanitizesFramingHeaders(http2: Boolean) {
    server.enqueue(MockResponse().setResponseCode(200).setBody("post-ok"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("delete-ok"))

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val postRequest =
      Request.Builder()
        .url(server.url("/empty-post"))
        .post(ByteArray(0).toRequestBody(null))
        .header("Transfer-Encoding", "chunked")
        .header("Content-Length", "999")
        .build()
    client.newCall(postRequest).execute().use { response ->
      if (http2) {
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
      }
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("post-ok")
    }

    val recordedPost = server.takeRequest()
    assertThat(recordedPost.method).isEqualTo("POST")
    assertThat(recordedPost.bodySize).isEqualTo(0)
    assertThat(recordedPost.getHeader("Transfer-Encoding")).isNull()
    assertThat(recordedPost.getHeader("Content-Length")).isEqualTo("0")
    assertThat(recordedPost.chunkSizes).isEmpty()

    val deleteRequest =
      Request.Builder()
        .url(server.url("/empty-delete"))
        .delete()
        .header("Transfer-Encoding", "chunked")
        .header("Content-Length", "999")
        .build()
    client.newCall(deleteRequest).execute().use { response ->
      if (http2) {
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
      }
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("delete-ok")
    }

    val recordedDelete = server.takeRequest()
    assertThat(recordedDelete.method).isEqualTo("DELETE")
    assertThat(recordedDelete.bodySize).isEqualTo(0)
    assertThat(recordedDelete.getHeader("Transfer-Encoding")).isNull()
    assertThat(recordedDelete.getHeader("Content-Length")).isEqualTo("0")
    assertThat(recordedDelete.chunkSizes).isEmpty()
  }

  @Test
  fun testUnknownLengthPost_stripsUserContentLengthAndTransferEncoding_http1() {
    assertUnknownLengthPostSanitizesFramingHeaders(http2 = false)
  }

  @Test
  fun testUnknownLengthPost_stripsUserContentLengthAndTransferEncoding_http2() {
    enableProtocol(Protocol.HTTP_2)
    assertUnknownLengthPostSanitizesFramingHeaders(http2 = true)
  }

  private fun assertUnknownLengthPostSanitizesFramingHeaders(http2: Boolean) {
    server.enqueue(MockResponse().setResponseCode(200).setBody("chunked-ok"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("followup-ok"))

    val streamingBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun contentLength(): Long = -1L

        override fun writeTo(sink: BufferedSink) {
          sink.writeUtf8("hello chunked")
        }
      }

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request =
      Request.Builder()
        .url(server.url("/chunked"))
        .post(streamingBody)
        .header("Content-Length", "999")
        .header("Transfer-Encoding", "gzip")
        .build()

    client.newCall(request).execute().use { response ->
      if (http2) {
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
      }
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("chunked-ok")
    }

    val recorded = server.takeRequest()
    assertThat(recorded.method).isEqualTo("POST")
    assertThat(recorded.body.readUtf8()).isEqualTo("hello chunked")
    assertThat(recorded.getHeader("Content-Length")).isNull()
    if (http2) {
      assertThat(recorded.getHeader("Transfer-Encoding")).isNull()
    } else {
      assertThat(recorded.getHeader("Transfer-Encoding")).isEqualTo("chunked")
      assertThat(recorded.chunkSizes).isNotEmpty()
    }

    // Verify a follow-up request succeeds cleanly without framing corruption on the connection.
    client.newCall(Request.Builder().url(server.url("/followup")).build()).execute().use { response
      ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("followup-ok")
    }
    assertThat(server.takeRequest().path).isEqualTo("/followup")
  }

  @Test
  @RequiresHttpEngine(
    "OkHttp BridgeInterceptor leaves Transfer-Encoding and Content-Length on bodyless requests"
  )
  fun testBodylessRequests_stripTransferEncodingAndContentLength_http1() {
    assertBodylessRequestsStripFramingHeaders(http2 = false)
  }

  @Test
  @RequiresHttpEngine(
    "OkHttp BridgeInterceptor leaves Transfer-Encoding and Content-Length on bodyless requests"
  )
  fun testBodylessRequests_stripTransferEncodingAndContentLength_http2() {
    enableProtocol(Protocol.HTTP_2)
    assertBodylessRequestsStripFramingHeaders(http2 = true)
  }

  private fun assertBodylessRequestsStripFramingHeaders(http2: Boolean) {
    server.enqueue(MockResponse().setResponseCode(200).setBody("get-ok"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("delete-ok"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("followup-ok"))

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val getRequest =
      Request.Builder()
        .url(server.url("/bodyless-get"))
        .get()
        .header("Transfer-Encoding", "chunked")
        .header("Content-Length", "999")
        .build()
    client.newCall(getRequest).execute().use { response ->
      if (http2) {
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
      }
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("get-ok")
    }

    val recordedGet = server.takeRequest()
    assertThat(recordedGet.method).isEqualTo("GET")
    assertThat(recordedGet.bodySize).isEqualTo(0)
    assertThat(recordedGet.getHeader("Transfer-Encoding")).isNull()
    assertThat(recordedGet.getHeader("Content-Length")).isNull()
    assertThat(recordedGet.chunkSizes).isEmpty()

    val deleteRequest =
      Request.Builder()
        .url(server.url("/bodyless-delete"))
        .method("DELETE", null)
        .header("Transfer-Encoding", "gzip")
        .header("Content-Length", "42")
        .build()
    client.newCall(deleteRequest).execute().use { response ->
      if (http2) {
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
      }
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("delete-ok")
    }

    val recordedDelete = server.takeRequest()
    assertThat(recordedDelete.method).isEqualTo("DELETE")
    assertThat(recordedDelete.bodySize).isEqualTo(0)
    assertThat(recordedDelete.getHeader("Transfer-Encoding")).isNull()
    assertThat(recordedDelete.getHeader("Content-Length")).isNull()
    assertThat(recordedDelete.chunkSizes).isEmpty()

    // Verify a follow-up request succeeds cleanly without TE.0 / CL.0 framing desynchronization.
    client.newCall(Request.Builder().url(server.url("/followup")).build()).execute().use { response
      ->
      if (http2) {
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
      }
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("followup-ok")
    }
    assertThat(server.takeRequest().path).isEqualTo("/followup")
  }

  @Test
  fun testConnectionHeader_preservedOnHttp1() {
    server.enqueue(MockResponse().setResponseCode(200).setBody("h1-ok"))
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val h1Request =
      Request.Builder().url(server.url("/h1-conn")).header("Connection", "close").build()
    client.newCall(h1Request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("h1-ok")
    }
    assertThat(server.takeRequest().getHeader("Connection")).isEqualTo("close")
  }

  @Test
  fun testConnectionAndTransferEncodingOnGet_strippedOnHttp2() {
    enableProtocol(Protocol.HTTP_2)
    server.enqueue(MockResponse().setResponseCode(200).setBody("h2-ok"))
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val h2Request =
      Request.Builder()
        .url(server.url("/h2-get"))
        .header("Connection", "close")
        .header("Transfer-Encoding", "chunked")
        .build()
    client.newCall(h2Request).execute().use { response ->
      assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("h2-ok")
    }
    val recorded = server.takeRequest()
    assertThat(recorded.getHeader("Connection")).isNull()
    assertThat(recorded.getHeader("Transfer-Encoding")).isNull()
  }

  @Test
  fun testAuthenticator_oauthTokenRefresh() {
    server.enqueue(
      MockResponse()
        .setResponseCode(401)
        .addHeader("WWW-Authenticate", "Bearer realm=\"api\", error=\"invalid_token\"")
        .addHeader("Content-Type", "application/json")
        .setBody("{\"error\":\"token_expired\"}")
    )
    server.enqueue(MockResponse().setResponseCode(200).setBody("authenticated"))

    var routeObserved = false
    val seenRoute = AtomicReference<Route?>()
    val seenChallengeSchemes = mutableListOf<String>()
    val client =
      OkHttpClient.Builder()
        .authenticator(
          Authenticator { route, response ->
            routeObserved = true
            seenRoute.set(route)
            seenChallengeSchemes.addAll(response.challenges().map { it.scheme })
            if (response.request.header("Authorization") != null) {
              null
            } else {
              response.request
                .newBuilder()
                .header("Authorization", "Bearer refreshed-token")
                .build()
            }
          }
        )
        .addInterceptor(underTest)
        .build()

    client.newCall(Request.Builder().url(server.url("/secret")).build()).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("authenticated")
      if (transportMode.usesHttpEngine) {
        assertThat(response.networkResponse).isNull()
      } else {
        assertThat(response.networkResponse).isNotNull()
      }

      val prior = checkNotNull(response.priorResponse)
      assertThat(prior.code).isEqualTo(401)
      assertThat(prior.body.contentType()).isEqualTo("application/json".toMediaType())
      assertThat(prior.body.contentLength())
        .isEqualTo("{\"error\":\"token_expired\"}".length.toLong())
      val thrown = assertThrows(IllegalStateException::class.java) { prior.body.string() }
      assertThat(thrown).hasMessageThat().contains("Unreadable ResponseBody!")
    }

    assertThat(routeObserved).isTrue()
    if (transportMode.usesHttpEngine) {
      assertThat(seenRoute.get()).isNull()
    } else {
      assertThat(seenRoute.get()).isNotNull()
    }
    assertThat(seenChallengeSchemes).containsExactly("Bearer")

    val expectedUserAgent = if (transportMode.usesHttpEngine) "Cronet/.*" else "okhttp/.*"
    val first = server.takeRequest()
    assertThat(first.getHeader("Authorization")).isNull()
    assertThat(first.getHeader("User-Agent")).containsMatch(expectedUserAgent)
    val retried = server.takeRequest()
    assertThat(retried.getHeader("Authorization")).isEqualTo("Bearer refreshed-token")
    assertThat(retried.getHeader("User-Agent")).containsMatch(expectedUserAgent)
  }

  @Test
  fun testAuthenticator_returnsNull_returns401BodyIntact() {
    server.enqueue(
      MockResponse()
        .setResponseCode(401)
        .addHeader("WWW-Authenticate", "Bearer realm=\"api\"")
        .setBody("invalid credentials")
    )

    val client =
      OkHttpClient.Builder().authenticator { _, _ -> null }.addInterceptor(underTest).build()

    client.newCall(Request.Builder().url(server.url("/secret")).build()).execute().use { response ->
      assertThat(response.code).isEqualTo(401)
      assertThat(response.priorResponse).isNull()
      assertThat(response.body.string()).isEqualTo("invalid credentials")
    }
    assertThat(server.requestCount).isEqualTo(1)
  }

  @Test
  fun testAuthenticator_defaultAuthenticatorNone_returns401BodyIntact() {
    server.enqueue(
      MockResponse()
        .setResponseCode(401)
        .addHeader("WWW-Authenticate", "Bearer realm=\"api\"")
        .setBody("no authenticator")
    )

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()

    client.newCall(Request.Builder().url(server.url("/secret")).build()).execute().use { response ->
      assertThat(response.code).isEqualTo(401)
      assertThat(response.priorResponse).isNull()
      assertThat(response.body.string()).isEqualTo("no authenticator")
    }
    assertThat(server.requestCount).isEqualTo(1)
  }

  @Test
  fun testAuthenticator_peekBodyInsideAuthenticate_retriesOrPreservesBodyForCaller() {
    server.enqueue(MockResponse().setResponseCode(401).setBody("{\"error\":\"token_expired\"}"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("ok-after-refresh"))
    server.enqueue(
      MockResponse().setResponseCode(401).setBody("{\"error\":\"insufficient_scope\"}")
    )

    val authenticator = Authenticator { _, response ->
      val bodyText = response.peekBody(1024).string()
      if (bodyText.contains("token_expired")) {
        response.request.newBuilder().header("Authorization", "Bearer refreshed").build()
      } else {
        null
      }
    }
    val client =
      OkHttpClient.Builder().authenticator(authenticator).addInterceptor(underTest).build()

    client.newCall(Request.Builder().url(server.url("/refresh")).build()).execute().use { response
      ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("ok-after-refresh")
    }

    client.newCall(Request.Builder().url(server.url("/forbidden-scope")).build()).execute().use {
      response ->
      assertThat(response.code).isEqualTo(401)
      assertThat(response.body.string()).isEqualTo("{\"error\":\"insufficient_scope\"}")
    }
  }

  @Test
  fun testAuthenticator_infinite401Loop_hitsMaxFollowUps() {
    repeat(21) {
      server.enqueue(
        MockResponse()
          .setResponseCode(401)
          .addHeader("WWW-Authenticate", "Bearer realm=\"api\"")
          .setBody("still unauthorized")
      )
    }

    val client =
      OkHttpClient.Builder()
        .authenticator { _, response ->
          response.request.newBuilder().header("Authorization", "Bearer retry").build()
        }
        .addInterceptor(underTest)
        .build()

    val thrown =
      assertThrows(ProtocolException::class.java) {
        client.newCall(Request.Builder().url(server.url("/loop")).build()).execute()
      }

    assertThat(thrown).hasMessageThat().isEqualTo("Too many follow-up requests: 21")
    assertThat(server.requestCount).isEqualTo(21)
  }

  @Test
  fun testAuthenticator_oneShotRequestBody_doesNotRetryAndReturns401() {
    server.enqueue(MockResponse().setResponseCode(401).setBody("upload unauthorized"))

    val authenticateCalls = AtomicInteger()
    val oneShotBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
          sink.writeUtf8("one-shot-payload")
        }
      }
    val client =
      OkHttpClient.Builder()
        .authenticator { _, response ->
          authenticateCalls.incrementAndGet()
          response.request.newBuilder().header("Authorization", "Bearer tok").build()
        }
        .addInterceptor(underTest)
        .build()

    val request = Request.Builder().url(server.url("/upload")).post(oneShotBody).build()
    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(401)
      assertThat(response.body.string()).isEqualTo("upload unauthorized")
    }

    assertThat(authenticateCalls.get()).isEqualTo(1)
    assertThat(server.requestCount).isEqualTo(1)
    assertThat(server.takeRequest().body.readUtf8()).isEqualTo("one-shot-payload")
  }

  @Test
  fun testAuthenticator_repeatableRequestBody_resendsBodyWithCredentials() {
    server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("accepted"))

    val client =
      OkHttpClient.Builder()
        .authenticator { _, response ->
          response.request.newBuilder().header("Authorization", "Bearer tok").build()
        }
        .addInterceptor(underTest)
        .build()

    val request =
      Request.Builder()
        .url(server.url("/upload"))
        .post("repeatable-payload".toRequestBody(UTF_8_TEXT))
        .build()
    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("accepted")
    }

    val first = server.takeRequest()
    assertThat(first.method).isEqualTo("POST")
    assertThat(first.getHeader("Authorization")).isNull()
    assertThat(first.body.readUtf8()).isEqualTo("repeatable-payload")

    val second = server.takeRequest()
    assertThat(second.method).isEqualTo("POST")
    assertThat(second.getHeader("Authorization")).isEqualTo("Bearer tok")
    assertThat(second.body.readUtf8()).isEqualTo("repeatable-payload")
  }

  @Test
  fun testAuthenticator_combinedRedirectAnd401() {
    server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/protected"))
    server.enqueue(MockResponse().setResponseCode(401).setBody("need token"))
    server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/final"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("reached final"))

    val client =
      OkHttpClient.Builder()
        .authenticator { _, response ->
          response.request.newBuilder().header("Authorization", "Bearer tok").build()
        }
        .addInterceptor(underTest)
        .build()

    client.newCall(Request.Builder().url(server.url("/start")).build()).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("reached final")
      assertThat(response.request.url.encodedPath).isEqualTo("/final")

      val priorRedirect = checkNotNull(response.priorResponse)
      assertThat(priorRedirect.code).isEqualTo(302)
      assertThat(priorRedirect.request.url.encodedPath).isEqualTo("/protected")

      val priorAuth = checkNotNull(priorRedirect.priorResponse)
      assertThat(priorAuth.code).isEqualTo(401)
      assertThat(priorAuth.request.url.encodedPath).isEqualTo("/protected")
      assertThrows(IllegalStateException::class.java) { priorAuth.body.string() }

      val initialRedirect = checkNotNull(priorAuth.priorResponse)
      assertThat(initialRedirect.code).isEqualTo(302)
      assertThat(initialRedirect.request.url.encodedPath).isEqualTo("/start")
      assertThat(initialRedirect.priorResponse).isNull()
    }

    assertThat(server.takeRequest().path).isEqualTo("/start")
    val unauthenticatedProtected = server.takeRequest()
    assertThat(unauthenticatedProtected.path).isEqualTo("/protected")
    assertThat(unauthenticatedProtected.getHeader("Authorization")).isNull()
    val authenticatedProtected = server.takeRequest()
    assertThat(authenticatedProtected.path).isEqualTo("/protected")
    assertThat(authenticatedProtected.getHeader("Authorization")).isEqualTo("Bearer tok")
    val finalRequest = server.takeRequest()
    assertThat(finalRequest.path).isEqualTo("/final")
    assertThat(finalRequest.getHeader("Authorization")).isEqualTo("Bearer tok")
  }

  @Test
  fun testAuthenticator_cookiesSavedFrom401AndSentOnRetry() {
    server.enqueue(
      MockResponse()
        .setResponseCode(401)
        .addHeader("Set-Cookie", "auth_nonce=xyz; Path=/")
        .setBody("challenge")
    )
    server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))

    val storedCookies = mutableMapOf<String, Cookie>()
    val cookieJar =
      object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
          for (cookie in cookies) {
            storedCookies[cookie.name] = cookie
          }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> =
          storedCookies.values.filter { it.matches(url) }
      }

    val client =
      OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .authenticator { _, response ->
          response.request.newBuilder().header("Authorization", "Bearer tok").build()
        }
        .addInterceptor(underTest)
        .build()

    client.newCall(Request.Builder().url(server.url("/api")).build()).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("ok")
      assertThat(response.request.header("Cookie")).isNull()
      assertThat(checkNotNull(response.priorResponse).request.header("Cookie")).isNull()
    }

    val first = server.takeRequest()
    assertThat(first.getHeader("Cookie")).isNull()
    val retry = server.takeRequest()
    assertThat(retry.getHeader("Authorization")).isEqualTo("Bearer tok")
    assertThat(retry.getHeader("Cookie")).isEqualTo("auth_nonce=xyz")
  }

  @Test
  fun testAuthenticator_chainWithAuthenticatorOverride() {
    server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("authorized"))

    val client =
      OkHttpClient.Builder()
        .addInterceptor { chain ->
          chain
            .withAuthenticator { _, response ->
              response.request.newBuilder().header("Authorization", "Bearer per-call").build()
            }
            .proceed(chain.request())
        }
        .addInterceptor(underTest)
        .build()

    client.newCall(Request.Builder().url(server.url("/per-call")).build()).execute().use { response
      ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("authorized")
      if (transportMode.usesHttpEngine) {
        assertThat(response.networkResponse).isNull()
      } else {
        assertThat(response.networkResponse).isNotNull()
      }
    }

    val expectedUserAgent = if (transportMode.usesHttpEngine) "Cronet/.*" else "okhttp/.*"
    assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch(expectedUserAgent)
    val retried = server.takeRequest()
    assertThat(retried.getHeader("Authorization")).isEqualTo("Bearer per-call")
    assertThat(retried.getHeader("User-Agent")).containsMatch(expectedUserAgent)
  }

  @Test
  fun testAuthenticator_stray407Response_throwsIOExceptionWithoutCallingAuthenticator() {
    server.enqueue(
      MockResponse()
        .setResponseCode(407)
        .addHeader("Proxy-Authenticate", "Basic realm=\"proxy\"")
        .setBody("proxy required")
    )

    val authenticateCalls = AtomicInteger()
    val client =
      OkHttpClient.Builder()
        .authenticator { _, response ->
          authenticateCalls.incrementAndGet()
          response.request.newBuilder().header("Authorization", "Bearer should-not-run").build()
        }
        .addInterceptor(underTest)
        .build()

    val thrown =
      assertThrows(IOException::class.java) {
        client.newCall(Request.Builder().url(server.url("/proxy-challenge")).build()).execute()
      }

    assertThat(authenticateCalls.get()).isEqualTo(0)
    assertThat(server.requestCount).isEqualTo(1)
    if (transportMode.usesHttpEngine) {
      assertThat(thrown.cause?.message).contains("ERR_UNEXPECTED_PROXY_AUTH")
    } else {
      assertThat(thrown).isInstanceOf(ProtocolException::class.java)
    }
  }

  @Test
  fun testAuthenticator_callCanceledDuringAuthenticate_throwsCanceledWithoutSendingFollowUp() {
    server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))

    val callRef = AtomicReference<Call>()
    val client =
      OkHttpClient.Builder()
        .authenticator { _, response ->
          checkNotNull(callRef.get()).cancel()
          response.request.newBuilder().header("Authorization", "Bearer tok").build()
        }
        .addInterceptor(underTest)
        .build()

    val call = client.newCall(Request.Builder().url(server.url("/cancel-in-auth")).build())
    callRef.set(call)

    val thrown = assertThrows(IOException::class.java) { call.execute() }

    assertThat(thrown).hasMessageThat().isEqualTo("Canceled")
    assertThat(server.requestCount).isEqualTo(1)
  }

  @Test
  fun testErrorMapping_hostnameNotResolved_throwsUnknownHostException() {
    // Resolving a nonexistent hostname on hermetic Android emulators can take ~19s before netd
    // fails DNS, exceeding OkHttp's default 10s connectTimeout/readTimeout (which
    // PreHeaderEventPoller enforces on RESOLVING_HOST). Disable connect and read timeouts so this
    // verifies DNS error mapping rather than hitting a timeout.
    val client =
      OkHttpClient.Builder()
        .connectTimeout(0, MILLISECONDS)
        .readTimeout(0, MILLISECONDS)
        .addInterceptor(underTest)
        .build()
    val request = Request.Builder().url("http://nonexistent.invalid/").build()

    val thrown =
      assertThrows(UnknownHostException::class.java) { client.newCall(request).execute() }

    if (transportMode.usesHttpEngine) {
      HttpEngineErrorAssertions.assertHostnameNotResolvedCause(thrown)
    }
  }

  @Test
  fun testErrorMapping_connectionRefused_throwsConnectException() {
    val unusedPort = ServerSocket(0, 1, IPV4_LOOPBACK).use { it.localPort }
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().url("http://127.0.0.1:$unusedPort/").build()

    val thrown = assertThrows(ConnectException::class.java) { client.newCall(request).execute() }

    if (transportMode.usesHttpEngine) {
      HttpEngineErrorAssertions.assertConnectionRefusedCause(thrown)
    }
  }

  @Test
  fun testErrorMapping_connectionResetBeforeHeaders_throwsSocketException() {
    ServerSocket(0, 16, IPV4_LOOPBACK).use { serverSocket ->
      val serverThread =
        Thread {
            // Loop to handle any automatic connection retries with TCP RST as well.
            while (!serverSocket.isClosed) {
              try {
                serverSocket.accept().use { socket ->
                  socket.soTimeout = SECONDS.toMillis(5).toInt()
                  socket.setSoLinger(true, 0)
                  // Wait for the client to send the request before sending TCP RST.
                  socket.getInputStream().read()
                }
              } catch (_: IOException) {}
            }
          }
          .apply { start() }

      try {
        val client = OkHttpClient.Builder().addInterceptor(underTest).build()
        val request = Request.Builder().url("http://127.0.0.1:${serverSocket.localPort}/").build()

        val thrown = assertThrows(SocketException::class.java) { client.newCall(request).execute() }

        assertThat(thrown.javaClass).isEqualTo(SocketException::class.java)
        if (transportMode.usesHttpEngine) {
          HttpEngineErrorAssertions.assertConnectionResetCause(thrown)
        }
      } finally {
        serverSocket.close()
        serverThread.join(SECONDS.toMillis(5))
      }
    }
  }

  @Test
  fun testErrorMapping_connectionResetDuringResponseBody_throwsSocketException() {
    ServerSocket(0, 1, IPV4_LOOPBACK).use { serverSocket ->
      val headersReceived = CountDownLatch(1)
      val serverThread =
        Thread {
            try {
              serverSocket.accept().use { socket ->
                socket.soTimeout = SECONDS.toMillis(5).toInt()
                socket.setSoLinger(true, 0)
                val input = socket.getInputStream()
                val headerEnd = "\r\n\r\n"
                var matched = 0
                while (matched < headerEnd.length) {
                  val b = input.read()
                  if (b == -1) return@use
                  matched =
                    when (b) {
                      headerEnd[matched].code -> matched + 1
                      headerEnd[0].code -> 1
                      else -> 0
                    }
                }
                val output = socket.getOutputStream()
                output.write(
                  "HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\nhello".toByteArray(US_ASCII)
                )
                output.flush()
                headersReceived.await(5, SECONDS)
              }
            } catch (_: IOException) {} catch (_: InterruptedException) {}
          }
          .apply { start() }

      try {
        val client = OkHttpClient.Builder().addInterceptor(underTest).build()
        val request = Request.Builder().url("http://127.0.0.1:${serverSocket.localPort}/").build()

        client.newCall(request).execute().use { response ->
          assertThat(response.code).isEqualTo(200)
          headersReceived.countDown()
          val thrown = assertThrows(SocketException::class.java) { response.body.string() }
          assertThat(thrown.javaClass).isEqualTo(SocketException::class.java)
          if (transportMode.usesHttpEngine) {
            HttpEngineErrorAssertions.assertConnectionResetCause(thrown)
          }
        }
      } finally {
        headersReceived.countDown()
        serverSocket.close()
        serverThread.join(SECONDS.toMillis(5))
      }
    }
  }

  @Test
  fun testErrorMapping_addressUnreachable_throwsSocketException() {
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    // 240.0.0.0/4 is reserved (RFC 1112) and unroutable in the test environment.
    val request = Request.Builder().url("http://240.0.0.1:80/").build()

    val thrown = assertThrows(SocketException::class.java) { client.newCall(request).execute() }

    if (transportMode.usesHttpEngine) {
      assertThat(thrown).isInstanceOf(NoRouteToHostException::class.java)
      HttpEngineErrorAssertions.assertAddressUnreachableCause(thrown)
    }
  }

  @Test
  fun testErrorMapping_untrustedTlsCertificate_preservesNetworkExceptionCauseOnHttpEngine() {
    val untrustedCert =
      HeldCertificate.Builder()
        .commonName("localhost")
        .addSubjectAlternativeName("localhost")
        .build()
    val untrustedServerCerts =
      HandshakeCertificates.Builder().heldCertificate(untrustedCert).build()
    server.useHttps(untrustedServerCerts.sslSocketFactory(), tunnelProxy = false)
    server.enqueue(MockResponse().setBody("unreachable"))

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/tls-untrusted")).build()

    val thrown = assertThrows(IOException::class.java) { client.newCall(request).execute() }

    if (transportMode.usesHttpEngine) {
      assertThat(thrown.javaClass).isEqualTo(IOException::class.java)
      HttpEngineErrorAssertions.assertOtherErrorCause(thrown)
      assertThat(thrown).hasMessageThat().contains("ERR_CERT_AUTHORITY_INVALID")
    } else {
      assertThat(thrown).isInstanceOf(SSLHandshakeException::class.java)
    }
  }

  @Test
  fun testErrorMapping_malformedStatusLine_preservesNetworkExceptionCauseOnHttpEngine() {
    server.enqueue(MockResponse().setStatus("HTP/1.1 200 OK"))

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val request = Request.Builder().url(server.url("/malformed")).build()

    val thrown = assertThrows(IOException::class.java) { client.newCall(request).execute() }

    if (transportMode.usesHttpEngine) {
      assertThat(thrown.javaClass).isEqualTo(IOException::class.java)
      HttpEngineErrorAssertions.assertOtherErrorCause(thrown)
      assertThat(thrown).hasMessageThat().contains("ERR_INVALID_HTTP_RESPONSE")
    } else {
      assertThat(thrown).isInstanceOf(ProtocolException::class.java)
    }
  }

  // Isolated in an @RequiresExtension helper so HttpEngineInterceptorEndToEndTest does not load
  // android.net.http.NetworkException on pre-API 34 devices running in fallback mode.
  @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
  private object HttpEngineErrorAssertions {
    fun assertHostnameNotResolvedCause(thrown: IOException) =
      assertNetworkExceptionCause(thrown, NetworkException.ERROR_HOSTNAME_NOT_RESOLVED)

    fun assertConnectionRefusedCause(thrown: IOException) =
      assertNetworkExceptionCause(thrown, NetworkException.ERROR_CONNECTION_REFUSED)

    fun assertConnectionResetCause(thrown: IOException) =
      assertNetworkExceptionCause(thrown, NetworkException.ERROR_CONNECTION_RESET)

    fun assertAddressUnreachableCause(thrown: IOException) =
      assertNetworkExceptionCause(thrown, NetworkException.ERROR_ADDRESS_UNREACHABLE)

    fun assertOtherErrorCause(thrown: IOException) =
      assertNetworkExceptionCause(thrown, NetworkException.ERROR_OTHER)

    private fun assertNetworkExceptionCause(thrown: IOException, expectedErrorCode: Int) {
      val cause = thrown.cause
      assertThat(cause).isInstanceOf(NetworkException::class.java)
      val networkException = cause as NetworkException
      assertThat(networkException.errorCode).isEqualTo(expectedErrorCode)
      assertThat(thrown).hasMessageThat().isEqualTo(networkException.message)
      assertThat(thrown).hasMessageThat().doesNotContain(networkException.javaClass.name)
    }
  }

  @Test
  fun testBodylessResponses_withoutContentLength_reportZeroContentLength_http1() {
    assertBodylessResponsesWithoutContentLength(http2 = false)
  }

  @Test
  fun testBodylessResponses_withoutContentLength_reportZeroContentLength_http2() {
    enableProtocol(Protocol.HTTP_2)
    assertBodylessResponsesWithoutContentLength(http2 = true)
  }

  private fun assertBodylessResponsesWithoutContentLength(http2: Boolean) {
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val expectedProtocol = if (http2) Protocol.HTTP_2 else Protocol.HTTP_1_1

    // 204 and 304 without Content-Length (and with invalid Content-Length) report 0L.
    for (statusCode in listOf(204, 304)) {
      server.enqueue(MockResponse().setResponseCode(statusCode).clearHeaders())
      client
        .newCall(Request.Builder().url(server.url("/$statusCode-no-cl")).build())
        .execute()
        .use { response ->
          assertWithMessage("statusCode=%s", statusCode)
            .that(response.protocol)
            .isEqualTo(expectedProtocol)
          assertWithMessage("statusCode=%s", statusCode).that(response.code).isEqualTo(statusCode)
          assertWithMessage("statusCode=%s", statusCode)
            .that(response.header("Content-Length"))
            .isNull()
          assertWithMessage("statusCode=%s", statusCode)
            .that(response.body.contentLength())
            .isEqualTo(0L)
          assertWithMessage("statusCode=%s", statusCode).that(response.body.string()).isEmpty()
        }

      server.enqueue(
        MockResponse()
          .setResponseCode(statusCode)
          .clearHeaders()
          .addHeader("Content-Length", "invalid")
      )
      client
        .newCall(Request.Builder().url(server.url("/$statusCode-invalid-cl")).build())
        .execute()
        .use { response ->
          assertWithMessage("statusCode=%s", statusCode)
            .that(response.protocol)
            .isEqualTo(expectedProtocol)
          assertWithMessage("statusCode=%s", statusCode).that(response.code).isEqualTo(statusCode)
          assertWithMessage("statusCode=%s", statusCode)
            .that(response.body.contentLength())
            .isEqualTo(0L)
          assertWithMessage("statusCode=%s", statusCode).that(response.body.string()).isEmpty()
        }
    }

    // HEAD without Content-Length reports 0L.
    server.enqueue(MockResponse().setResponseCode(200).clearHeaders())
    client.newCall(Request.Builder().head().url(server.url("/head-no-cl")).build()).execute().use {
      response ->
      assertThat(response.protocol).isEqualTo(expectedProtocol)
      assertThat(response.code).isEqualTo(200)
      assertThat(response.header("Content-Length")).isNull()
      assertThat(response.body.contentLength()).isEqualTo(0L)
      assertThat(response.body.string()).isEmpty()
    }
  }

  @Test
  fun testBodylessResponses_withContentLength_matchOkHttpSemantics_http1() {
    assertBodylessResponsesWithContentLength(http2 = false)
  }

  @Test
  fun testBodylessResponses_withContentLength_matchOkHttpSemantics_http2() {
    enableProtocol(Protocol.HTTP_2)
    assertBodylessResponsesWithContentLength(http2 = true)
  }

  private fun assertBodylessResponsesWithContentLength(http2: Boolean) {
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    val expectedProtocol = if (http2) Protocol.HTTP_2 else Protocol.HTTP_1_1
    // On HTTP/1.1, closing the socket prevents reusing a desynced connection after bodyless
    // Content-Length > 0 responses and signals EOF for 205 without Content-Length. On HTTP/2,
    // streams terminate via END_STREAM on HEADERS, whereas DISCONNECT_AT_END triggers an
    // asynchronous GOAWAY/shutdown() that races with subsequent requests on the pooled connection.
    val socketPolicy = if (http2) SocketPolicy.KEEP_OPEN else SocketPolicy.DISCONNECT_AT_END

    // 204 and 205 with Content-Length: 0 succeed and report 0L.
    for (statusCode in listOf(204, 205)) {
      server.enqueue(
        MockResponse().setResponseCode(statusCode).clearHeaders().addHeader("Content-Length", "0")
      )
      client
        .newCall(Request.Builder().url(server.url("/$statusCode-cl-0")).build())
        .execute()
        .use { response ->
          assertWithMessage("statusCode=%s", statusCode)
            .that(response.protocol)
            .isEqualTo(expectedProtocol)
          assertWithMessage("statusCode=%s", statusCode).that(response.code).isEqualTo(statusCode)
          assertWithMessage("statusCode=%s", statusCode)
            .that(response.header("Content-Length"))
            .isEqualTo("0")
          assertWithMessage("statusCode=%s", statusCode)
            .that(response.body.contentLength())
            .isEqualTo(0L)
          assertWithMessage("statusCode=%s", statusCode).that(response.body.string()).isEmpty()
        }
    }

    // 204 and 205 with Content-Length > 0 throw ProtocolException.
    for (statusCode in listOf(204, 205)) {
      server.enqueue(
        MockResponse()
          .setResponseCode(statusCode)
          .clearHeaders()
          .addHeader("Content-Length", "100")
          .setSocketPolicy(socketPolicy)
      )
      val thrown =
        assertThrows(ProtocolException::class.java) {
          client.newCall(Request.Builder().url(server.url("/$statusCode-cl-100")).build()).execute()
        }
      assertWithMessage("statusCode=%s", statusCode)
        .that(thrown)
        .hasMessageThat()
        .isEqualTo("HTTP $statusCode had non-zero Content-Length: 100")
    }

    // 205 without Content-Length reports -1L (OkHttp frames 205 normally).
    server.enqueue(MockResponse().setResponseCode(205).clearHeaders().setSocketPolicy(socketPolicy))
    client.newCall(Request.Builder().url(server.url("/205-no-cl")).build()).execute().use { response
      ->
      assertThat(response.protocol).isEqualTo(expectedProtocol)
      assertThat(response.code).isEqualTo(205)
      assertThat(response.body.contentLength()).isEqualTo(-1L)
      assertThat(response.body.string()).isEmpty()
    }

    // 304 with Content-Length: 0 reports 0L.
    server.enqueue(
      MockResponse().setResponseCode(304).clearHeaders().addHeader("Content-Length", "0")
    )
    client.newCall(Request.Builder().url(server.url("/304-cl-0")).build()).execute().use { response
      ->
      assertThat(response.protocol).isEqualTo(expectedProtocol)
      assertThat(response.code).isEqualTo(304)
      assertThat(response.header("Content-Length")).isEqualTo("0")
      assertThat(response.body.contentLength()).isEqualTo(0L)
      assertThat(response.body.string()).isEmpty()
    }

    // 304 with Content-Length: 100 preserves contentLength() == 100L (matching OkHttp's
    // promisesBody() / reportedContentLength()). On HTTP/1.1, standard OkHttp attempts to read
    // 100 bytes from the socket, so only assert an empty body on HTTP/2 or HttpEngine.
    server.enqueue(
      MockResponse()
        .setResponseCode(304)
        .clearHeaders()
        .addHeader("Content-Length", "100")
        .setSocketPolicy(socketPolicy)
    )
    client.newCall(Request.Builder().url(server.url("/304-cl-100")).build()).execute().use {
      response ->
      assertThat(response.protocol).isEqualTo(expectedProtocol)
      assertThat(response.code).isEqualTo(304)
      assertThat(response.header("Content-Length")).isEqualTo("100")
      assertThat(response.body.contentLength()).isEqualTo(100L)
      if (http2 || transportMode.usesHttpEngine) {
        assertThat(response.body.string()).isEmpty()
      }
    }

    // HEAD with Content-Length: 100 always reports body.contentLength() == 0L (preserving the
    // Content-Length header and not throwing ProtocolException on 204/205).
    for (statusCode in listOf(200, 204, 205, 304)) {
      server.enqueue(
        MockResponse().setResponseCode(statusCode).clearHeaders().addHeader("Content-Length", "100")
      )
      client
        .newCall(Request.Builder().head().url(server.url("/head-$statusCode-cl-100")).build())
        .execute()
        .use { response ->
          assertWithMessage("statusCode=%s", statusCode)
            .that(response.protocol)
            .isEqualTo(expectedProtocol)
          assertWithMessage("statusCode=%s", statusCode).that(response.code).isEqualTo(statusCode)
          assertWithMessage("statusCode=%s", statusCode)
            .that(response.header("Content-Length"))
            .isEqualTo("100")
          assertWithMessage("statusCode=%s", statusCode)
            .that(response.body.contentLength())
            .isEqualTo(0L)
          assertWithMessage("statusCode=%s", statusCode).that(response.body.string()).isEmpty()
        }
    }
  }

  @Test
  fun testChunkedResponse_withConflictingContentLength_reportsUnknownContentLength_http1() {
    server.enqueue(
      MockResponse()
        .setResponseCode(200)
        .clearHeaders()
        .setChunkedBody("hello", 5)
        .addHeader("Content-Length", "100")
    )

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    client.newCall(Request.Builder().url(server.url("/chunked-with-cl")).build()).execute().use {
      response ->
      assertThat(response.protocol).isEqualTo(Protocol.HTTP_1_1)
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.contentLength()).isEqualTo(-1L)
      assertThat(response.body.string()).isEqualTo("hello")
    }
  }

  @Test
  fun testZeroLengthBody_invokesWriteToOnCallerThread_nullAndNonNullContentType() {
    server.enqueue(MockResponse().setResponseCode(200).setBody("null-ct-ok"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("nonnull-ct-ok"))

    val callerThread = Thread.currentThread()
    val client =
      OkHttpClient.Builder().writeTimeout(4321, MILLISECONDS).addInterceptor(underTest).build()

    // 1. Null Content-Type, writeTo() does not close sink.
    val writeThreads1 = mutableListOf<Thread>()
    var capturedSink1: BufferedSink? = null
    var observedTimeoutNanos = -1L
    val nullCtBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          writeThreads1.add(Thread.currentThread())
          capturedSink1 = sink
          observedTimeoutNanos = sink.timeout().timeoutNanos()
          assertThat(sink.isOpen).isTrue()
        }
      }
    client
      .newCall(Request.Builder().url(server.url("/zero-null-ct")).post(nullCtBody).build())
      .execute()
      .use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("null-ct-ok")
      }
    assertThat(writeThreads1).containsExactly(callerThread)
    assertThat(capturedSink1!!.isOpen).isFalse()
    assertThat(observedTimeoutNanos).isEqualTo(MILLISECONDS.toNanos(4321))
    val recorded1 = server.takeRequest()
    assertThat(recorded1.method).isEqualTo("POST")
    assertThat(recorded1.bodySize).isEqualTo(0L)
    assertThat(recorded1.getHeader("Content-Length")).isEqualTo("0")
    assertThat(recorded1.getHeader("Content-Type")).isNull()

    // 2. Non-null Content-Type, writeTo() explicitly closes sink.
    val writeThreads2 = mutableListOf<Thread>()
    val nonNullCtBody =
      object : RequestBody() {
        override fun contentType(): MediaType = UTF_8_TEXT

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          writeThreads2.add(Thread.currentThread())
          sink.close()
        }
      }
    client
      .newCall(Request.Builder().url(server.url("/zero-with-ct")).post(nonNullCtBody).build())
      .execute()
      .use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("nonnull-ct-ok")
      }
    assertThat(writeThreads2).containsExactly(callerThread)
    val recorded2 = server.takeRequest()
    assertThat(recorded2.method).isEqualTo("POST")
    assertThat(recorded2.bodySize).isEqualTo(0L)
    assertThat(recorded2.getHeader("Content-Length")).isEqualTo("0")
    assertThat(recorded2.getHeader("Content-Type")).isEqualTo("text/plain; charset=UTF-8")
  }

  @Test
  fun testZeroLengthBody_invokesWriteTo_http2() {
    enableProtocol(Protocol.HTTP_2)
    server.enqueue(MockResponse().setResponseCode(200).setBody("h2-ok"))

    val writeCount = AtomicInteger()
    val zeroBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          writeCount.incrementAndGet()
        }
      }

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    client
      .newCall(Request.Builder().url(server.url("/zero-h2")).post(zeroBody).build())
      .execute()
      .use { response ->
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_2)
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("h2-ok")
      }

    assertThat(writeCount.get()).isEqualTo(1)
    val recorded = server.takeRequest()
    assertThat(recorded.method).isEqualTo("POST")
    assertThat(recorded.bodySize).isEqualTo(0L)
    assertThat(recorded.getHeader("Content-Length")).isEqualTo("0")
    assertThat(recorded.getHeader("Content-Type")).isNull()
  }

  @Test
  fun testZeroLengthBody_invokesWriteToAcrossMethods() {
    val methods = listOf("POST", "PUT", "DELETE", "PATCH", "CUSTOM")
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()

    for (method in methods) {
      server.enqueue(MockResponse().setResponseCode(200).setBody("ok-$method"))
      val writeCount = AtomicInteger()
      val body =
        object : RequestBody() {
          override fun contentType(): MediaType? = null

          override fun contentLength(): Long = 0L

          override fun writeTo(sink: BufferedSink) {
            writeCount.incrementAndGet()
          }
        }
      val request =
        Request.Builder().url(server.url("/method/$method")).method(method, body).build()
      client.newCall(request).execute().use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("ok-$method")
      }
      assertThat(writeCount.get()).isEqualTo(1)
      val recorded = server.takeRequest()
      assertThat(recorded.method).isEqualTo(method)
      assertThat(recorded.bodySize).isEqualTo(0L)
      assertThat(recorded.getHeader("Content-Length")).isEqualTo("0")
      assertThat(recorded.getHeader("Content-Type")).isNull()
    }
  }

  @Test
  fun testZeroLengthBody_writeToWritesMoreThanZeroBytes_throwsProtocolException() {
    // On standard OkHttp, RealBufferedSink.close() after write() throws ProtocolException still
    // closes KnownLengthSink, flushing the already-buffered headers for the small-overflow case;
    // enqueue a response so MockWebServer does not block until teardown on that mode.
    server.enqueue(MockResponse().setResponseCode(200).setBody("unexpected"))
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()

    // 1. Small buffered write without flush/close.
    val smallOverflowBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.writeUtf8("x")
        }
      }
    val smallEx =
      assertThrows(ProtocolException::class.java) {
        client
          .newCall(
            Request.Builder().url(server.url("/small-overflow")).post(smallOverflowBody).build()
          )
          .execute()
      }
    assertThat(smallEx).hasMessageThat().contains("expected 0 bytes")

    // 2. Large write (> 8 KiB) triggering immediate flush during write().
    val largeOverflowBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          sink.write(ByteArray(16 * 1024))
        }
      }
    val largeEx =
      assertThrows(ProtocolException::class.java) {
        client
          .newCall(
            Request.Builder().url(server.url("/large-overflow")).post(largeOverflowBody).build()
          )
          .execute()
      }
    assertThat(largeEx).hasMessageThat().contains("expected 0 bytes")
    if (transportMode.usesHttpEngine) {
      assertThat(server.requestCount).isEqualTo(0)
    }
  }

  @Test
  fun testZeroLengthBody_writeToThrowsException_propagatesWithoutSendingRequest() {
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()

    val expectedIo = FileNotFoundException("zero-length io failure")
    val ioThrowingBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          throw expectedIo
        }
      }
    val thrownIo =
      assertThrows(FileNotFoundException::class.java) {
        client
          .newCall(Request.Builder().url(server.url("/io-error")).post(ioThrowingBody).build())
          .execute()
      }
    assertThat(thrownIo).isSameInstanceAs(expectedIo)

    val runtimeThrowingBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          throw IllegalStateException("zero-length runtime boom")
        }
      }
    val thrownRuntime =
      assertThrows(IllegalStateException::class.java) {
        client
          .newCall(
            Request.Builder().url(server.url("/runtime-error")).post(runtimeThrowingBody).build()
          )
          .execute()
      }
    assertThat(thrownRuntime).hasMessageThat().isEqualTo("zero-length runtime boom")
    assertThat(server.requestCount).isEqualTo(0)
  }

  @Test
  fun testZeroLengthBody_redirect307_repeatableInvokesWriteToPerHop_oneShotDoesNotFollow() {
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()

    // 1. Repeatable zero-length body: writeTo() is invoked on each hop.
    server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", "/b"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("reached-b"))
    val repeatableWrites = AtomicInteger()
    val repeatableBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          repeatableWrites.incrementAndGet()
        }
      }
    client
      .newCall(Request.Builder().url(server.url("/a")).post(repeatableBody).build())
      .execute()
      .use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("reached-b")
      }
    assertThat(repeatableWrites.get()).isEqualTo(2)
    val hop1 = server.takeRequest()
    assertThat(hop1.method).isEqualTo("POST")
    assertThat(hop1.path).isEqualTo("/a")
    assertThat(hop1.getHeader("Content-Length")).isEqualTo("0")
    val hop2 = server.takeRequest()
    assertThat(hop2.method).isEqualTo("POST")
    assertThat(hop2.path).isEqualTo("/b")
    assertThat(hop2.getHeader("Content-Length")).isEqualTo("0")

    // 2. Zero-length body that becomes one-shot once consumed by writeTo(): does not follow 307.
    server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", "/never"))
    val consumed = AtomicBoolean(false)
    val oneShotWrites = AtomicInteger()
    val dynamicOneShotBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun isOneShot(): Boolean = consumed.get()

        override fun writeTo(sink: BufferedSink) {
          oneShotWrites.incrementAndGet()
          consumed.set(true)
        }
      }
    client
      .newCall(Request.Builder().url(server.url("/once")).post(dynamicOneShotBody).build())
      .execute()
      .use { response -> assertThat(response.code).isEqualTo(307) }
    assertThat(oneShotWrites.get()).isEqualTo(1)
    assertThat(server.takeRequest().path).isEqualTo("/once")
    assertThat(server.requestCount).isEqualTo(3)
  }

  @Test
  fun testZeroLengthBody_redirect302_oneShotFollowsAsGetWithoutSecondWriteTo() {
    server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/target"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("redirected-get"))

    val writeCount = AtomicInteger()
    val oneShotBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
          writeCount.incrementAndGet()
        }
      }

    val client = OkHttpClient.Builder().addInterceptor(underTest).build()
    client
      .newCall(Request.Builder().url(server.url("/start")).post(oneShotBody).build())
      .execute()
      .use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("redirected-get")
      }

    assertThat(writeCount.get()).isEqualTo(1)
    val postReq = server.takeRequest()
    assertThat(postReq.method).isEqualTo("POST")
    assertThat(postReq.getHeader("Content-Length")).isEqualTo("0")
    val getReq = server.takeRequest()
    assertThat(getReq.method).isEqualTo("GET")
    assertThat(getReq.getHeader("Content-Length")).isNull()
  }

  @Test
  fun testZeroLengthBody_authenticator401_repeatableResends_oneShotDoesNotRetry() {
    val client =
      OkHttpClient.Builder()
        .authenticator { _, response ->
          response.request.newBuilder().header("Authorization", "Bearer tok").build()
        }
        .addInterceptor(underTest)
        .build()

    // 1. Repeatable zero-length body: retried with credentials and writeTo() invoked twice.
    server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("accepted"))
    val repeatableWrites = AtomicInteger()
    val repeatableBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          repeatableWrites.incrementAndGet()
        }
      }
    client
      .newCall(Request.Builder().url(server.url("/auth-repeat")).post(repeatableBody).build())
      .execute()
      .use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("accepted")
      }
    assertThat(repeatableWrites.get()).isEqualTo(2)
    assertThat(server.takeRequest().getHeader("Authorization")).isNull()
    assertThat(server.takeRequest().getHeader("Authorization")).isEqualTo("Bearer tok")

    // 2. Zero-length body that becomes one-shot once consumed by writeTo(): returns 401.
    server.enqueue(MockResponse().setResponseCode(401).setBody("one-shot-unauthorized"))
    val consumed = AtomicBoolean(false)
    val oneShotWrites = AtomicInteger()
    val dynamicOneShotBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun isOneShot(): Boolean = consumed.get()

        override fun writeTo(sink: BufferedSink) {
          oneShotWrites.incrementAndGet()
          consumed.set(true)
        }
      }
    client
      .newCall(Request.Builder().url(server.url("/auth-oneshot")).post(dynamicOneShotBody).build())
      .execute()
      .use { response ->
        assertThat(response.code).isEqualTo(401)
        assertThat(response.body.string()).isEqualTo("one-shot-unauthorized")
      }
    assertThat(oneShotWrites.get()).isEqualTo(1)
    assertThat(server.takeRequest().path).isEqualTo("/auth-oneshot")
    assertThat(server.requestCount).isEqualTo(3)
  }

  @Test
  fun testZeroLengthBody_canceledBeforeAndDuringWriteTo_throwsIOException() {
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()

    // 1. Canceled before execute(): writeTo() is not invoked.
    val preCanceledWrites = AtomicInteger()
    val preCanceledBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          preCanceledWrites.incrementAndGet()
        }
      }
    val preCanceledCall =
      client.newCall(Request.Builder().url(server.url("/pre-cancel")).post(preCanceledBody).build())
    preCanceledCall.cancel()
    val preCancelEx = assertThrows(IOException::class.java) { preCanceledCall.execute() }
    assertThat(preCancelEx).hasMessageThat().isEqualTo("Canceled")
    assertThat(preCanceledWrites.get()).isEqualTo(0)

    // 2. Canceled during writeTo().
    val duringCancelWrites = AtomicInteger()
    val callRef = AtomicReference<Call>()
    val cancelInWriteBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          duringCancelWrites.incrementAndGet()
          checkNotNull(callRef.get()).cancel()
        }
      }
    val duringCancelCall =
      client.newCall(
        Request.Builder().url(server.url("/cancel-in-write")).post(cancelInWriteBody).build()
      )
    callRef.set(duringCancelCall)
    val duringCancelEx = assertThrows(IOException::class.java) { duringCancelCall.execute() }
    assertThat(duringCancelWrites.get()).isEqualTo(1)
    if (transportMode.usesHttpEngine) {
      assertThat(duringCancelEx).hasMessageThat().isEqualTo("Canceled")
      assertThat(server.requestCount).isEqualTo(0)
    }
  }

  @Test
  @RequiresHttpEngine("Standard OkHttp blocking socket I/O is not reliably interruptible")
  fun testZeroLengthBody_threadInterrupted_throwsInterruptedIOException() {
    val client = OkHttpClient.Builder().addInterceptor(underTest).build()

    // 1. Already interrupted before execute(): throws InterruptedIOException without invoking
    //    writeTo() or sending.
    val preInterruptWrites = AtomicInteger()
    val preInterruptBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          preInterruptWrites.incrementAndGet()
        }
      }
    try {
      Thread.currentThread().interrupt()
      assertThrows(InterruptedIOException::class.java) {
        client
          .newCall(
            Request.Builder().url(server.url("/pre-interrupt")).post(preInterruptBody).build()
          )
          .execute()
      }
      assertThat(Thread.interrupted()).isTrue()
      assertThat(preInterruptWrites.get()).isEqualTo(0)
    } finally {
      Thread.interrupted()
    }

    // 2. Interrupted inside writeTo(): throws InterruptedIOException without sending request.
    val interruptInWriteBody =
      object : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = 0L

        override fun writeTo(sink: BufferedSink) {
          Thread.currentThread().interrupt()
        }
      }
    try {
      assertThrows(InterruptedIOException::class.java) {
        client
          .newCall(
            Request.Builder()
              .url(server.url("/interrupt-in-write"))
              .post(interruptInWriteBody)
              .build()
          )
          .execute()
      }
      assertThat(Thread.interrupted()).isTrue()
    } finally {
      Thread.interrupted()
    }
    assertThat(server.requestCount).isEqualTo(0)
  }

  private fun createLocalhostHandshakeCertificates(): HandshakeCertificates {
    val context = InstrumentationRegistry.getInstrumentation().context
    val certificate =
      context.resources.openRawResource(R.raw.localhost_cert).use { certIs ->
        CertificateFactory.getInstance("X.509").generateCertificate(certIs) as X509Certificate
      }
    val privateKey =
      context.resources.openRawResource(R.raw.localhost_key).use { keyIs ->
        val keySpec = PKCS8EncodedKeySpec(keyIs.readBytes())
        KeyFactory.getInstance("RSA").generatePrivate(keySpec)
      }
    val heldCertificate = HeldCertificate(KeyPair(certificate.publicKey, privateKey), certificate)
    return HandshakeCertificates.Builder().heldCertificate(heldCertificate).build()
  }

  private fun enableProtocol(protocol: Protocol) {
    server.useHttps(createLocalhostHandshakeCertificates().sslSocketFactory(), false)
    server.protocols = listOf(protocol, Protocol.HTTP_1_1)
  }

  /**
   * Minimal single-connection, single-threaded HTTP/2 server for
   * [testEarlyResponseInMiddleOfUploadRead_responseCanStillBeRead].
   *
   * Unlike [MockWebServer], which dispatches each HTTP/2 stream on its own thread and provides no
   * hook after `RST_STREAM(NO_ERROR)` is flushed, this server handles frames sequentially on one
   * thread so `/upload`'s `413` headers, body, and `RST_STREAM(NO_ERROR)` are guaranteed to be
   * flushed onto the wire strictly before `/barrier`'s `200` headers are written.
   */
  private class SingleThreadHttp2EarlyResponseServer(
    handshakeCertificates: HandshakeCertificates,
    private val writeToEntered: CountDownLatch,
  ) : Closeable {
    private val serverSocket: SSLServerSocket =
      (handshakeCertificates
          .sslContext()
          .serverSocketFactory
          .createServerSocket(0, 50, InetAddress.getByName("localhost")) as SSLServerSocket)
        .also { socket ->
          if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            error("HTTP/2 ALPN requires API 29+")
          }
          socket.sslParameters = socket.sslParameters.apply { applicationProtocols = arrayOf("h2") }
        }

    private val acceptedSocket = AtomicReference<SSLSocket?>()
    private val closing = AtomicBoolean(false)
    private val serverError = AtomicReference<Throwable?>()
    private val thread = Thread(::serve, "SingleThreadHttp2EarlyResponseServer").apply { start() }

    val port: Int
      get() = serverSocket.localPort

    fun url(path: String): String = "https://localhost:$port$path"

    override fun close() {
      closing.set(true)
      try {
        acceptedSocket.get()?.close()
      } catch (_: IOException) {}
      try {
        serverSocket.close()
      } catch (_: IOException) {}
      thread.interrupt()
      thread.join(SECONDS.toMillis(5))
      check(!thread.isAlive) { "HTTP/2 test server thread did not terminate" }
      serverError.get()?.let { throw AssertionError("HTTP/2 test server failed", it) }
    }

    private fun serve() {
      try {
        val rawSocket = serverSocket.accept() as SSLSocket
        acceptedSocket.set(rawSocket)
        if (closing.get()) {
          rawSocket.close()
          return
        }
        rawSocket.use { socket ->
          if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            error("HTTP/2 ALPN requires API 29+")
          }
          socket.sslParameters = socket.sslParameters.apply { applicationProtocols = arrayOf("h2") }
          socket.startHandshake()
          check(socket.applicationProtocol == "h2") {
            "Expected ALPN protocol h2, got ${socket.applicationProtocol}"
          }

          val input = DataInputStream(BufferedInputStream(socket.inputStream))
          val output = DataOutputStream(BufferedOutputStream(socket.outputStream))

          val preface = ByteArray(HTTP2_CLIENT_PREFACE.size)
          input.readFully(preface)
          check(preface.contentEquals(HTTP2_CLIENT_PREFACE)) { "Invalid HTTP/2 client preface" }

          // Server connection preface: empty SETTINGS frame.
          writeFrame(output, HTTP2_TYPE_SETTINGS, flags = 0, streamId = 0, payload = ByteArray(0))
          output.flush()

          var uploadStreamId = 0
          val header = ByteArray(HTTP2_FRAME_HEADER_SIZE)
          while (!closing.get()) {
            val firstByte = input.read()
            if (firstByte == -1) break
            header[0] = firstByte.toByte()
            input.readFully(header, 1, HTTP2_FRAME_HEADER_SIZE - 1)

            val length =
              ((header[0].toInt() and 0xff) shl 16) or
                ((header[1].toInt() and 0xff) shl 8) or
                (header[2].toInt() and 0xff)
            val type = header[3].toInt() and 0xff
            val flags = header[4].toInt() and 0xff
            val streamId =
              ((header[5].toInt() and 0x7f) shl 24) or
                ((header[6].toInt() and 0xff) shl 16) or
                ((header[7].toInt() and 0xff) shl 8) or
                (header[8].toInt() and 0xff)
            val payload = ByteArray(length)
            input.readFully(payload)

            when (type) {
              HTTP2_TYPE_SETTINGS ->
                if ((flags and HTTP2_FLAG_ACK) == 0) {
                  writeFrame(
                    output,
                    HTTP2_TYPE_SETTINGS,
                    HTTP2_FLAG_ACK,
                    streamId = 0,
                    payload = ByteArray(0),
                  )
                  output.flush()
                }
              HTTP2_TYPE_PING ->
                if ((flags and HTTP2_FLAG_ACK) == 0) {
                  writeFrame(
                    output,
                    HTTP2_TYPE_PING,
                    HTTP2_FLAG_ACK,
                    streamId = 0,
                    payload = payload,
                  )
                  output.flush()
                }
              HTTP2_TYPE_GOAWAY -> break
              HTTP2_TYPE_HEADERS,
              HTTP2_TYPE_CONTINUATION ->
                if ((flags and HTTP2_FLAG_END_HEADERS) != 0) {
                  if (uploadStreamId == 0) {
                    uploadStreamId = streamId
                    check(writeToEntered.await(5, SECONDS)) { "Timed out waiting for writeTo()" }
                    writeFrame(
                      output,
                      HTTP2_TYPE_HEADERS,
                      HTTP2_FLAG_END_HEADERS,
                      streamId = uploadStreamId,
                      payload = HPACK_STATUS_413,
                    )
                    writeFrame(
                      output,
                      HTTP2_TYPE_DATA,
                      HTTP2_FLAG_END_STREAM,
                      streamId = uploadStreamId,
                      payload = EARLY_RESPONSE_BODY,
                    )
                    writeFrame(
                      output,
                      HTTP2_TYPE_RST_STREAM,
                      flags = 0,
                      streamId = uploadStreamId,
                      payload = HTTP2_RST_NO_ERROR,
                    )
                    output.flush()
                  } else {
                    writeFrame(
                      output,
                      HTTP2_TYPE_HEADERS,
                      HTTP2_FLAG_END_HEADERS or HTTP2_FLAG_END_STREAM,
                      streamId = streamId,
                      payload = HPACK_STATUS_200,
                    )
                    output.flush()
                  }
                }
            }
          }
        }
      } catch (t: Throwable) {
        if (!closing.get()) {
          serverError.compareAndSet(null, t)
        }
      }
    }

    private fun writeFrame(
      output: DataOutputStream,
      type: Int,
      flags: Int,
      streamId: Int,
      payload: ByteArray,
    ) {
      val length = payload.size
      output.write((length ushr 16) and 0xff)
      output.write((length ushr 8) and 0xff)
      output.write(length and 0xff)
      output.write(type and 0xff)
      output.write(flags and 0xff)
      output.writeInt(streamId and 0x7fffffff)
      output.write(payload)
    }
  }

  companion object {
    @Parameters(name = "{0}")
    @JvmStatic
    fun parameters(): List<TransportMode> = TransportMode.forCurrentDevice()

    private val IPV4_LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val UTF_8_TEXT = "text/plain; charset=UTF-8".toMediaType()
    private val HTTP2_CLIENT_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(US_ASCII)
    private const val HTTP2_FRAME_HEADER_SIZE = 9
    private const val HTTP2_TYPE_DATA = 0x00
    private const val HTTP2_TYPE_HEADERS = 0x01
    private const val HTTP2_TYPE_RST_STREAM = 0x03
    private const val HTTP2_TYPE_SETTINGS = 0x04
    private const val HTTP2_TYPE_PING = 0x06
    private const val HTTP2_TYPE_GOAWAY = 0x07
    private const val HTTP2_TYPE_CONTINUATION = 0x09
    private const val HTTP2_FLAG_END_STREAM = 0x01
    private const val HTTP2_FLAG_ACK = 0x01
    private const val HTTP2_FLAG_END_HEADERS = 0x04
    private val HTTP2_RST_NO_ERROR = byteArrayOf(0, 0, 0, 0)
    // RFC 7541 §6.1: indexed header field, static table index 8 (`:status: 200`).
    private val HPACK_STATUS_200 = byteArrayOf(0x88.toByte())
    // RFC 7541 §6.2.2: literal without indexing, static name index 8 (`:status`), value "413".
    private val HPACK_STATUS_413 =
      byteArrayOf(0x08, 0x03, '4'.code.toByte(), '1'.code.toByte(), '3'.code.toByte())
    private val EARLY_RESPONSE_BODY = "Payload too large".toByteArray(UTF_8)

    // 2 MiB
    private val BODY_CONTENT =
      "*Long body part, 32 bytes each* ".repeat(2048 * 1024 / 32).toByteArray(UTF_8)

    private val ECHO_RESPONSE_DISPATCHER: Dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          val mockResponse =
            MockResponse()
              .setResponseCode(200)
              .addHeader("x-request-url", request.requestUrl.toString())
              .addHeader("x-request-http-method", checkNotNull(request.method))
              .setBody(request.body)

          for (i in 0 until request.headers.size) {
            mockResponse.addHeader("x-request-" + request.headers.name(i), request.headers.value(i))
          }
          return mockResponse
        }
      }

    private fun assertEchoRequest(
      request: Request,
      expectedBody: ByteArray,
      interceptorUnderTest: HttpEngineInterceptor,
    ) {
      val client = OkHttpClient.Builder().addInterceptor(interceptorUnderTest).build()
      client.newCall(request).execute().use { response ->
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_1_1)
        assertThat(response.code).isEqualTo(200)

        for (requestHeaderName in request.headers.names()) {
          assertThat(response.headers("x-request-$requestHeaderName"))
            .isEqualTo(request.headers(requestHeaderName))
        }
        assertThat(response.headers("x-request-http-method")).containsExactly(request.method)
        assertThat(response.headers("x-request-url")).containsExactly(request.url.toString())

        assertThat(response.body.bytes()).isEqualTo(expectedBody)
      }
    }

    private fun withBodyDelay(delegate: Dispatcher, delay: Long, timeUnit: TimeUnit): Dispatcher {
      return object : Dispatcher() {
        @Throws(InterruptedException::class)
        override fun dispatch(request: RecordedRequest): MockResponse {
          return delegate.dispatch(request).setBodyDelay(delay, timeUnit)
        }
      }
    }
  }
}
