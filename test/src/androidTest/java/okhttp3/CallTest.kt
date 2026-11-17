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

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.base.Throwables
import com.google.common.collect.Range
import com.google.common.io.ByteStreams
import com.google.common.truth.Truth.assertThat
import com.google.net.okhttphttpengine.R
import java.io.FileNotFoundException
import java.io.IOException
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpCookie
import java.net.HttpURLConnection
import java.security.KeyFactory
import java.security.KeyPair
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Arrays
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.math.min
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect.Stall
import okhttp3.Headers.Companion.headersOf
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.java.net.cookiejar.JavaNetCookieJar
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.BufferedSink
import okio.ByteString
import okio.DeflaterSink
import okio.GzipSink
import okio.Sink
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.rules.Timeout

abstract class CallTest {
  @get:Rule val timeout: TestRule = Timeout.seconds(30)

  @JvmField val server = MockWebServer()
  @JvmField val server2 = MockWebServer()

  private val callback = RecordingCallback()

  @JvmField protected var underTest: OkHttpClient? = null

  private var client: OkHttpClient
    get() = underTest!!
    set(value) {
      underTest = value
    }

  @Before
  fun setUp() {
    server.start()
    server2.start()
    underTest = createUnderTest()
  }

  @After
  fun tearDown() {
    server.close()
    server2.close()
  }

  protected abstract fun createUnderTest(): OkHttpClient

  protected abstract fun createUnderTestWithReadTimeout(timeoutMillis: Int): OkHttpClient

  protected abstract fun createUnderTestWithCallTimeout(timeoutMillis: Int): OkHttpClient

  @Test
  fun get() {
    server.enqueue(
      MockResponse.Builder()
        .body("abc")
        .clearHeaders()
        .addHeader("content-type: text/plain")
        .addHeader("content-length", "3")
        .build()
    )
    val recordedResponse = executeSynchronously("/", "User-Agent", "SyncApiTest")
    recordedResponse
      .assertCode(200)
      .assertSuccessful()
      .assertHeaders(
        Headers.Builder().add("content-type", "text/plain").add("content-length", "3").build()
      )
      .assertBody("abc")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("GET")
    assertThat(recordedRequest.headers["User-Agent"]).isEqualTo("SyncApiTest")
    assertThat(recordedRequest.body).isNull()
    assertThat(recordedRequest.headers["Content-Length"]).isNull()
  }

  @Test
  fun buildRequestUsingHttpUrl() {
    server.enqueue(MockResponse())
    executeSynchronously("/").assertSuccessful()
  }

  @Test
  fun invalidScheme() {
    val requestBuilder = Request.Builder()
    assertFailsWith<IllegalArgumentException> { requestBuilder.url("ftp://hostname/path") }
      .also { expected ->
        assertThat(expected.message)
          .isEqualTo("Expected URL scheme 'http' or 'https' but was 'ftp'")
      }
  }

  @Test
  fun invalidPort() {
    val requestBuilder = Request.Builder()
    assertFailsWith<IllegalArgumentException> { requestBuilder.url("http://localhost:65536/") }
      .also { expected -> assertThat(expected.message).isEqualTo("Invalid URL port: \"65536\"") }
  }

  @Test
  fun getReturns500() {
    server.enqueue(MockResponse(code = 500))
    executeSynchronously("/").assertCode(500).assertNotSuccessful()
  }

  @Test
  fun get_HTTP_2() {
    enableProtocol(Protocol.HTTP_2)
    get()
  }

  @Test
  fun get_HTTPS() {
    enableTls()
    get()
  }

  @Test
  fun getWithRequestBody() {
    server.enqueue(MockResponse())
    assertFailsWith<IllegalArgumentException> {
      Request.Builder().method("GET", "abc".toRequestBody("text/plain".toMediaType()))
    }
  }

  @Test
  fun head() {
    server.enqueue(MockResponse(headers = headersOf("Content-Type", "text/plain")))
    val request =
      Request.Builder().url(server.url("/")).head().header("User-Agent", "SyncApiTest").build()
    executeSynchronously(request).assertCode(200).assertHeader("Content-Type", "text/plain")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("HEAD")
    assertThat(recordedRequest.headers["User-Agent"]).isEqualTo("SyncApiTest")
    assertThat(recordedRequest.body).isNull()
    assertThat(recordedRequest.headers["Content-Length"]).isNull()
  }

  @Test
  fun headResponseContentLengthIsIgnored() {
    server.enqueue(MockResponse.Builder().clearHeaders().addHeader("Content-Length", "100").build())
    server.enqueue(MockResponse(body = "abc"))
    val headRequest = Request.Builder().url(server.url("/")).head().build()
    val response = client.newCall(headRequest).execute()
    assertThat(response.code).isEqualTo(200)
    assertArrayEquals(ByteArray(0), response.body.bytes())
    val getRequest = Request(server.url("/"))
    executeSynchronously(getRequest).assertCode(200).assertBody("abc")
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(0)
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(1)
  }

  @Test
  fun headResponseContentEncodingIsIgnored() {
    server.enqueue(
      MockResponse.Builder().clearHeaders().addHeader("Content-Encoding", "chunked").build()
    )
    server.enqueue(MockResponse(body = "abc"))
    val headRequest = Request.Builder().url(server.url("/")).head().build()
    executeSynchronously(headRequest)
      .assertCode(200)
      .assertHeader("Content-Encoding", "chunked")
      .assertBody("")
    val getRequest = Request(server.url("/"))
    executeSynchronously(getRequest).assertCode(200).assertBody("abc")
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(0)
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(1)
  }

  @Test
  fun head_HTTPS() {
    enableTls()
    head()
  }

  @Test
  fun head_HTTP_2() {
    enableProtocol(Protocol.HTTP_2)
    head()
  }

  @Test
  fun post() {
    server.enqueue(MockResponse(body = "abc"))
    val request =
      Request(url = server.url("/"), body = "def".toRequestBody("text/plain".toMediaType()))
    executeSynchronously(request).assertCode(200).assertBody("abc")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("POST")
    assertThat(recordedRequest.body?.utf8()).isEqualTo("def")
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("3")
    assertThat(recordedRequest.headers["Content-Type"]).isEqualTo("text/plain; charset=utf-8")
  }

  @Test
  fun post_HTTPS() {
    enableTls()
    post()
  }

  @Test
  fun post_HTTP_2() {
    enableProtocol(Protocol.HTTP_2)
    post()
  }

  @Test
  fun postZeroLength() {
    server.enqueue(MockResponse(body = "abc"))
    val request =
      Request.Builder()
        .url(server.url("/"))
        .method("POST", ByteArray(0).toRequestBody(null))
        .build()
    executeSynchronously(request).assertCode(200).assertBody("abc")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("POST")
    assertThat(recordedRequest.body).isEqualTo(ByteString.EMPTY)
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("0")
    assertThat(recordedRequest.headers["Content-Type"]).isNull()
  }

  @Test
  fun postZerolength_HTTPS() {
    enableTls()
    postZeroLength()
  }

  @Test
  fun postZerolength_HTTP_2() {
    enableProtocol(Protocol.HTTP_2)
    postZeroLength()
  }

  @Test
  fun postZeroLengthWithMediaType() {
    server.enqueue(MockResponse(body = "abc"))
    val request =
      Request.Builder()
        .url(server.url("/"))
        .method("POST", ByteArray(0).toRequestBody("text/plain".toMediaType()))
        .build()
    executeSynchronously(request).assertCode(200).assertBody("abc")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("POST")
    assertThat(recordedRequest.body).isEqualTo(ByteString.EMPTY)
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("0")
    assertThat(recordedRequest.headers["Content-Type"]).isEqualTo("text/plain")
  }

