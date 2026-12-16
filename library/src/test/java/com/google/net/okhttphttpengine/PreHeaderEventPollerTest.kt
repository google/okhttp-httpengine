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
  fun testConnectTimeout_shorterPhaseTimeout_doesNotAbortWhileConnecting() {
    val responseInfo = FakeResponseInfo(200)
    val polls = AtomicInteger()
    var producerFuture: Future<*>? = null
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus ->
          val count = polls.incrementAndGet()
          onStatus(UrlRequest.Status.CONNECTING)
          if (count == 3) {
            producerFuture = executor.submit {
              Thread.sleep(10)
              eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
            }
          }
        }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 10.seconds,
        callTimeout = CallTimeout.NONE,
      )

    try {
      // Poller checks status at each phaseTimeout (200ms) while still CONNECTING without aborting
      // on phaseTimeout, then returns the response once it arrives.
      val event = poller.pollNextEvent(200.milliseconds)
      assertThat(event).isEqualTo(Event.ResponseStarted(responseInfo))
      assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(3)
    } finally {
      producerFuture?.get(5, SECONDS)
    }
  }

  @Test
  fun testConnectTimeout_shorterPhaseTimeout_stillEnforcesLongerConnectTimeout() {
    var nowNanos = 0L
    val fakeClock = MonotonicClock { MonotonicTimestamp(nowNanos) }
    val polls = AtomicInteger()
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus ->
          when (polls.incrementAndGet()) {
            1 -> onStatus(UrlRequest.Status.CONNECTING)
            2 -> {
              nowNanos += 200.milliseconds.inWholeNanoseconds
              onStatus(UrlRequest.Status.CONNECTING)
            }
            3 -> {
              nowNanos += 200.milliseconds.inWholeNanoseconds
              onStatus(UrlRequest.Status.CONNECTING)
            }
            else -> {
              nowNanos += 100.milliseconds.inWholeNanoseconds
              onStatus(UrlRequest.Status.CONNECTING)
            }
          }
        }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 500.milliseconds,
        callTimeout = CallTimeout.NONE,
        clock = fakeClock,
      )

    // Polls 1-3 stay within the 500ms connectTimeout; poll 4 hits stageDeadline (500ms) and aborts.
    assertThrows(SocketTimeoutException::class.java) { poller.pollNextEvent(10.milliseconds) }
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(4)
  }

  @Test
  fun testConnectTimeout_shorterPhaseTimeout_slowDnsThenSlowTtfb_switchesToPhaseTimeoutPromptly() {
    val polls = AtomicInteger()
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus ->
          if (polls.incrementAndGet() <= 2) {
            onStatus(UrlRequest.Status.RESOLVING_HOST)
          } else {
            onStatus(UrlRequest.Status.WAITING_FOR_RESPONSE)
          }
        }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 10.seconds,
        callTimeout = CallTimeout.NONE,
      )

    // DNS takes >2x phaseTimeout (20ms), then transitions to WAITING_FOR_RESPONSE with slow TTFB;
    // poller detects the transition on poll 3 and enforces phaseTimeout instead of waiting 10s.
    assertThrows(SocketTimeoutException::class.java) { poller.pollNextEvent(20.milliseconds) }
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(3)
  }

  @Test
  fun testConnectTimeout_shorterPhaseTimeout_stageProgressResetsStageDeadline() {
    val responseInfo = FakeResponseInfo(200)
    var nowNanos = 0L
    val fakeClock = MonotonicClock { MonotonicTimestamp(nowNanos) }
    val polls = AtomicInteger()
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus ->
          when (polls.incrementAndGet()) {
            1 -> onStatus(UrlRequest.Status.RESOLVING_HOST)
            2 -> {
              nowNanos += 300.milliseconds.inWholeNanoseconds
              onStatus(UrlRequest.Status.RESOLVING_HOST)
            }
            3 -> {
              nowNanos += 150.milliseconds.inWholeNanoseconds
              // 450ms in RESOLVING_HOST (< 500ms connectTimeout); advancing to CONNECTING resets
              // stageDeadline to 950ms.
              onStatus(UrlRequest.Status.CONNECTING)
            }
            4 -> {
              nowNanos += 300.milliseconds.inWholeNanoseconds
              // 750ms total (> original 500ms deadline), but only 300ms in CONNECTING.
              onStatus(UrlRequest.Status.CONNECTING)
            }
            else -> {
              nowNanos += 150.milliseconds.inWholeNanoseconds
              onStatus(UrlRequest.Status.WAITING_FOR_RESPONSE)
              eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
            }
          }
        }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 500.milliseconds,
        callTimeout = CallTimeout.NONE,
        clock = fakeClock,
      )

    val event = poller.pollNextEvent(5.milliseconds)
    assertThat(event).isEqualTo(Event.ResponseStarted(responseInfo))
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(5)
  }

  @Test
  fun testConnectTimeout_shorterPhaseTimeout_postConnectTimesOutUsingPhaseTimeout() {
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus -> onStatus(UrlRequest.Status.WAITING_FOR_RESPONSE) }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 10.seconds,
        callTimeout = CallTimeout.NONE,
      )

    // First check at phaseTimeout (30ms) observes WAITING_FOR_RESPONSE and switches directly to
    // phaseTimeout (30ms), timing out promptly rather than waiting connectTimeout (10s).
    assertThrows(SocketTimeoutException::class.java) { poller.pollNextEvent(30.milliseconds) }
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(1)
  }

  @Test
  fun testConnectTimeout_infiniteConnectTimeout_waitsThroughConnectingThenEnforcesPhaseTimeout() {
    val polls = AtomicInteger()
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus ->
          if (polls.incrementAndGet() <= 2) {
            onStatus(UrlRequest.Status.CONNECTING)
          } else {
            onStatus(UrlRequest.Status.WAITING_FOR_RESPONSE)
          }
        }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = Duration.INFINITE,
        callTimeout = CallTimeout.NONE,
      )

    // Polls 1 and 2 see CONNECTING without aborting because connectTimeout is infinite; poll 3
    // sees WAITING_FOR_RESPONSE and enforces phaseTimeout.
    assertThrows(SocketTimeoutException::class.java) { poller.pollNextEvent(25.milliseconds) }
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(3)
  }

  @Test
  fun testConnectTimeout_eventArrivalDuringPreConnect_clearsPreConnectStateForNextCall() {
    val responseInfo = FakeResponseInfo(200)
    var nowNanos = 0L
    val fakeClock = MonotonicClock { MonotonicTimestamp(nowNanos) }
    val polls = AtomicInteger()
    var producerFuture: Future<*>? = null
    val fakeRequest =
      FakeUrlRequestHandle(
        onGetStatus = { onStatus ->
          when (polls.incrementAndGet()) {
            1 -> {
              onStatus(UrlRequest.Status.CONNECTING)
              producerFuture = executor.submit {
                Thread.sleep(10)
                eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
              }
            }
            2 -> {
              // Advance well past Call 1's 10s connectTimeout; stale state from Call 1 must have
              // been cleared when the event arrived, so this check starts a fresh stage deadline.
              nowNanos += 15.seconds.inWholeNanoseconds
              onStatus(UrlRequest.Status.CONNECTING)
            }
            else -> {
              nowNanos += 20.milliseconds.inWholeNanoseconds
              onStatus(UrlRequest.Status.WAITING_FOR_RESPONSE)
            }
          }
        }
      )
    val poller =
      PreHeaderEventPoller(
        urlRequest = fakeRequest,
        eventQueue = eventQueue,
        connectTimeout = 10.seconds,
        callTimeout = CallTimeout.NONE,
        clock = fakeClock,
      )

    try {
      // Call 1 observes CONNECTING, then receives an event and clears pre-connect state.
      assertThat(poller.pollNextEvent(200.milliseconds))
        .isEqualTo(Event.ResponseStarted(responseInfo))
      assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(1)
    } finally {
      producerFuture?.get(5, SECONDS)
    }

    // Call 2 must not time out immediately on poll 2 from Call 1's stale CONNECTING deadline; it
    // records CONNECTING fresh on poll 2, then sees WAITING_FOR_RESPONSE on poll 3 and times out
    // on phaseTimeout.
    assertThrows(SocketTimeoutException::class.java) { poller.pollNextEvent(25.milliseconds) }
    assertThat(fakeRequest.statusQueryCount.get()).isEqualTo(3)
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
