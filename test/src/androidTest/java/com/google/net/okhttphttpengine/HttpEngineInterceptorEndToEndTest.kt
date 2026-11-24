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

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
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
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.CacheControl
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
import okhttp3.ResponseBody.Companion.toResponseBody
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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HttpEngineInterceptorEndToEndTest {

  @get:Rule val requiresHttpEngine = RequiresHttpEngineRule()

  @get:Rule val server = MockWebServer()

  private lateinit var underTest: HttpEngineInterceptor

  @Before
  fun setUp() {
    underTest = HttpEngineInterceptor()
  }

  @Test
  fun testBuilder_worksEndToEnd() {
    server.dispatcher = ECHO_RESPONSE_DISPATCHER

    assertEchoRequest(
      Request.Builder().get().url(server.url("/google")).build(),
      ByteArray(0),
      HttpEngineInterceptor.Builder().build(),
    )
  }

  @Test
  fun testIntercept_usesExpectedTransportForDeviceSdk() {
    val httpEngineAvailable = TestUtils.isHttpEngineAvailable()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      assertThat(httpEngineAvailable).isTrue()
    } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
      assertThat(httpEngineAvailable).isFalse()
    }

    val downstreamInterceptorCalls = AtomicInteger()
    val networkInterceptorCalls = AtomicInteger()
    val client =
      OkHttpClient.Builder()
        .addInterceptor(underTest)
        .addInterceptor { chain ->
          downstreamInterceptorCalls.incrementAndGet()
          chain.proceed(chain.request())
        }
        .addNetworkInterceptor { chain ->
          networkInterceptorCalls.incrementAndGet()
          chain.proceed(chain.request())
        }
        .build()

    repeat(2) { i ->
      server.enqueue(MockResponse().setBody("response-$i"))
      client.newCall(Request.Builder().url(server.url("/path-$i")).build()).execute().use { response
        ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("response-$i")
        if (httpEngineAvailable) {
          assertThat(response.networkResponse).isNull()
        } else {
          assertThat(response.networkResponse).isNotNull()
        }
      }
      val recordedRequest = server.takeRequest()
      if (httpEngineAvailable) {
        assertThat(recordedRequest.getHeader("User-Agent")).containsMatch("Cronet/.*")
      } else {
        assertThat(recordedRequest.getHeader("User-Agent")).containsMatch("okhttp/.*")
      }
    }

    if (httpEngineAvailable) {
      assertThat(downstreamInterceptorCalls.get()).isEqualTo(0)
      assertThat(networkInterceptorCalls.get()).isEqualTo(0)
    } else {
      assertThat(downstreamInterceptorCalls.get()).isEqualTo(2)
      assertThat(networkInterceptorCalls.get()).isEqualTo(2)
    }
  }

  @Test
  fun testIntercept_fallbackReturnsDownstreamInterceptorResponseVerbatim() {
    val httpEngineAvailable = TestUtils.isHttpEngineAvailable()
    val downstreamCalls = AtomicInteger()
    server.enqueue(MockResponse().setBody("server-body"))

    val client =
      OkHttpClient.Builder()
        .addInterceptor(HttpEngineInterceptor.Builder().build())
        .addInterceptor { chain ->
          downstreamCalls.incrementAndGet()
          Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(299)
            .message("From downstream")
            .body("downstream-body".toResponseBody(UTF_8_TEXT))
            .build()
        }
        .build()

    client.newCall(Request.Builder().url(server.url("/test")).build()).execute().use { response ->
      if (httpEngineAvailable) {
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("server-body")
        assertThat(downstreamCalls.get()).isEqualTo(0)
      } else {
        assertThat(response.code).isEqualTo(299)
        assertThat(response.body.string()).isEqualTo("downstream-body")
        assertThat(downstreamCalls.get()).isEqualTo(1)
        assertThat(server.requestCount).isEqualTo(0)
      }
    }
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
  @RequiresHttpEngine("Asserts HttpEngineTimeoutException on stalled upload")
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
      assertThrows(HttpEngineTimeoutException::class.java) { client.newCall(request).execute() }
      assertThat(Thread.currentThread().isInterrupted).isFalse()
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
  fun testOnIntercept_receivesChainAndDefaultUseHttpEngine() {
    val httpEngineAvailable = TestUtils.isHttpEngineAvailable()
    server.enqueue(MockResponse().setBody("ok"))

    val seenUseHttpEngine = mutableListOf<Boolean>()
    val seenReasons = AtomicReference<Set<UnsupportedReason>>()
    val seenUpstreamHeader = AtomicReference<String>()
    val seenReadTimeout = AtomicInteger()
    val seenCall = AtomicReference<Call>()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          seenUseHttpEngine.add(interception.useHttpEngine)
          seenReasons.set(interception.unsupportedReasons)
          seenUpstreamHeader.set(interception.chain.request().header("X-Upstream"))
          seenReadTimeout.set(interception.chain.readTimeoutMillis())
          seenCall.set(interception.chain.call())
        }
        .build()

    val client =
      OkHttpClient.Builder()
        .readTimeout(12_345, MILLISECONDS)
        .addInterceptor { chain ->
          chain.proceed(chain.request().newBuilder().header("X-Upstream", "from-upstream").build())
        }
        .addInterceptor(interceptor)
        .build()

    val call = client.newCall(Request.Builder().url(server.url("/inspect")).build())
    call.execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("ok")
    }

    assertThat(seenUseHttpEngine).containsExactly(httpEngineAvailable)
    if (httpEngineAvailable) {
      assertThat(seenReasons.get()).isEmpty()
    } else {
      assertThat(seenReasons.get().single())
        .isInstanceOf(UnsupportedReason.HttpEngineUnavailable::class.java)
    }
    assertThat(seenUpstreamHeader.get()).isEqualTo("from-upstream")
    assertThat(seenReadTimeout.get()).isEqualTo(12_345)
    assertThat(seenCall.get()).isSameInstanceAs(call)

    val recordedRequest = server.takeRequest()
    if (httpEngineAvailable) {
      assertThat(recordedRequest.getHeader("User-Agent")).containsMatch("Cronet/.*")
    } else {
      assertThat(recordedRequest.getHeader("User-Agent")).containsMatch("okhttp/.*")
    }
  }

  @Test
  fun testOnIntercept_overrideUseHttpEngineFalse_fallsBackToOkHttp() {
    val httpEngineAvailable = TestUtils.isHttpEngineAvailable()
    server.enqueue(MockResponse().setBody("fallback-ok"))

    val observedInitial = AtomicReference<Boolean>()
    val downstreamCalls = AtomicInteger()
    val networkCalls = AtomicInteger()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitial.set(interception.useHttpEngine)
          interception.useHttpEngine = false
        }
        .build()

    val client =
      OkHttpClient.Builder()
        .addInterceptor(interceptor)
        .addInterceptor { chain ->
          downstreamCalls.incrementAndGet()
          chain.proceed(chain.request())
        }
        .addNetworkInterceptor { chain ->
          networkCalls.incrementAndGet()
          chain.proceed(chain.request())
        }
        .build()

    client.newCall(Request.Builder().url(server.url("/fallback")).build()).execute().use { response
      ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("fallback-ok")
      assertThat(response.networkResponse).isNotNull()
    }

    assertThat(observedInitial.get()).isEqualTo(httpEngineAvailable)
    assertThat(downstreamCalls.get()).isEqualTo(1)
    assertThat(networkCalls.get()).isEqualTo(1)
    assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch("okhttp/.*")
  }

  @Test
  fun testOnIntercept_selectivePerCallOverride() {
    val httpEngineAvailable = TestUtils.isHttpEngineAvailable()
    server.enqueue(MockResponse().setBody("default-response"))
    server.enqueue(MockResponse().setBody("okhttp-response"))

    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          if (interception.chain.request().url.encodedPath == "/force-okhttp") {
            interception.useHttpEngine = false
          }
        }
        .build()

    val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

    client.newCall(Request.Builder().url(server.url("/default")).build()).execute().use { response
      ->
      assertThat(response.body.string()).isEqualTo("default-response")
    }
    val defaultReq = server.takeRequest()
    if (httpEngineAvailable) {
      assertThat(defaultReq.getHeader("User-Agent")).containsMatch("Cronet/.*")
    } else {
      assertThat(defaultReq.getHeader("User-Agent")).containsMatch("okhttp/.*")
    }

    client.newCall(Request.Builder().url(server.url("/force-okhttp")).build()).execute().use {
      response ->
      assertThat(response.body.string()).isEqualTo("okhttp-response")
      assertThat(response.networkResponse).isNotNull()
    }
    assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch("okhttp/.*")
  }

  @Test
  fun testOnIntercept_overrideUseHttpEngineTrue_respectsDeviceAvailability() {
    val httpEngineAvailable = TestUtils.isHttpEngineAvailable()
    val downstreamCalls = AtomicInteger()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception -> interception.useHttpEngine = true }
        .build()
    val client =
      OkHttpClient.Builder()
        .addInterceptor(interceptor)
        .addInterceptor { chain ->
          downstreamCalls.incrementAndGet()
          chain.proceed(chain.request())
        }
        .build()

    if (httpEngineAvailable) {
      server.enqueue(MockResponse().setBody("httpengine-ok"))
      client.newCall(Request.Builder().url(server.url("/forced")).build()).execute().use { response
        ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("httpengine-ok")
        assertThat(response.networkResponse).isNull()
      }
      assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch("Cronet/.*")
      assertThat(downstreamCalls.get()).isEqualTo(0)
    } else {
      val thrown =
        assertThrows(UnsupportedOperationException::class.java) {
          client.newCall(Request.Builder().url(server.url("/forced")).build()).execute()
        }
      assertThat(thrown).hasMessageThat().contains("HttpEngine")
      assertThat(downstreamCalls.get()).isEqualTo(0)
      assertThat(server.requestCount).isEqualTo(0)
    }
  }

  @Test
  fun testOnIntercept_calledOnceAcrossRedirects() {
    server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/b"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("done"))

    val seenPaths = mutableListOf<String>()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          seenPaths.add(interception.chain.request().url.encodedPath)
        }
        .build()
    val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

    client.newCall(Request.Builder().url(server.url("/a")).build()).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("done")
    }

    assertThat(seenPaths).containsExactly("/a")
    assertThat(server.requestCount).isEqualTo(2)
  }

  @Test
  fun testOnIntercept_exceptionPropagatesFromExecute() {
    val expected = IOException("blocked by callback")
    val downstreamCalls = AtomicInteger()
    val interceptor = HttpEngineInterceptor.Builder().setOnIntercept { throw expected }.build()
    val client =
      OkHttpClient.Builder()
        .addInterceptor(interceptor)
        .addInterceptor { chain ->
          downstreamCalls.incrementAndGet()
          chain.proceed(chain.request())
        }
        .build()

    val thrown =
      assertThrows(IOException::class.java) {
        client.newCall(Request.Builder().url(server.url("/fail")).build()).execute()
      }

    assertThat(thrown).isSameInstanceAs(expected)
    assertThat(downstreamCalls.get()).isEqualTo(0)
    assertThat(server.requestCount).isEqualTo(0)
  }

  @Test
  fun testOnIntercept_builderReuseAndReset() {
    server.enqueue(MockResponse().setBody("first"))
    server.enqueue(MockResponse().setBody("second"))
    server.enqueue(MockResponse().setBody("third"))

    val builder = HttpEngineInterceptor.Builder()
    val firstCalls = AtomicInteger()
    val secondCalls = AtomicInteger()

    val first = builder.setOnIntercept { firstCalls.incrementAndGet() }.build()
    val second = builder.setOnIntercept { secondCalls.incrementAndGet() }.build()
    val reset = builder.setOnIntercept().build()

    OkHttpClient.Builder()
      .addInterceptor(first)
      .build()
      .newCall(Request.Builder().url(server.url("/1")).build())
      .execute()
      .use { assertThat(it.body.string()).isEqualTo("first") }
    OkHttpClient.Builder()
      .addInterceptor(second)
      .build()
      .newCall(Request.Builder().url(server.url("/2")).build())
      .execute()
      .use { assertThat(it.body.string()).isEqualTo("second") }
    OkHttpClient.Builder()
      .addInterceptor(reset)
      .build()
      .newCall(Request.Builder().url(server.url("/3")).build())
      .execute()
      .use { assertThat(it.body.string()).isEqualTo("third") }

    assertThat(firstCalls.get()).isEqualTo(1)
    assertThat(secondCalls.get()).isEqualTo(1)
  }

  @Test
  fun testAutoFallback_authenticator_handles401WithOkHttp() {
    server.enqueue(
      MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=\"test\"")
    )
    server.enqueue(MockResponse().setResponseCode(200).setBody("authenticated"))

    val observedInitial = AtomicReference<Boolean>()
    val observedReasons = AtomicReference<Set<UnsupportedReason>>()
    val downstreamCalls = AtomicInteger()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitial.set(interception.useHttpEngine)
          observedReasons.set(interception.unsupportedReasons)
        }
        .build()
    val client =
      OkHttpClient.Builder()
        .authenticator(
          Authenticator { _, response ->
            response.request.newBuilder().header("Authorization", "Bearer token").build()
          }
        )
        .addInterceptor(interceptor)
        .addInterceptor { chain ->
          downstreamCalls.incrementAndGet()
          chain.proceed(chain.request())
        }
        .build()

    client.newCall(Request.Builder().url(server.url("/secret")).build()).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("authenticated")
      assertThat(response.networkResponse).isNotNull()
    }

    assertThat(observedInitial.get()).isFalse()
    assertThat(observedReasons.get().map { it.javaClass })
      .containsExactlyElementsIn(
        expectedUnsupportedReasonClasses(UnsupportedReason.CustomAuthenticator::class.java)
      )
    assertThat(downstreamCalls.get()).isEqualTo(1)
    assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch("okhttp/.*")
    val retried = server.takeRequest()
    assertThat(retried.getHeader("Authorization")).isEqualTo("Bearer token")
    assertThat(retried.getHeader("User-Agent")).containsMatch("okhttp/.*")
  }

  @Test
  fun testAutoFallback_cache_servesCachedResponseFromOkHttp() {
    server.enqueue(
      MockResponse().addHeader("Cache-Control", "max-age=60").setBody("cached-payload")
    )

    val cacheDir =
      File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "okhttp_httpengine_e2e_cache_${System.nanoTime()}",
      )
    val observedInitial = mutableListOf<Boolean>()
    val observedReasons = mutableListOf<Set<UnsupportedReason>>()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitial.add(interception.useHttpEngine)
          observedReasons.add(interception.unsupportedReasons)
        }
        .build()

    try {
      Cache(cacheDir, 1024L * 1024L).use { cache ->
        val client = OkHttpClient.Builder().cache(cache).addInterceptor(interceptor).build()
        val request = Request.Builder().url(server.url("/cacheable")).build()

        client.newCall(request).execute().use { first ->
          assertThat(first.code).isEqualTo(200)
          assertThat(first.body.string()).isEqualTo("cached-payload")
          assertThat(first.networkResponse).isNotNull()
        }
        client.newCall(request).execute().use { second ->
          assertThat(second.code).isEqualTo(200)
          assertThat(second.body.string()).isEqualTo("cached-payload")
          assertThat(second.cacheResponse).isNotNull()
          assertThat(second.networkResponse).isNull()
        }
      }
    } finally {
      cacheDir.deleteRecursively()
    }

    assertThat(observedInitial).containsExactly(false, false)
    val expectedCacheClasses =
      expectedUnsupportedReasonClasses(UnsupportedReason.CacheConfigured::class.java)
    assertThat(observedReasons[0].map { it.javaClass })
      .containsExactlyElementsIn(expectedCacheClasses)
    assertThat(observedReasons[1].map { it.javaClass })
      .containsExactlyElementsIn(expectedCacheClasses)
    assertThat(server.requestCount).isEqualTo(1)
    assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch("okhttp/.*")
  }

  @Test
  fun testAutoFallback_onlyIfCached_returns504WithoutNetworkRequest() {
    server.enqueue(MockResponse().setBody("should-not-be-fetched"))
    val observedInitial = AtomicReference<Boolean>()
    val observedReasons = AtomicReference<Set<UnsupportedReason>>()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitial.set(interception.useHttpEngine)
          observedReasons.set(interception.unsupportedReasons)
        }
        .build()
    val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
    val request =
      Request.Builder().url(server.url("/offline")).cacheControl(CacheControl.FORCE_CACHE).build()

    client.newCall(request).execute().use { response -> assertThat(response.code).isEqualTo(504) }

    assertThat(observedInitial.get()).isFalse()
    assertThat(observedReasons.get().map { it.javaClass })
      .containsExactlyElementsIn(
        expectedUnsupportedReasonClasses(UnsupportedReason.OnlyIfCachedRequest::class.java)
      )
    assertThat(server.requestCount).isEqualTo(0)
  }

  @Test
  fun testAutoFallback_acceptEncodingHeader_sentByOkHttp() {
    server.enqueue(MockResponse().setBody("raw-identity"))
    val observedInitial = AtomicReference<Boolean>()
    val observedReasons = AtomicReference<Set<UnsupportedReason>>()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitial.set(interception.useHttpEngine)
          observedReasons.set(interception.unsupportedReasons)
        }
        .build()
    val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
    val request =
      Request.Builder().url(server.url("/encoded")).header("Accept-Encoding", "identity").build()

    client.newCall(request).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("raw-identity")
      assertThat(response.networkResponse).isNotNull()
    }

    assertThat(observedInitial.get()).isFalse()
    assertThat(observedReasons.get().map { it.javaClass })
      .containsExactlyElementsIn(
        expectedUnsupportedReasonClasses(UnsupportedReason.ExplicitAcceptEncodingHeader::class.java)
      )
    val recorded = server.takeRequest()
    assertThat(recorded.getHeader("User-Agent")).containsMatch("okhttp/.*")
    assertThat(recorded.getHeader("Accept-Encoding")).isEqualTo("identity")
  }

  @Test
  @RequiresHttpEngine("Tests forcing HttpEngine when an unsupported feature triggers fallback")
  fun testAutoFallback_unsupportedFeature_overrideToTrueUsesHttpEngine() {
    server.enqueue(MockResponse().setBody("forced-httpengine"))
    val observedInitial = AtomicReference<Boolean>()
    val observedReasons = AtomicReference<Set<UnsupportedReason>>()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitial.set(interception.useHttpEngine)
          observedReasons.set(interception.unsupportedReasons)
          interception.useHttpEngine = true
        }
        .build()
    val client =
      OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor(interceptor).build()

    client.newCall(Request.Builder().url(server.url("/forced")).build()).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("forced-httpengine")
      assertThat(response.networkResponse).isNull()
    }

    assertThat(observedInitial.get()).isFalse()
    assertThat(observedReasons.get().single())
      .isInstanceOf(UnsupportedReason.RetryOnConnectionFailureDisabled::class.java)
    assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch("Cronet/.*")
  }

  @Test
  fun testAutoFallback_eventListener_staysOnHttpEngine() {
    val httpEngineAvailable = TestUtils.isHttpEngineAvailable()
    server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/auth"))
    server.enqueue(MockResponse().setResponseCode(401).setBody("expired"))
    server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))

    val observedInitial = mutableListOf<Boolean>()
    val observedReasons = mutableListOf<Set<UnsupportedReason>>()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitial.add(interception.useHttpEngine)
          observedReasons.add(interception.unsupportedReasons)
        }
        .build()
    val client =
      OkHttpClient.Builder()
        .eventListener(object : EventListener() {})
        .addInterceptor { chain ->
          val firstResponse = chain.proceed(chain.request())
          if (firstResponse.code == 401) {
            firstResponse.close()
            chain.proceed(
              chain.request().newBuilder().header("Authorization", "Bearer fresh").build()
            )
          } else {
            firstResponse
          }
        }
        .addInterceptor(interceptor)
        .build()

    client.newCall(Request.Builder().url(server.url("/start")).build()).execute().use { response ->
      assertThat(response.code).isEqualTo(200)
      assertThat(response.body.string()).isEqualTo("ok")
      if (httpEngineAvailable) {
        assertThat(response.networkResponse).isNull()
      } else {
        assertThat(response.networkResponse).isNotNull()
      }
    }

    assertThat(observedInitial).containsExactly(httpEngineAvailable, httpEngineAvailable)
    val expectedClasses = expectedUnsupportedReasonClasses()
    assertThat(observedReasons[0].map { it.javaClass }).containsExactlyElementsIn(expectedClasses)
    assertThat(observedReasons[1].map { it.javaClass }).containsExactlyElementsIn(expectedClasses)
    val expectedUserAgent = if (httpEngineAvailable) "Cronet/.*" else "okhttp/.*"
    assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch(expectedUserAgent)
    assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch(expectedUserAgent)
    assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch(expectedUserAgent)
  }

  @Test
  fun testOnIntercept_logToLogcat_executesNormallyForSupportedAndFallbackCalls() {
    val httpEngineAvailable = TestUtils.isHttpEngineAvailable()
    val expectedDefaultUserAgent = if (httpEngineAvailable) "Cronet/.*" else "okhttp/.*"
    val interceptor =
      HttpEngineInterceptor.Builder().setOnIntercept(InterceptionLogger::logToLogcat).build()

    server.enqueue(MockResponse().setBody("supported-ok"))
    val supportedClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
    supportedClient
      .newCall(Request.Builder().url(server.url("/logged?foo=bar")).build())
      .execute()
      .use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("supported-ok")
      }
    assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch(expectedDefaultUserAgent)

    server.enqueue(MockResponse().setBody("fallback-ok"))
    val fallbackClient =
      OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor(interceptor).build()
    fallbackClient
      .newCall(Request.Builder().url(server.url("/fallback?baz=qux")).build())
      .execute()
      .use { response ->
        assertThat(response.code).isEqualTo(200)
        assertThat(response.body.string()).isEqualTo("fallback-ok")
        assertThat(response.networkResponse).isNotNull()
      }
    assertThat(server.takeRequest().getHeader("User-Agent")).containsMatch("okhttp/.*")
  }

  private fun expectedUnsupportedReasonClasses(
    vararg featureClasses: Class<out UnsupportedReason>
  ): Set<Class<out UnsupportedReason>> = buildSet {
    if (!TestUtils.isHttpEngineAvailable()) {
      add(UnsupportedReason.HttpEngineUnavailable::class.java)
    }
    addAll(featureClasses)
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