  @Test
  fun postWithoutContentType() {
    server.enqueue(MockResponse(body = "test_response_body"))
    val request =
      Request.Builder().url(server.url("/")).post("test_request_body".toRequestBody(null)).build()
    executeSynchronously(request).assertCode(200).assertBody("test_response_body")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("POST")
    assertThat(recordedRequest.body?.utf8()).isEqualTo("test_request_body")
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("17")
    assertThat(recordedRequest.headers["Content-Type"]).isEqualTo("application/octet-stream")
  }

  @Test
  fun postWithEmptyContentType() {
    server.enqueue(MockResponse(body = "test_response_body"))
    val request =
      Request.Builder()
        .url(server.url("/"))
        .header("Content-Type", "")
        .post("test_request_body".toRequestBody(null))
        .build()
    executeSynchronously(request).assertCode(200).assertBody("test_response_body")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("POST")
    assertThat(recordedRequest.body?.utf8()).isEqualTo("test_request_body")
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("17")
    assertThat(recordedRequest.headers["Content-Type"]).isEqualTo("application/octet-stream")
  }

  @Test
  fun postWithBlankContentType() {
    server.enqueue(MockResponse(body = "test_response_body"))
    val request =
      Request.Builder()
        .url(server.url("/"))
        .header("Content-Type", "   ")
        .post("test_request_body".toRequestBody(null))
        .build()
    executeSynchronously(request).assertCode(200).assertBody("test_response_body")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("POST")
    assertThat(recordedRequest.body?.utf8()).isEqualTo("test_request_body")
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("17")
    assertThat(recordedRequest.headers["Content-Type"]).isEqualTo("application/octet-stream")
  }

  @Test
  fun postWithCustomContentTypeHeader() {
    server.enqueue(MockResponse(body = "test_response_body"))
    val request =
      Request.Builder()
        .url(server.url("/"))
        .header("Content-Type", "foo/bar")
        .post("test_request_body".toRequestBody(null))
        .build()
    executeSynchronously(request).assertCode(200).assertBody("test_response_body")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("POST")
    assertThat(recordedRequest.body?.utf8()).isEqualTo("test_request_body")
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("17")
    assertThat(recordedRequest.headers["Content-Type"]).isEqualTo("foo/bar")
  }

  @Test
  fun postWithContentTypeSetInHeaderAndMediaType() {
    server.enqueue(MockResponse(body = "test_response_body"))
    val request =
      Request.Builder()
        .url(server.url("/"))
        .post("test_request_body".toRequestBody("application/json".toMediaType()))
        .header("Content-Type", "foo/bar")
        .build()
    executeSynchronously(request).assertCode(200).assertBody("test_response_body")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("POST")
    assertThat(recordedRequest.body?.utf8()).isEqualTo("test_request_body")
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("17")
    assertThat(recordedRequest.headers["Content-Type"]).isEqualTo("application/json; charset=utf-8")
  }

  @Test
  fun delete() {
    server.enqueue(MockResponse(body = "abc"))
    val request = Request.Builder().url(server.url("/")).delete().build()
    executeSynchronously(request).assertCode(200).assertBody("abc")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("DELETE")
    assertThat(recordedRequest.body?.size).isEqualTo(0)
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("0")
    assertThat(recordedRequest.headers["Content-Type"]).isNull()
  }

  @Test
  fun delete_HTTPS() {
    enableTls()
    delete()
  }

  @Test
  fun delete_HTTP_2() {
    enableProtocol(Protocol.HTTP_2)
    delete()
  }

  @Test
  fun deleteWithRequestBody() {
    server.enqueue(MockResponse(body = "abc"))
    val request =
      Request.Builder()
        .url(server.url("/"))
        .method("DELETE", "def".toRequestBody("text/plain".toMediaType()))
        .build()
    executeSynchronously(request).assertCode(200).assertBody("abc")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("DELETE")
    assertThat(recordedRequest.body?.utf8()).isEqualTo("def")
  }

  @Test
  fun put() {
    server.enqueue(MockResponse(body = "abc"))
    val request =
      Request.Builder()
        .url(server.url("/"))
        .put("def".toRequestBody("text/plain".toMediaType()))
        .build()
    executeSynchronously(request).assertCode(200).assertBody("abc")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("PUT")
    assertThat(recordedRequest.body?.utf8()).isEqualTo("def")
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("3")
    assertThat(recordedRequest.headers["Content-Type"]).isEqualTo("text/plain; charset=utf-8")
  }

  @Test
  fun put_HTTPS() {
    enableTls()
    put()
  }

  @Test
  fun put_HTTP_2() {
    enableProtocol(Protocol.HTTP_2)
    put()
  }

  @Test
  fun patch() {
    server.enqueue(MockResponse(body = "abc"))
    val request =
      Request.Builder()
        .url(server.url("/"))
        .patch("def".toRequestBody("text/plain".toMediaType()))
        .build()
    executeSynchronously(request).assertCode(200).assertBody("abc")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("PATCH")
    assertThat(recordedRequest.body?.utf8()).isEqualTo("def")
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("3")
    assertThat(recordedRequest.headers["Content-Type"]).isEqualTo("text/plain; charset=utf-8")
  }

  @Test
  fun patch_HTTP_2() {
    enableProtocol(Protocol.HTTP_2)
    patch()
  }

  @Test
  fun patch_HTTPS() {
    enableTls()
    patch()
  }

