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

import android.net.http.HeaderBlock
import android.net.http.HttpException
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.mockito.Mockito.mock

@RunWith(AndroidJUnit4::class)
@RequiresHttpEngine("Directly uses android.net.http.UrlRequest.Status and UrlResponseInfo")
class PreHeaderEventPollerTest {

  @get:Rule val requiresHttpEngine = RequiresHttpEngineRule()

  @get:Rule val globalTimeout = Timeout.seconds(10)

  private lateinit var executor: ExecutorService
  private lateinit var eventQueue: CallbackEventQueue

  @Before
  fun setUp() {
    executor = Executors.newSingleThreadExecutor()
    eventQueue = CallbackEventQueue()
  }

  @After
  fun tearDown() {
    if (::executor.isInitialized) {
      executor.shutdownNow()
    }
  }

  @Test
  fun testConnectTimeout_stuckInConnectingStatus_timesOut() {
    val fakeRequest =
      FakeUrlRequestHandle(onGetStatus = { onStatus -> onStatus(UrlRequest.Status.CONNECTING) })
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 50.milliseconds,
        callTimeout = CallTimeout.NONE,
      )

    assertThrows(SocketTimeoutException::class.java) { poller.pollNextEvent(10.seconds) }
    // First check records CONNECTING; second check after another connectTimeout confirms it
    // remained in the same stage and aborts.
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(2)
  }

  @Test
  fun testConnectTimeout_stuckInPreConnectStatuses_timesOut() {
    val preConnectStatuses =
      listOf(
        UrlRequest.Status.IDLE,
        UrlRequest.Status.WAITING_FOR_STALLED_SOCKET_POOL,
        UrlRequest.Status.WAITING_FOR_AVAILABLE_SOCKET,
        UrlRequest.Status.WAITING_FOR_DELEGATE,
        UrlRequest.Status.WAITING_FOR_CACHE,
        UrlRequest.Status.DOWNLOADING_PAC_FILE,
        UrlRequest.Status.RESOLVING_PROXY_FOR_URL,
        UrlRequest.Status.RESOLVING_HOST_IN_PAC_FILE,
        UrlRequest.Status.ESTABLISHING_PROXY_TUNNEL,
        UrlRequest.Status.RESOLVING_HOST,
        UrlRequest.Status.CONNECTING,
        UrlRequest.Status.SSL_HANDSHAKE,
      )
    for (status in preConnectStatuses) {
      val queue = CallbackEventQueue()
      val fakeRequest = FakeUrlRequestHandle(onGetStatus = { onStatus -> onStatus(status) })
      val poller =
        PreHeaderEventPoller(
          urlRequest = fakeRequest,
          eventQueue = queue,
          connectTimeout = 20.milliseconds,
          callTimeout = CallTimeout.NONE,
        )

      assertThrows(SocketTimeoutException::class.java) { poller.pollNextEvent(10.seconds) }
      assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(2)
    }
  }

  @Test
  fun testConnectTimeout_statusChangesAcrossStages_resetsTimeoutPerStage() {
    val responseInfo = FakeResponseInfo(200)
    val stages =
      listOf(
        UrlRequest.Status.RESOLVING_HOST,
        UrlRequest.Status.CONNECTING,
        UrlRequest.Status.SSL_HANDSHAKE,
      )
    var producerFuture: Future<*>? = null
    val queryIndex = AtomicInteger()
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus ->
          val index = queryIndex.getAndIncrement()
          onStatus(stages.getOrElse(index) { stages.last() })
          if (index == stages.lastIndex) {
            producerFuture = executor.submit {
              Thread.sleep(15)
              eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
            }
          }
        }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 200.milliseconds,
        callTimeout = CallTimeout.NONE,
      )

    try {
      val event = poller.pollNextEvent(10.seconds)
      assertThat(event).isEqualTo(Event.ResponseStarted(responseInfo))
      assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(3)
    } finally {
      producerFuture?.get(5, SECONDS)
    }
  }

  @Test
  fun testConnectTimeout_statusChangesThenStalls_timesOutOnStalledStage() {
    val stages =
      listOf(
        UrlRequest.Status.RESOLVING_HOST,
        UrlRequest.Status.CONNECTING,
        UrlRequest.Status.CONNECTING,
      )
    val queryIndex = AtomicInteger()
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus -> onStatus(stages[queryIndex.getAndIncrement()]) }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 25.milliseconds,
        callTimeout = CallTimeout.NONE,
      )

    assertThrows(SocketTimeoutException::class.java) { poller.pollNextEvent(10.seconds) }
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(3)
  }

  @Test
  fun testConnectTimeout_postConnectStatuses_doNotTriggerConnectTimeout() {
    val postConnectStatuses =
      listOf(
        UrlRequest.Status.SENDING_REQUEST,
        UrlRequest.Status.WAITING_FOR_RESPONSE,
        UrlRequest.Status.READING_RESPONSE,
      )
    for (status in postConnectStatuses) {
      val queue = CallbackEventQueue()
      val responseInfo = FakeResponseInfo(200)
      var producerFuture: Future<*>? = null
      val fakeRequest =
        FakeUrlRequestHandle(
          onGetStatus = { onStatus ->
            onStatus(status)
            producerFuture = executor.submit {
              Thread.sleep(30)
              queue.onResponseStarted(dummyUrlRequest, responseInfo)
            }
          }
        )
      val poller =
        PreHeaderEventPoller(
          urlRequest = fakeRequest,
          eventQueue = queue,
          connectTimeout = 30.milliseconds,
          callTimeout = CallTimeout.NONE,
        )

      try {
        val event = poller.pollNextEvent(10.seconds)
        assertThat(event).isEqualTo(Event.ResponseStarted(responseInfo))
        assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(1)
      } finally {
        producerFuture?.get(5, SECONDS)
      }
    }
  }

  @Test
  fun testConnectTimeout_fastResponse_neverQueriesStatus() {
    val fakeRequest = FakeUrlRequestHandle()
    val responseInfo = FakeResponseInfo(200)
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 50.milliseconds,
        callTimeout = CallTimeout.NONE,
      )

    val event = poller.pollNextEvent(10.seconds)
    assertThat(event).isEqualTo(Event.ResponseStarted(responseInfo))
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(0)
  }

  @Test
  fun testConnectTimeout_invalidStatus_waitsForTerminalEventInsteadOfTimeout() {
    val httpException = HttpException("connection refused", null)
    var producerFuture: Future<*>? = null
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus ->
          onStatus(UrlRequest.Status.INVALID)
          producerFuture = executor.submit {
            Thread.sleep(20)
            eventQueue.onFailed(dummyUrlRequest, null, httpException)
          }
        }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 40.milliseconds,
        callTimeout = CallTimeout.NONE,
      )

    try {
      val event = poller.pollNextEvent(10.seconds)
      assertThat(event).isEqualTo(Event.Failed(httpException))
    } finally {
      producerFuture?.get(5, SECONDS)
    }
  }

  @Test
  fun testConnectTimeout_infinitePhaseTimeoutWithFiniteConnectTimeout_timesOutWhenConnecting() {
    val fakeRequest =
      FakeUrlRequestHandle(onGetStatus = { onStatus -> onStatus(UrlRequest.Status.CONNECTING) })
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 40.milliseconds,
        callTimeout = CallTimeout.NONE,
      )

    assertThrows(SocketTimeoutException::class.java) { poller.pollNextEvent(Duration.INFINITE) }
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(2)
  }

  @Test
  fun testConnectTimeout_infinitePhaseTimeoutWithFiniteConnectTimeout_succeedsOnceConnected() {
    val responseInfo = FakeResponseInfo(200)
    var producerFuture: Future<*>? = null
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus ->
          onStatus(UrlRequest.Status.WAITING_FOR_RESPONSE)
          producerFuture = executor.submit {
            Thread.sleep(60)
            eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
          }
        }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 30.milliseconds,
        callTimeout = CallTimeout.NONE,
      )

    try {
      val event = poller.pollNextEvent(Duration.INFINITE)
      assertThat(event).isEqualTo(Event.ResponseStarted(responseInfo))
      assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(1)
    } finally {
      producerFuture?.get(5, SECONDS)
    }
  }

  @Test
  fun testConnectTimeout_shorterCallTimeoutWinsWithoutQueryingStatus() {
    val call = newCall()
    call.timeout().timeout(40, MILLISECONDS)
    val fakeRequest =
      FakeUrlRequestHandle(onGetStatus = { onStatus -> onStatus(UrlRequest.Status.CONNECTING) })
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 10.seconds,
        callTimeout = CallTimeout.from(call),
      )

    val thrown =
      assertThrows(InterruptedIOException::class.java) { poller.pollNextEvent(10.seconds) }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(0)
  }

  @Test
  fun testConnectTimeout_postConnectStatusPersistsAcrossCalls() {
    val responseInfo = FakeResponseInfo(200)
    var producerFuture: Future<*>? = null
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus ->
          onStatus(UrlRequest.Status.SENDING_REQUEST)
          producerFuture = executor.submit {
            Thread.sleep(10)
            eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
          }
        }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 25.milliseconds,
        callTimeout = CallTimeout.NONE,
      )

    try {
      // First call observes SENDING_REQUEST and transitions into post-connect mode.
      assertThat(poller.pollNextEvent(10.seconds)).isEqualTo(Event.ResponseStarted(responseInfo))
      assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(1)
    } finally {
      producerFuture?.get(5, SECONDS)
    }

    // Subsequent calls remember the post-connect status and enforce phaseTimeout directly without
    // querying getStatus() again.
    assertThrows(SocketTimeoutException::class.java) { poller.pollNextEvent(25.milliseconds) }
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(1)
  }

  private fun newCall() =
    OkHttpClient().newCall(Request.Builder().url("https://example.test/path").build())

  private class FakeUrlRequestHandle(
    private val onGetStatus: ((Int) -> Unit) -> Unit = {
      it(UrlRequest.Status.WAITING_FOR_RESPONSE)
    }
  ) : UrlRequestHandle {
    val statusQueryCount = AtomicInteger()

    override fun read(buffer: ByteBuffer) {}

    override fun cancel() {}

    override fun getStatus(onStatus: (Int) -> Unit) {
      statusQueryCount.incrementAndGet()
      onGetStatus(onStatus)
    }
  }

  private class FakeResponseInfo(private val statusCode: Int) : UrlResponseInfo() {
    override fun getUrl(): String = "https://example.test"

    override fun getUrlChain(): List<String> = listOf("https://example.test")

    override fun getHttpStatusCode(): Int = statusCode

    override fun getHttpStatusText(): String = "OK"

    override fun getHeaders(): HeaderBlock =
      object : HeaderBlock() {
        override fun getAsList(): List<Map.Entry<String, String>> = emptyList()

        override fun getAsMap(): Map<String, List<String>> = emptyMap()
      }

    override fun wasCached(): Boolean = false

    override fun getNegotiatedProtocol(): String = "h2"

    override fun getReceivedByteCount(): Long = 0
  }

  companion object {
    // Lazy so loading PreHeaderEventPollerTest on devices without HttpEngine does not initialize
    // android.net.http.UrlRequest before RequiresHttpEngineRule skips the test.
    private val dummyUrlRequest: UrlRequest by lazy { mock(UrlRequest::class.java) }
  }
}
