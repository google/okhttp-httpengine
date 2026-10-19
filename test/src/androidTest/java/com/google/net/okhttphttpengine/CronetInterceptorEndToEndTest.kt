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

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.google.net.cronet.testing.CronetEngineTestAppRule
import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CronetInterceptorEndToEndTest {

  @get:Rule val server = MockWebServer()
  @get:Rule val engineRule = CronetEngineTestAppRule()

  private lateinit var underTest: CronetInterceptor

  @Before
  fun setUp() {
    underTest = CronetInterceptor.newBuilder(engineRule.engine).build()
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
      assertThat(response.protocol).isEqualTo(Protocol.HTTP_1_0)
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
      assertThat(response.protocol).isEqualTo(Protocol.HTTP_1_0)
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

  companion object {
    private val UTF_8_TEXT = "text/plain; charset=UTF-8".toMediaType()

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
      interceptorUnderTest: CronetInterceptor,
    ) {
      val client = OkHttpClient.Builder().addInterceptor(interceptorUnderTest).build()
      client.newCall(request).execute().use { response ->
        assertThat(response.protocol).isEqualTo(Protocol.HTTP_1_0)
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