  @Test
  fun customMethodWithBody() {
    server.enqueue(MockResponse(body = "abc"))
    val request =
      Request.Builder()
        .url(server.url("/"))
        .method("CUSTOM", "def".toRequestBody("text/plain".toMediaType()))
        .build()
    executeSynchronously(request).assertCode(200).assertBody("abc")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.method).isEqualTo("CUSTOM")
    assertThat(recordedRequest.body?.utf8()).isEqualTo("def")
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("3")
    assertThat(recordedRequest.headers["Content-Type"]).isEqualTo("text/plain; charset=utf-8")
  }

  @Test
  fun illegalToExecuteTwice() {
    server.enqueue(MockResponse(headers = headersOf("Content-Type", "text/plain"), body = "abc"))
    val request = Request.Builder().url(server.url("/")).header("User-Agent", "SyncApiTest").build()
    val call = client.newCall(request)
    val response = call.execute()
    response.body.close()
    assertFailsWith<IllegalStateException> { call.execute() }
      .also { expected -> assertThat(expected.message).isEqualTo("Already Executed") }
    assertFailsWith<IllegalStateException> { call.enqueue(callback) }
      .also { expected -> assertThat(expected.message).isEqualTo("Already Executed") }
    assertThat(server.takeRequest().headers["User-Agent"]).isEqualTo("SyncApiTest")
  }

  @Test
  fun illegalToExecuteTwice_Async() {
    server.enqueue(MockResponse(headers = headersOf("Content-Type", "text/plain"), body = "abc"))
    val request = Request.Builder().url(server.url("/")).header("User-Agent", "SyncApiTest").build()
    val call = client.newCall(request)
    call.enqueue(callback)
    assertFailsWith<IllegalStateException> { call.execute() }
      .also { expected -> assertThat(expected.message).isEqualTo("Already Executed") }
    assertFailsWith<IllegalStateException> { call.enqueue(callback) }
      .also { expected -> assertThat(expected.message).isEqualTo("Already Executed") }
    assertThat(server.takeRequest().headers["User-Agent"]).isEqualTo("SyncApiTest")
    callback.await(request.url).assertSuccessful()
  }

  @Test
  fun legalToExecuteTwiceCloning() {
    server.enqueue(MockResponse(body = "abc"))
    server.enqueue(MockResponse(body = "def"))
    val request = Request(server.url("/"))
    val call = client.newCall(request)
    val response1 = call.execute()
    val cloned = call.clone()
    val response2 = cloned.execute()
    assertThat("abc").isEqualTo(response1.body.string())
    assertThat("def").isEqualTo(response2.body.string())
  }

  @Test
  fun legalToExecuteTwiceCloning_Async() {
    server.enqueue(MockResponse(body = "abc"))
    server.enqueue(MockResponse(body = "def"))
    val request = Request(server.url("/"))
    val call = client.newCall(request)
    call.enqueue(callback)
    val cloned = call.clone()
    cloned.enqueue(callback)
    val firstResponse = callback.await(request.url).assertSuccessful()
    val secondResponse = callback.await(request.url).assertSuccessful()
    val bodies: MutableSet<String?> = LinkedHashSet()
    bodies.add(firstResponse.body)
    bodies.add(secondResponse.body)
    assertThat(bodies).contains("abc")
    assertThat(bodies).contains("def")
  }

  @Test
  fun get_Async() {
    server.enqueue(MockResponse(headers = headersOf("Content-Type", "text/plain"), body = "abc"))
    val request =
      Request.Builder().url(server.url("/")).header("User-Agent", "AsyncApiTest").build()
    client.newCall(request).enqueue(callback)
    callback
      .await(request.url)
      .assertCode(200)
      .assertHeader("Content-Type", "text/plain")
      .assertBody("abc")
    assertThat(server.takeRequest().headers["User-Agent"]).isEqualTo("AsyncApiTest")
  }

  @Test
  fun connectionPooling() {
    server.enqueue(MockResponse(body = "abc"))
    server.enqueue(MockResponse(body = "def"))
    server.enqueue(MockResponse(body = "ghi"))
    executeSynchronously("/a").assertBody("abc")
    executeSynchronously("/b").assertBody("def")
    executeSynchronously("/c").assertBody("ghi")
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(0)
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(1)
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(2)
  }

  @Test
  fun connectionPooling_Async() {
    server.enqueue(MockResponse(body = "abc"))
    server.enqueue(MockResponse(body = "def"))
    server.enqueue(MockResponse(body = "ghi"))
    client.newCall(Request.Builder().url(server.url("/a")).build()).enqueue(callback)
    callback.await(server.url("/a")).assertBody("abc")
    client.newCall(Request.Builder().url(server.url("/b")).build()).enqueue(callback)
    callback.await(server.url("/b")).assertBody("def")
    client.newCall(Request.Builder().url(server.url("/c")).build()).enqueue(callback)
    callback.await(server.url("/c")).assertBody("ghi")
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(0)
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(1)
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(2)
  }

  @Test
  fun timeoutsUpdatedOnReusedConnections() {
    server.enqueue(MockResponse(body = "abc"))
    server.enqueue(
      MockResponse.Builder().body("def").throttleBody(1, 750, TimeUnit.MILLISECONDS).build()
    )

    // First request: time out after 1000ms.
    underTest = createUnderTestWithReadTimeout(1000)
    executeSynchronously("/a").assertBody("abc")

    // Second request: time out after 250ms.
    underTest = createUnderTestWithReadTimeout(250)
    val request = Request.Builder().url(server.url("/b")).build()
    val response = client.newCall(request).execute()
    val bodySource = response.body.source()
    assertThat(bodySource.readByte()).isEqualTo('d'.code.toByte())

    // The second byte of this request will be delayed by 750ms so we should time out after 250ms.
    val startNanos = System.nanoTime()
    bodySource.use {
      assertFailsWith<IOException> { bodySource.readByte() }
        .also {
          // Timed out as expected.
          val elapsedNanos = System.nanoTime() - startNanos
          val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(elapsedNanos)
          assertThat(elapsedMillis).isLessThan(500)
        }
    }
  }

  @Test
  fun callTimeout() {
    underTest = createUnderTestWithCallTimeout(1000)
    server.enqueue(
      MockResponse.Builder()
        .body("Hello there")
        .bodyDelay(10, TimeUnit.SECONDS)
        .headersDelay(10, TimeUnit.SECONDS)
        .build()
    )
    val request = Request.Builder().url(server.url("/")).get().build()
    val response = executeSynchronously(request)
    response.assertFailureMatches(".*timeout.*", ".*canceled.*")
  }

  @Test
  fun callTimeout_Async() {
    underTest = createUnderTestWithCallTimeout(1000)
    server.enqueue(
      MockResponse.Builder()
        .body("Hello there")
        .bodyDelay(10, TimeUnit.SECONDS)
        .headersDelay(10, TimeUnit.SECONDS)
        .build()
    )
    val request = Request.Builder().url(server.url("/")).get().build()
    client.newCall(request).enqueue(callback)
    val response = callback.await(server.url("/"))
    response.assertFailureMatches(".*timeout.*", ".*canceled.*")
  }

  @Test
  fun setFollowSslRedirectsFalse() {
    enableTls()
    server.enqueue(MockResponse(code = 301, headers = headersOf("Location", "http://square.com")))
    client = client.newBuilder().followSslRedirects(false).build()
    val request = Request.Builder().url(server.url("/")).build()
    val response = client.newCall(request).execute()
    assertThat(response.code).isEqualTo(301)
    response.body.close()
  }

  @Test
  fun post_Async() {
    server.enqueue(MockResponse(body = "abc"))
    val request =
      Request(url = server.url("/"), body = "def".toRequestBody("text/plain".toMediaType()))
    client.newCall(request).enqueue(callback)
    callback.await(request.url).assertCode(200).assertBody("abc")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.body?.utf8()).isEqualTo("def")
    assertThat(recordedRequest.headers["Content-Length"]).isEqualTo("3")
    assertThat(recordedRequest.headers["Content-Type"]).isEqualTo("text/plain; charset=utf-8")
  }

  @Test
  fun redirect() {
    server.enqueue(
      MockResponse(
        code = 301,
        headers = headersOf("Location", "/b", "Test", "Redirect from /a to /b"),
        body = "/a has moved!",
      )
    )
    server.enqueue(
      MockResponse(
        code = 302,
        headers = headersOf("Location", "/c", "Test", "Redirect from /b to /c"),
        body = "/b has moved!",
      )
    )
    server.enqueue(MockResponse(body = "C"))
    executeSynchronously("/a")
      .assertRecordedResponseRequestUrlPath("/c")
      .assertCode(200)
      .assertBody("C")
      .priorResponse()
      .assertRecordedResponseRequestUrlPath("/b")
      .assertCode(302)
      .assertHeader("Test", "Redirect from /b to /c")
      .priorResponse()
      .assertRecordedResponseRequestUrlPath("/a")
      .assertCode(301)
      .assertHeader("Test", "Redirect from /a to /b")
  }

  @Test
  fun postRedirectsToGet() {
    server.enqueue(
      MockResponse(
        code = HttpURLConnection.HTTP_MOVED_TEMP,
        headers = headersOf("Location", "/page2"),
        body = "This page has moved!",
      )
    )
    server.enqueue(MockResponse(body = "Page 2"))
    val response =
      client
        .newCall(
          Request(
            url = server.url("/page1"),
            body = "Request Body".toRequestBody("text/plain".toMediaType()),
          )
        )
        .execute()
    assertThat(response.body.string()).isEqualTo("Page 2")
    val page1 = server.takeRequest()
    assertThat(page1.requestLine).isEqualTo("POST /page1 HTTP/1.1")
    assertThat(page1.body?.utf8()).isEqualTo("Request Body")
    val page2 = server.takeRequest()
    assertThat(page2.requestLine).isEqualTo("GET /page2 HTTP/1.1")
  }

  @Test
  fun cannotRetryRequestBody() {
    server.enqueue(
      MockResponse(code = 503, headers = headersOf("Retry-After", "0"), body = "please retry")
    )
    server.enqueue(MockResponse(body = "thank you for retrying"))
    val request =
      Request(
        url = server.url("/"),
        body =
          object : RequestBody() {
            var attempt = 0

            override fun contentType(): MediaType? = null

            override fun writeTo(sink: BufferedSink) {
              sink.writeUtf8("attempt " + attempt++)
            }
          },
      )
    val response = client.newCall(request).execute()
    assertThat(response.code).isEqualTo(503)
    assertThat(response.body.string()).isEqualTo("please retry")
    assertThat(server.takeRequest().body?.utf8()).isEqualTo("attempt 0")
    assertThat(server.requestCount).isEqualTo(1)
  }

  @Test
  fun propfindRedirectsToPropfindAndMaintainsRequestBody() {
    // given
    server.enqueue(
      MockResponse(
        code = HttpURLConnection.HTTP_MOVED_TEMP,
        headers = headersOf("Location", "/page2"),
        body = "This page has moved!",
      )
    )
    server.enqueue(MockResponse(body = "Page 2"))

    // when
    val response =
      client
        .newCall(
          Request.Builder()
            .url(server.url("/page1"))
            .method("PROPFIND", "Request Body".toRequestBody("text/plain".toMediaType()))
            .build()
        )
        .execute()

    // then
    assertThat(response.body.string()).isEqualTo("Page 2")
    val page1 = server.takeRequest()
    assertThat(page1.requestLine).isEqualTo("PROPFIND /page1 HTTP/1.1")
    assertThat(page1.body?.utf8()).isEqualTo("Request Body")
    val page2 = server.takeRequest()
    assertThat(page2.requestLine).isEqualTo("PROPFIND /page2 HTTP/1.1")
    assertThat(page2.body?.utf8()).isEqualTo("Request Body")
  }

  @Test
  fun queryRedirectsToQueryAndMaintainsRequestBodyOnMovedTemp() {
    server.enqueue(
      MockResponse(
        code = HttpURLConnection.HTTP_MOVED_TEMP,
        headers = headersOf("Location", "/page2"),
        body = "This page has moved!",
      )
    )
    server.enqueue(MockResponse(body = "Page 2"))

    val response =
      client
        .newCall(
          Request.Builder()
            .url(server.url("/page1"))
            .query("Query Body".toRequestBody("text/plain".toMediaType()))
            .build()
        )
        .execute()

    assertThat(response.body.string()).isEqualTo("Page 2")
    val page1 = server.takeRequest()
    assertThat(page1.requestLine).isEqualTo("QUERY /page1 HTTP/1.1")
    assertThat(page1.body?.utf8()).isEqualTo("Query Body")
    val page2 = server.takeRequest()
    assertThat(page2.requestLine).isEqualTo("QUERY /page2 HTTP/1.1")
    assertThat(page2.body?.utf8()).isEqualTo("Query Body")
  }

  @Test
  fun queryRedirectsToQueryAndMaintainsRequestBodyOnMovedPerm() {
    server.enqueue(
      MockResponse(
        code = HttpURLConnection.HTTP_MOVED_PERM,
        headers = headersOf("Location", "/page2"),
        body = "This page has moved!",
      )
    )
    server.enqueue(MockResponse(body = "Page 2"))

    val response =
      client
        .newCall(
          Request.Builder()
            .url(server.url("/page1"))
            .query("Query Body".toRequestBody("text/plain".toMediaType()))
            .build()
        )
        .execute()

    assertThat(response.body.string()).isEqualTo("Page 2")
    val page1 = server.takeRequest()
    assertThat(page1.requestLine).isEqualTo("QUERY /page1 HTTP/1.1")
    assertThat(page1.body?.utf8()).isEqualTo("Query Body")
    val page2 = server.takeRequest()
    assertThat(page2.requestLine).isEqualTo("QUERY /page2 HTTP/1.1")
    assertThat(page2.body?.utf8()).isEqualTo("Query Body")
  }

  @Test
  fun queryRedirectsToGetAndDropsRequestBodyOnSeeOther() {
    server.enqueue(
      MockResponse(
        code = HttpURLConnection.HTTP_SEE_OTHER,
        headers = headersOf("Location", "/page2"),
        body = "See other page!",
      )
    )
    server.enqueue(MockResponse(body = "Page 2"))

    val response =
      client
        .newCall(
          Request.Builder()
            .url(server.url("/page1"))
            .query("Query Body".toRequestBody("text/plain".toMediaType()))
            .build()
        )
        .execute()

    assertThat(response.body.string()).isEqualTo("Page 2")
    val page1 = server.takeRequest()
    assertThat(page1.requestLine).isEqualTo("QUERY /page1 HTTP/1.1")
    assertThat(page1.body?.utf8()).isEqualTo("Query Body")
    val page2 = server.takeRequest()
    assertThat(page2.requestLine).isEqualTo("GET /page2 HTTP/1.1")
    assertThat(page2.body).isNull()
  }

  @Test
  fun responseCookies() {
    server.enqueue(
      MockResponse(
        headers =
          headersOf(
            "Set-Cookie",
            "a=b; Expires=Thu, 01 Jan 1970 00:00:00 GMT",
            "Set-Cookie",
            "c=d; Expires=Fri, 02 Jan 1970 23:59:59 GMT; path=/bar; secure",
          )
      )
    )
    val cookieJar = RecordingCookieJar()
    client = client.newBuilder().cookieJar(cookieJar).build()
    executeSynchronously("/").assertCode(200)
    val responseCookies = cookieJar.takeResponseCookies()
    assertThat(responseCookies.size).isEqualTo(2)
    assertThat(responseCookies[0].toString())
      .isEqualTo("a=b; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/")
    assertThat(responseCookies[1].toString())
      .isEqualTo("c=d; expires=Fri, 02 Jan 1970 23:59:59 GMT; path=/bar; secure")
  }

  @Test
  fun requestCookies() {
    server.enqueue(MockResponse())
    val cookieJar = RecordingCookieJar()
    cookieJar.enqueueRequestCookies(
      Cookie.Builder().name("a").value("b").domain(server.hostName).build(),
      Cookie.Builder().name("c").value("d").domain(server.hostName).build(),
    )
    client = client.newBuilder().cookieJar(cookieJar).build()
    executeSynchronously("/").assertCode(200)
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.headers["Cookie"]).isEqualTo("a=b; c=d")
  }

  @Test
  fun redirectsDoNotIncludeTooManyCookies() {
    server2.enqueue(MockResponse(body = "Page 2"))
    server.enqueue(
      MockResponse(
        code = HttpURLConnection.HTTP_MOVED_TEMP,
        headers = headersOf("Location", server2.url("/").toString()),
      )
    )
    val cookieManager = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
    val cookie = HttpCookie("c", "cookie")
    cookie.domain = server.hostName
    cookie.path = "/"
    val portList = server.port.toString()
    cookie.portlist = portList
    cookieManager.cookieStore.add(server.url("/").toUri(), cookie)
    client = client.newBuilder().cookieJar(JavaNetCookieJar(cookieManager)).build()
    val response = client.newCall(Request(server.url("/page1"))).execute()
    assertThat(response.body.string()).isEqualTo("Page 2")
    val request1 = server.takeRequest()
    assertThat(request1.headers["Cookie"]).isEqualTo("c=cookie")
    val request2 = server2.takeRequest()
    assertThat(request2.headers["Cookie"]).isNull()
  }

  @Test
  fun redirect_Async() {
    server.enqueue(
      MockResponse(
        code = 301,
        headers = headersOf("Location", "/b", "Test", "Redirect from /a to /b"),
        body = "/a has moved!",
      )
    )
    server.enqueue(
      MockResponse(
        code = 302,
        headers = headersOf("Location", "/c", "Test", "Redirect from /b to /c"),
        body = "/b has moved!",
      )
    )
    server.enqueue(MockResponse(body = "C"))
    val request = Request.Builder().url(server.url("/a")).build()
    client.newCall(request).enqueue(callback)
    callback
      .await(server.url("/a"))
      .assertCode(200)
      .assertBody("C")
      .assertRecordedResponseRequestUrlPath("/c")
      .priorResponse()
      .assertCode(302)
      .assertHeader("Test", "Redirect from /b to /c")
      .assertRecordedResponseRequestUrlPath("/b")
      .priorResponse()
      .assertCode(301)
      .assertHeader("Test", "Redirect from /a to /b")
      .assertRecordedResponseRequestUrlPath("/a")
  }

  @Test
  fun follow20Redirects() {
    for (i in 0..19) {
      server.enqueue(
        MockResponse(
          code = 301,
          headers = headersOf("Location", "/${i + 1}"),
          body = "Redirecting to /${i + 1}",
        )
      )
    }
    server.enqueue(MockResponse(body = "Success!"))
    executeSynchronously("/0").assertCode(200).assertBody("Success!")
  }

  @Test
  fun follow20Redirects_Async() {
    for (i in 0..19) {
      server.enqueue(
        MockResponse(
          code = 301,
          headers = headersOf("Location", "/${i + 1}"),
          body = "Redirecting to /${i + 1}",
        )
      )
    }
    server.enqueue(MockResponse(body = "Success!"))
    val request = Request.Builder().url(server.url("/0")).build()
    client.newCall(request).enqueue(callback)
    callback.await(server.url("/0")).assertCode(200).assertBody("Success!")
  }

  @Test
  fun doesNotFollow21Redirects() {
    for (i in 0..20) {
      server.enqueue(
        MockResponse(
          code = 301,
          headers = headersOf("Location", "/${i + 1}"),
          body = "Redirecting to /${i + 1}",
        )
      )
    }
    assertFailsWith<IOException> {
        client.newCall(Request.Builder().url(server.url("/0")).build()).execute()
      }
      .also { expected ->
        assertThat(expected.message).isEqualTo("Too many follow-up requests: 21")
      }
  }

  @Test
  fun doesNotFollow21Redirects_Async() {
    for (i in 0..20) {
      server.enqueue(
        MockResponse(
          code = 301,
          headers = headersOf("Location", "/${i + 1}"),
          body = "Redirecting to /${i + 1}",
        )
      )
    }
    val request = Request.Builder().url(server.url("/0")).build()
    client.newCall(request).enqueue(callback)
    callback.await(server.url("/0")).assertFailure("Too many follow-up requests: 21")
  }

  @Test
  fun http204WithBodyDisallowed() {
    server.enqueue(MockResponse(code = 204, body = "I'm not even supposed to be here today."))
    executeSynchronously("/").assertFailure("HTTP 204 had non-zero Content-Length: 39")
  }

  @Test
  fun http205WithBodyDisallowed() {
    server.enqueue(MockResponse(code = 205, body = "I'm not even supposed to be here today."))
    executeSynchronously("/").assertFailure("HTTP 205 had non-zero Content-Length: 39")
  }

  @Test
  fun httpWithExcessiveHeaders() {
    val longLine = "HTTP/1.1 200 " + "O".repeat(256 * 1024) + "K"
    server.enqueue(
      MockResponse.Builder()
        .status(longLine)
        .body("I'm not even supposed to be here today.")
        .build()
    )
    executeSynchronously("/").assertFailureMatches(".*ERR_RESPONSE_HEADERS_TOO_BIG.*")
  }

  @Test
  fun canceledBeforeExecute() {
    val call = client.newCall(Request.Builder().url(server.url("/a")).build())
    call.cancel()
    assertFailsWith<IOException> { call.execute() }
    assertThat(server.requestCount).isEqualTo(0)
  }

  @Test
  fun cancelDuringHttpConnect() {
    cancelDuringConnect("http")
  }

  @Test
  fun cancelDuringHttpsConnect() {
    cancelDuringConnect("https")
  }

  /** Cancel a call that's waiting for connect to complete. */
  private fun cancelDuringConnect(scheme: String) {
    server.enqueue(MockResponse.Builder().onRequestStart(Stall).build())
    val cancelDelayMillis = 1500L
    val call = client.newCall(Request(server.url("/").newBuilder().scheme(scheme).build()))
    cancelLater(call, cancelDelayMillis)
    val startNanos = System.nanoTime()
    assertFailsWith<IOException> { call.execute() }
    val elapsedNanos = System.nanoTime() - startNanos
    // For Cronet interceptor the signal propagates with a delay, relax the tolerance
    val tolerance = 600L
    assertThat(TimeUnit.NANOSECONDS.toMillis(elapsedNanos))
      .isIn(Range.closed(cancelDelayMillis - tolerance, cancelDelayMillis + tolerance))
  }

  @Test
  fun cancelBeforeBodyIsRead() {
    server.enqueue(
      MockResponse.Builder().body("def").throttleBody(1, 750, TimeUnit.MILLISECONDS).build()
    )
    val call = client.newCall(Request(server.url("/a")))
    val executor = Executors.newSingleThreadExecutor()
    val result = executor.submit<Response?> { call.execute() }
    Thread.sleep(100) // wait for it to go in flight.
    call.cancel()
    assertFailsWith<IOException> { result.get()!!.body.bytes() }
    assertThat(server.requestCount).isEqualTo(1)
  }

  @Test
  fun cancelBeforePostRequestBodyIsSent() {
    server.enqueue(MockResponse())
    val requestBody = "def".toRequestBody("text/plain".toMediaType())
    val requestInFlight = CountDownLatch(1)
    val callCanceled = CountDownLatch(1)
    val call =
      client.newCall(
        Request.Builder()
          .post(
            object : RequestBody() {
              override fun contentType() = requestBody.contentType()

              override fun contentLength() = requestBody.contentLength()

              override fun writeTo(sink: BufferedSink) {
                requestInFlight.countDown()
                assertThat(callCanceled.await(10, TimeUnit.SECONDS)).isTrue()
                requestBody.writeTo(sink)
              }
            }
          )
          .url(server.url("/a"))
          .build()
      )
    val executor = Executors.newSingleThreadExecutor()
    val result = executor.submit<Response> { call.execute() }
    // The request headers were sent before the body was held back, so MockWebServer records a
    // truncated request with an I/O failure and an empty body once Cronet's cancellation poller
    // aborts the in-flight socket on the wire. Wait for that before unblocking writeTo() so this
    // test does not deadlock when writeTo() runs on the call.execute() thread.
    val recordedRequest =
      try {
        assertThat(requestInFlight.await(10, TimeUnit.SECONDS)).isTrue()
        call.cancel()
        server.takeRequest()
      } finally {
        callCanceled.countDown()
      }
    assertThat(recordedRequest.failure).isNotNull()
    assertThat(recordedRequest.bodySize).isEqualTo(0)

    val exception = assertFailsWith<ExecutionException> { result.get() }
    assertThat(exception).hasCauseThat().hasMessageThat().contains("canceled")
  }

  @Test
  fun cancelInFlightBeforeResponseReadThrowsIOE() {
    val request = Request(server.url("/a"))
    val call = client.newCall(request)
    server.dispatcher =
      object : mockwebserver3.Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          call.cancel()
          // The cancellation signal isn't propagated immediately if we're using an interceptor.
          // Wait a bit to make sure it propagates.
          try {
            Thread.sleep(1000)
          } catch (e: InterruptedException) {
            throw AssertionError(e)
          }
          return MockResponse(body = "A")
        }
      }
    assertFailsWith<IOException> { call.execute() }
    assertThat(server.takeRequest().url.encodedPath).isEqualTo("/a")
  }

  @Test
  fun cancelInFlightBeforeResponseReadThrowsIOE_HTTPS() {
    enableTls()
    cancelInFlightBeforeResponseReadThrowsIOE()
  }

  @Test
  fun cancelInFlightBeforeResponseReadThrowsIOE_HTTP_2() {
    enableProtocol(Protocol.HTTP_2)
    cancelInFlightBeforeResponseReadThrowsIOE()
  }

  @Test
  fun canceledBeforeResponseReadSignalsOnFailure() {
    val requestA = Request(server.url("/a"))
    val call = client.newCall(requestA)
    server.dispatcher =
      object : mockwebserver3.Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          call.cancel()
          try {
            Thread.sleep(1000)
          } catch (e: InterruptedException) {
            throw AssertionError(e)
          }
          return MockResponse(body = "A")
        }
      }
    call.enqueue(callback)
    assertThat(server.takeRequest().url.encodedPath).isEqualTo("/a")
    callback.await(requestA.url).assertFailureMatches(".*canceled.*", ".*Canceled.*")
  }

  @Test
  fun canceledBeforeResponseReadSignalsOnFailure_HTTPS() {
    enableTls()
    canceledBeforeResponseReadSignalsOnFailure()
  }

  @Test
  fun canceledBeforeResponseReadSignalsOnFailure_HTTP_2() {
    enableProtocol(Protocol.HTTP_2)
    canceledBeforeResponseReadSignalsOnFailure()
  }

  /**
   * There's a race condition where the cancel may apply after the stream has already been
   * processed.
   */
  @Test
  fun canceledAfterResponseIsDeliveredBreaksStreamButSignalsOnce() {
    server.enqueue(MockResponse(body = "A"))
    val latch = CountDownLatch(1)
    val bodyRef = AtomicReference<String?>()
    val failureRef = AtomicBoolean()
    val request = Request(server.url("/a"))
    val call = client.newCall(request)
    call.enqueue(
      object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          failureRef.set(true)
          latch.countDown()
        }

        override fun onResponse(call: Call, response: Response) {
          call.cancel()
          try {
            bodyRef.set(response.body.string())
          } catch (e: IOException) {
            // It is ok if this broke the stream.
            bodyRef.set("A")
            throw e // We expect to not loop into onFailure in this case.
          } finally {
            latch.countDown()
          }
        }
      }
    )
    latch.await()
    assertThat(bodyRef.get()).isEqualTo("A")
    assertThat(failureRef.get()).isFalse()
  }

  @Test
  fun canceledAfterResponseIsDeliveredBreaksStreamButSignalsOnce_HTTPS() {
    enableTls()
    canceledAfterResponseIsDeliveredBreaksStreamButSignalsOnce()
  }

  @Test
  fun canceledAfterResponseIsDeliveredBreaksStreamButSignalsOnce_HTTP_2() {
    enableProtocol(Protocol.HTTP_2)
    canceledAfterResponseIsDeliveredBreaksStreamButSignalsOnce()
  }

  @Test
  fun gzip() {
    val gzippedBody = gzip("abcabcabc")
    server.enqueue(
      MockResponse.Builder().body(gzippedBody).addHeader("Content-Encoding: gzip").build()
    )

    // Confirm that the user request doesn't have Accept-Encoding, and the user
    // response doesn't have a Content-Encoding or Content-Length.
    val userResponse = executeSynchronously("/")
    userResponse
      .assertCode(200)
      .assertRequestHeader("Accept-Encoding")
      .assertHeader("Content-Encoding")
      .assertHeader("Content-Length")
      .assertBody("abcabcabc")
  }

  @Test
  fun brotli() {
    val body = "abcabcabc"
    val brotliedBody = Buffer().write(Base64.decode("GwgA+CXDxMaCkyBAAw==\n", Base64.DEFAULT))
    server.enqueue(
      MockResponse.Builder().body(brotliedBody).addHeader("Content-Encoding: br").build()
    )

    // Confirm that the user request doesn't have Accept-Encoding, and the user
    // response doesn't have a Content-Encoding or Content-Length.
    val userResponse = executeSynchronously("/")
    userResponse
      .assertCode(200)
      .assertRequestHeader("Accept-Encoding")
      .assertHeader("Content-Encoding")
      .assertHeader("Content-Length")
      .assertBody(body)
  }

  @Test
  fun brotliThenGzip_asOneFlag() {
    val body = "abcabcabc"
    val brotliedBody = Buffer().write(Base64.decode("GwgA+CXDxMaCkyBAAw==\n", Base64.DEFAULT))
    server.enqueue(
      MockResponse.Builder()
        .body(gzip(brotliedBody))
        .addHeader("Content-Encoding: br, gzip")
        .build()
    )

    // Confirm that the user request doesn't have Accept-Encoding, and the user
    // response doesn't have a Content-Encoding or Content-Length.
    val userResponse = executeSynchronously("/")
    userResponse
      .assertCode(200)
      .assertRequestHeader("Accept-Encoding")
      .assertHeader("Content-Encoding")
      .assertHeader("Content-Length")
      .assertBody(body)
  }

  @Test
  fun brotliThenGzip_repeatedFlag() {
    val body = "abcabcabc"
    val brotliedBody = Buffer().write(Base64.decode("GwgA+CXDxMaCkyBAAw==\n", Base64.DEFAULT))
    server.enqueue(
      MockResponse.Builder()
        .body(gzip(brotliedBody))
        .addHeader("Content-Encoding: br")
        .addHeader("Content-Encoding: gzip")
        .build()
    )

    // Confirm that the user request doesn't have Accept-Encoding, and the user
    // response doesn't have a Content-Encoding or Content-Length.
    val userResponse = executeSynchronously("/")
    userResponse
      .assertCode(200)
      .assertRequestHeader("Accept-Encoding")
      .assertHeader("Content-Encoding")
      .assertHeader("Content-Length")
      .assertBody(body)
  }

  @Test
  fun deflate() {
    server.enqueue(
      MockResponse.Builder()
        .body(deflated("abcabcabc"))
        .addHeader("Content-Encoding: deflate")
        .build()
    )

    // Confirm that the user request doesn't have Accept-Encoding, and the user
    // response doesn't have a Content-Encoding or Content-Length.
    val userResponse = executeSynchronously("/")
    userResponse
      .assertCode(200)
      .assertRequestHeader("Accept-Encoding")
      .assertHeader("Content-Encoding")
      .assertHeader("Content-Length")
      .assertBody("abcabcabc")
  }

  @Test
  fun customEncoding() {
    val body = "abcabcabc"
    server.enqueue(
      MockResponse.Builder().body(body).addHeader("Content-Encoding: custom-encoding").build()
    )

    // Confirm that the user has both Content-Encoding and Content-Length.
    val userResponse = executeSynchronously("/")
    userResponse
      .assertCode(200)
      .assertHeader("Content-Encoding", "custom-encoding")
      .assertHeader("Content-Length", body.length.toString())
      .assertBody(body)
  }

  @Test
  fun encodingChainWithCustom() {
    val body = "abcabcabc"
    server.enqueue(
      MockResponse.Builder()
        .body(body)
        .addHeader("Content-Encoding: br, custom-encoding, gzip")
        .build()
    )

    // Cronet doesn't know how to decode "custom-encoding" so it sends the response body down
    // verbatim.
    val userResponse = executeSynchronously("/")
    userResponse
      .assertCode(200)
      .assertRequestHeader("Accept-Encoding")
      .assertHeader("Content-Encoding", "br, custom-encoding, gzip")
      .assertHeader("Content-Length", "9")
      .assertBody(body)
  }

  @Test
  fun asyncResponseCanBeConsumedLater() {
    server.enqueue(MockResponse(body = "abc"))
    server.enqueue(MockResponse(body = "def"))
    val request = Request.Builder().url(server.url("/")).header("User-Agent", "SyncApiTest").build()
    val responseRef: BlockingQueue<Response> = SynchronousQueue()
    client
      .newCall(request)
      .enqueue(
        object : Callback {
          override fun onFailure(call: Call, e: IOException): Unit = throw AssertionError()

          override fun onResponse(call: Call, response: Response) {
            try {
              responseRef.put(response)
            } catch (e: InterruptedException) {
              throw AssertionError()
            }
          }
        }
      )
    val response = responseRef.take()
    assertThat(response.code).isEqualTo(200)
    assertThat(response.body.string()).isEqualTo("abc")

    // Make another request just to confirm that that connection can be reused...
    executeSynchronously("/").assertBody("def")
    // New connection.
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(0)
    // Connection reused.
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(1)

    // ... even before we close the response body!
    response.body.close()
  }

  @Test
  fun userAgentIsIncludedByDefault() {
    server.enqueue(MockResponse())
    executeSynchronously("/")
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.headers["User-Agent"]).containsMatch("Cronet/.*")
  }

  @Test
  fun setFollowRedirectsFalse() {
    server.enqueue(MockResponse(code = 302, headers = headersOf("Location", "/b"), body = "A"))
    server.enqueue(MockResponse(body = "B"))
    client = client.newBuilder().followRedirects(false).build()
    val response = client.newCall(Request(server.url("/a"))).execute()
    assertThat(response.code).isEqualTo(302)
    // Cronet doesn't allow reading the body of a redirect response
    assertFailsWith<IllegalStateException> { response.body.string() }
      .also { expected ->
        assertThat(expected.message!!)
          .contains("HttpEngine does not provide bodies of redirect responses")
      }
  }

  @Test
  fun expect100ContinueNonEmptyRequestBody() {
    server.enqueue(MockResponse.Builder().add100Continue().build())
    val request =
      Request.Builder()
        .url(server.url("/"))
        .header("Expect", "100-continue")
        .post("abc".toRequestBody("text/plain".toMediaType()))
        .build()
    executeSynchronously(request).assertCode(200).assertSuccessful()
    assertThat(server.takeRequest().body?.utf8()).isEqualTo("abc")
  }

  @Test
  fun expect100ContinueEmptyRequestBody() {
    server.enqueue(MockResponse())
    val request =
      Request.Builder()
        .url(server.url("/"))
        .header("Expect", "100-continue")
        .post("".toRequestBody("text/plain".toMediaType()))
        .build()
    executeSynchronously(request).assertCode(200).assertSuccessful()
  }

  @Test
  fun expect100ContinueEmptyRequestBody_HTTP2() {
    enableProtocol(Protocol.HTTP_2)
    expect100ContinueEmptyRequestBody()
  }

  @Test
  fun serverRespondsWithUnsolicited100Continue() {
    server.enqueue(MockResponse.Builder().add100Continue().build())
    val request =
      Request(url = server.url("/"), body = "abc".toRequestBody("text/plain".toMediaType()))
    executeSynchronously(request).assertCode(200).assertSuccessful()
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.body?.utf8()).isEqualTo("abc")
  }

  @Test
  fun serverRespondsWithEarlyHintsHttp2() {
    enableProtocol(Protocol.HTTP_2)
    serverRespondsWithEarlyHints()
  }

  @Test
  fun serverRespondsWithEarlyHints() {
    server.enqueue(
      MockResponse.Builder()
        .addInformationalResponse(
          MockResponse(
            code = HTTP_EARLY_HINTS,
            headers = headersOf("Link", "</style.css>; rel=preload; as=style"),
          )
        )
        .build()
    )
    val request =
      Request(url = server.url("/"), body = "abc".toRequestBody("text/plain".toMediaType()))
    executeSynchronously(request).assertCode(200).assertSuccessful()
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.body?.utf8()).isEqualTo("abc")
    assertThat(recordedRequest.headers["Link"]).isNull()
  }

  @Test
  fun serverReturnsMultiple100ContinuesHttp2() {
    enableProtocol(Protocol.HTTP_2)
    serverReturnsMultiple100Continues()
  }

  @Test
  fun serverReturnsMultiple100Continues() {
    server.enqueue(
      MockResponse.Builder().add100Continue().add100Continue().add100Continue().build()
    )

    val request =
      Request(url = server.url("/"), body = "abc".toRequestBody("text/plain".toMediaType()))
    executeSynchronously(request).assertCode(200).assertSuccessful()
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.body?.utf8()).isEqualTo("abc")
  }

  @Test
  fun serverRespondsWithProcessingHttp2() {
    enableProtocol(Protocol.HTTP_2)
    serverRespondsWithProcessing()
  }

  @Test
  fun serverRespondsWithProcessing() {
    server.enqueue(
      MockResponse.Builder().addInformationalResponse(MockResponse(code = HTTP_PROCESSING)).build()
    )
    val request =
      Request(url = server.url("/"), body = "abc".toRequestBody("text/plain".toMediaType()))
    executeSynchronously(request).assertCode(200).assertSuccessful()
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.body?.utf8()).isEqualTo("abc")
  }

  @Test
  fun serverRespondsWithProcessingMultiple() {
    server.enqueue(
      MockResponse.Builder()
        .apply { repeat(10) { addInformationalResponse(MockResponse(code = HTTP_PROCESSING)) } }
        .build()
    )
    val request =
      Request(url = server.url("/"), body = "abc".toRequestBody("text/plain".toMediaType()))
    executeSynchronously(request).assertCode(200).assertSuccessful()
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.body?.utf8()).isEqualTo("abc")
  }

  @Test
  fun serverRespondsWithUnsolicited100Continue_HTTP2() {
    enableProtocol(Protocol.HTTP_2)
    serverRespondsWithUnsolicited100Continue()
  }

  @Test
  fun successfulExpectContinuePermitsConnectionReuse() {
    server.enqueue(MockResponse.Builder().add100Continue().build())
    server.enqueue(MockResponse())
    executeSynchronously(
      Request.Builder()
        .url(server.url("/"))
        .header("Expect", "100-continue")
        .post("abc".toRequestBody("text/plain".toMediaType()))
        .build()
    )
    executeSynchronously(Request(server.url("/")))
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(0)
    assertThat(server.takeRequest().exchangeIndex).isEqualTo(1)
  }

  @Test
  fun successfulExpectContinuePermitsConnectionReuseWithHttp2() {
    enableProtocol(Protocol.HTTP_2)
    successfulExpectContinuePermitsConnectionReuse()
  }

  @Test
  fun serverSendsInvalidResponseHeaders() {
    server.enqueue(MockResponse.Builder().status("HTP/1.1 200 OK").build())
    executeSynchronously("/").assertFailureMatches(".*ERR_INVALID_HTTP_RESPONSE.*")
  }

  @Test
  fun requestHeaderNameWithSpaceForbidden() {
    assertFailsWith<IllegalArgumentException> { Request.Builder().addHeader("a b", "c") }
      .also { expected ->
        assertThat(expected.message).isEqualTo("Unexpected char 0x20 at 1 in header name: a b")
      }
  }

  @Test
  fun requestHeaderNameWithTabForbidden() {
    assertFailsWith<IllegalArgumentException> { Request.Builder().addHeader("a\tb", "c") }
      .also { expected ->
        assertThat(expected.message).isEqualTo("Unexpected char 0x09 at 1 in header name: a\tb")
      }
  }

  @Test
  fun connectFails() {
    server.close()
    executeSynchronously("/").assertFailure(IOException::class.java)
  }

  @Test
  fun uploadBodySmallChunkedEncoding() {
    upload(true, 1048576, 256)
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.bodySize).isEqualTo(1048576)
    assertThat(recordedRequest.chunkSizes).isNotEmpty()
  }

  @Test
  fun uploadBodyEmptyChunkedEncoding() {
    upload(true, 0, 256)
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.bodySize).isEqualTo(0)
    assertThat(recordedRequest.chunkSizes).isEmpty()
  }

  @Test
  fun uploadBodyLargeChunkedEncoding() {
    upload(true, 1048576, 65536)
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.bodySize).isEqualTo(1048576)
    assertThat(recordedRequest.chunkSizes).isNotEmpty()
  }

  @Test
  fun uploadBodySmallFixedLength() {
    upload(false, 1048576, 256)
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.bodySize).isEqualTo(1048576)
    assertThat(recordedRequest.chunkSizes).isNull()
  }

  @Test
  fun uploadBodyLargeFixedLength() {
    upload(false, 1048576, 65536)
    val recordedRequest = server.takeRequest()
    assertThat(recordedRequest.bodySize).isEqualTo(1048576)
    assertThat(recordedRequest.chunkSizes).isNull()
  }

  private fun upload(chunked: Boolean, size: Int, writeSize: Int) {
    server.enqueue(MockResponse())
    executeSynchronously(
      Request(url = server.url("/"), body = requestBody(chunked, size.toLong(), writeSize))
    )
  }

  private fun requestBody(chunked: Boolean, size: Long, writeSize: Int): RequestBody {
    val buffer = ByteArray(writeSize)
    Arrays.fill(buffer, 'x'.code.toByte())
    return object : RequestBody() {
      override fun contentType() = "text/plain; charset=utf-8".toMediaType()

      override fun contentLength(): Long = if (chunked) -1L else size

      override fun writeTo(sink: BufferedSink) {
        var count = 0
        while (count < size) {
          sink.write(buffer, 0, min(size - count, writeSize.toLong()).toInt())
          count += writeSize
        }
      }
    }
  }

  @Test
  fun emptyResponseBody() {
    server.enqueue(MockResponse(headers = headersOf("abc", "def")))
    executeSynchronously("/").assertCode(200).assertHeader("abc", "def").assertBody("")
  }

  @Test
  fun postWithFileNotFound() {
    val called = AtomicInteger(0)
    val body: RequestBody =
      object : RequestBody() {
        override fun contentType(): MediaType = "application/octet-stream".toMediaType()

        override fun writeTo(sink: BufferedSink) {
          called.incrementAndGet()
          throw FileNotFoundException("The file is nowhere to be seen")
        }
      }
    val request = Request(url = server.url("/"), body = body)
    val recordedResponse = executeSynchronously(request)
    assertThat(recordedResponse.failure).isNotNull()
    assertThat(Throwables.getRootCause(recordedResponse.failure!!))
      .isInstanceOf(FileNotFoundException::class.java)
    assertThat(Throwables.getRootCause(recordedResponse.failure))
      .hasMessageThat()
      .isEqualTo("The file is nowhere to be seen")
    assertThat(called.get()).isEqualTo(1)
  }

  @Test
  fun requestBodyThrowsUnrelatedToNetwork() {
    server.enqueue(MockResponse())
    val request =
      Request(
        url = server.url("/"),
        body =
          object : RequestBody() {
            override fun contentType(): MediaType? = null

            override fun writeTo(sink: BufferedSink) {
              sink.flush() // For determinism, always send a partial request to the server.
              throw IOException("boom")
            }
          },
      )
    val recordedResponse = executeSynchronously(request)
    assertThat(recordedResponse.failure).isNotNull()
    assertThat(Throwables.getRootCause(recordedResponse.failure!!))
      .hasMessageThat()
      .isEqualTo("boom")
    assertThat(server.takeRequest().failure).isNotNull()
  }

  @Test
  fun requestBodyThrowsUnrelatedToNetwork_HTTP2() {
    enableProtocol(Protocol.HTTP_2)
    requestBodyThrowsUnrelatedToNetwork()
  }

  @Test
  fun requestBodyThrowsOutOfMemory() {
    server.enqueue(MockResponse())
    val request =
      Request(
        url = server.url("/"),
        body =
          object : RequestBody() {
            override fun contentType(): MediaType? = null

            override fun writeTo(sink: BufferedSink) {
              val reallyBigArray = ByteArray(Int.MAX_VALUE)
              sink.write(reallyBigArray)
            }
          },
      )
    val recordedResponse = executeSynchronously(request)
    assertThat(recordedResponse.failure).isNotNull()
    assertThat(Throwables.getRootCause(recordedResponse.failure!!))
      .isInstanceOf(OutOfMemoryError::class.java)
  }

  @Test
  fun priorResponseBodyNotReadable() {
    server.enqueue(
      MockResponse(
        code = 301,
        headers =
          headersOf(
            "Location",
            "/b",
            "Content-Type",
            "text/plain; charset=UTF-8",
            "Test",
            "Redirect from /a to /b",
          ),
        body = "/a has moved!",
      )
    )
    server.enqueue(MockResponse(body = "this is the redirect target"))

    val call = client.newCall(Request(server.url("/")))
    val response = call.execute()
    assertThat(response.body.string()).isEqualTo("this is the redirect target")
    assertThat(response.priorResponse?.body?.contentType())
      .isEqualTo("text/plain; charset=UTF-8".toMediaType())
    assertFailsWith<IllegalStateException> { response.priorResponse?.body?.string() }
      .also { expected ->
        assertThat(expected.message!!)
          .contains("HttpEngine does not provide bodies of redirect responses")
      }
  }

  protected fun executeSynchronously(path: String, vararg headers: String): RecordedResponse {
    val builder = Request.Builder()
    builder.url(server.url(path))
    var i = 0
    val size = headers.size
    while (i < size) {
      builder.addHeader(headers[i], headers[i + 1])
      i += 2
    }
    return executeSynchronously(builder.build())
  }

  protected fun executeSynchronously(request: Request): RecordedResponse {
    val call = client.newCall(request)
    return try {
      val response = call.execute()
      val bodyString = response.body.string()
      RecordedResponse(request, response, null, bodyString, null)
    } catch (e: IOException) {
      RecordedResponse(request, null, null, null, e)
    }
  }

  private fun enableProtocol(protocol: Protocol) {
    enableTls()
    server.protocols = listOf(protocol, Protocol.HTTP_1_1)
  }

  private fun enableTls() {
    val context = InstrumentationRegistry.getInstrumentation().context
    val certificate =
      context.resources.openRawResource(R.raw.localhost_cert).use { certIs ->
        CertificateFactory.getInstance("X.509").generateCertificate(certIs) as X509Certificate
      }
    val privateKey =
      context.resources.openRawResource(R.raw.localhost_key).use { keyIs ->
        val keySpec = PKCS8EncodedKeySpec(ByteStreams.toByteArray(keyIs))
        KeyFactory.getInstance("RSA").generatePrivate(keySpec)
      }
    val keyPair = KeyPair(certificate.publicKey, privateKey)
    val heldCertificate = HeldCertificate(keyPair, certificate)
    val handshakeCertificates =
      HandshakeCertificates.Builder().heldCertificate(heldCertificate).build()
    server.useHttps(handshakeCertificates.sslSocketFactory())
  }

  private fun gzip(data: Buffer): Buffer {
    val result = Buffer()
    val sink = GzipSink(result).buffer()
    sink.writeAll(data)
    sink.close()
    return result
  }

  private fun gzip(data: String): Buffer {
    val buffer = Buffer()
    buffer.writeUtf8(data)
    return gzip(buffer)
  }

  private fun deflated(data: String): Buffer {
    val result = Buffer()
    val sink = DeflaterSink(result as Sink, Deflater()).buffer()
    sink.writeUtf8(data)
    sink.close()
    return result
  }

  private fun cancelLater(call: Call, delay: Long): Thread {
    val thread =
      object : Thread("canceler") {
        override fun run() {
          try {
            sleep(delay)
          } catch (e: InterruptedException) {
            throw AssertionError()
          }
          call.cancel()
        }
      }
    thread.start()
    return thread
  }

  private inline fun <reified T : Throwable> assertFailsWith(crossinline block: () -> Any?): T =
    assertThrows(T::class.java) { block() }

  companion object {
    private const val HTTP_PROCESSING = 102
    private const val HTTP_EARLY_HINTS = 103
  }
}
