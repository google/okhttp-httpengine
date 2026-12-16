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
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Timeout
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CallTimeoutTest {

  private val client = OkHttpClient()
  private val request = Request.Builder().url("https://example.test/path").build()

  @Test
  fun testComputeDeadline_noTimeoutOrDeadline_returnsNull() {
    val timeout = Timeout()
    assertThat(CallTimeout.computeDeadline(timeout, now = MonotonicTimestamp(1_000L))).isNull()
  }

  @Test
  fun testComputeDeadline_timeoutOnly_returnsNowPlusTimeout() {
    val timeout = Timeout().timeout(250, MILLISECONDS)
    val now = MonotonicTimestamp(1_000L)
    assertThat(CallTimeout.computeDeadline(timeout, now)).isEqualTo(now + 250.milliseconds)
  }

  @Test
  fun testComputeDeadline_deadlineOnly_returnsDeadline() {
    val timeout = Timeout().deadlineNanoTime(5_000L)
    assertThat(CallTimeout.computeDeadline(timeout, now = MonotonicTimestamp(1_000L)))
      .isEqualTo(MonotonicTimestamp(5_000L))
  }

  @Test
  fun testComputeDeadline_bothSet_returnsEarlier() {
    val now = MonotonicTimestamp(1_000L)
    val earlierDeadline = Timeout().timeout(500, MILLISECONDS).deadlineNanoTime(2_000L)
    assertThat(CallTimeout.computeDeadline(earlierDeadline, now))
      .isEqualTo(MonotonicTimestamp(2_000L))

    val earlierTimeout =
      Timeout().timeout(100, MILLISECONDS).deadlineNanoTime((now + 500.milliseconds).nanos)
    assertThat(CallTimeout.computeDeadline(earlierTimeout, now)).isEqualTo(now + 100.milliseconds)
  }

  @Test
  fun testComputeDeadline_hugeRelativeTimeoutWithExpiredDeadline_returnsExpiredDeadline() {
    val now = MonotonicTimestamp(1_000_000_000L)
    val clock = MonotonicClock { now }

    for (pastOffset in listOf(1.milliseconds, 1.seconds)) {
      val expiredDeadline = now + (-pastOffset)
      for (unit in listOf(SECONDS, NANOSECONDS)) {
        val call = client.newCall(request)
        call.timeout().timeout(Long.MAX_VALUE, unit).deadlineNanoTime(expiredDeadline.nanos)

        assertThat(CallTimeout.computeDeadline(call.timeout(), now)).isEqualTo(expiredDeadline)
        val callTimeout = CallTimeout.from(call, clock)
        assertThat(callTimeout.deadline).isEqualTo(expiredDeadline)
        assertThat(callTimeout.isExpired()).isTrue()
        assertThat(callTimeout.remaining()).isEqualTo(Duration.ZERO)
      }
    }
  }

  @Test
  fun testComputeDeadline_nearLongMaxValueWrapAround_selectsEarlierDeadline() {
    val now = MonotonicTimestamp(Long.MAX_VALUE - 500_000L)
    val wrappedTwoMillis = now + 2.milliseconds
    val wrappedOneMillis = now + 1.milliseconds
    val expiredOneMillis = now + (-1.milliseconds)

    val earlierRelative =
      Timeout().timeout(1, MILLISECONDS).deadlineNanoTime(wrappedTwoMillis.nanos)
    assertThat(CallTimeout.computeDeadline(earlierRelative, now)).isEqualTo(wrappedOneMillis)

    val earlierAbsolute =
      Timeout().timeout(2, MILLISECONDS).deadlineNanoTime(wrappedOneMillis.nanos)
    assertThat(CallTimeout.computeDeadline(earlierAbsolute, now)).isEqualTo(wrappedOneMillis)

    val expiredWithMaxRelative =
      Timeout().timeout(Long.MAX_VALUE, SECONDS).deadlineNanoTime(expiredOneMillis.nanos)
    assertThat(CallTimeout.computeDeadline(expiredWithMaxRelative, now)).isEqualTo(expiredOneMillis)
  }

  @Test
  fun testRemaining_clampsExpiredDeadlineToZero() {
    val nowNanos = AtomicLong(1_000_000_000L)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val call = client.newCall(request)
    call.timeout().deadlineNanoTime(nowNanos.get() + MILLISECONDS.toNanos(50))

    val callTimeout = CallTimeout.from(call, clock)
    assertThat(callTimeout.remaining()).isEqualTo(50.milliseconds)
    assertThat(callTimeout.isExpired()).isFalse()

    nowNanos.addAndGet(MILLISECONDS.toNanos(50))
    assertThat(callTimeout.remaining()).isEqualTo(Duration.ZERO)
    assertThat(callTimeout.isExpired()).isTrue()

    nowNanos.addAndGet(MILLISECONDS.toNanos(100))
    assertThat(callTimeout.remaining()).isEqualTo(Duration.ZERO)
    assertThat(callTimeout.isExpired()).isTrue()

    val noTimeout = CallTimeout.from(client.newCall(request), clock)
    assertThat(noTimeout.remaining()).isEqualTo(Duration.INFINITE)
    assertThat(noTimeout.isExpired()).isFalse()
  }

  @Test
  fun testCheckNotExpired_pastDeadline_cancelsCallAndThrowsInterruptedIOException() {
    val nowNanos = AtomicLong(10_000L)
    val clock = MonotonicClock { MonotonicTimestamp(nowNanos.get()) }
    val call = client.newCall(request)
    call.timeout().deadlineNanoTime(10_000L)

    val callTimeout = CallTimeout.from(call, clock)
    assertThat(callTimeout.isExpired()).isTrue()

    val thrown = assertThrows(InterruptedIOException::class.java) { callTimeout.checkNotExpired() }
    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(call.isCanceled()).isTrue()
  }

  @Test
  fun testWatcher_firesOnExpiryAndCancelsCallAndInvokesCallback() {
    val call = client.newCall(request)
    call.timeout().timeout(50, MILLISECONDS)

    val callbackFired = CountDownLatch(1)
    val callTimeout = CallTimeout.from(call)
    val watcher = checkNotNull(callTimeout.startWatcher { callbackFired.countDown() })
    try {
      assertThat(callbackFired.await(5, SECONDS)).isTrue()
      assertThat(callTimeout.isExpired()).isTrue()
      assertThat(callTimeout.remaining()).isEqualTo(Duration.ZERO)
      assertThat(call.isCanceled()).isTrue()
    } finally {
      watcher.exit()
      assertThat(callTimeout.isExpired()).isTrue()
    }
  }

  @Test
  fun testWatcher_exitedBeforeExpiry_doesNotCancelCall() {
    val call = client.newCall(request)
    call.timeout().timeout(5, SECONDS)

    val callbackFired = CountDownLatch(1)
    val callTimeout = CallTimeout.from(call)
    val watcher = checkNotNull(callTimeout.startWatcher { callbackFired.countDown() })
    watcher.exit()
    // Calling exit() multiple times is safe and idempotent.
    watcher.exit()

    assertThat(callTimeout.isExpired()).isFalse()
    assertThat(call.isCanceled()).isFalse()
    assertThat(callbackFired.count).isEqualTo(1)
  }

  @Test
  fun testWatcher_noDeadline_returnsNull() {
    val call = client.newCall(request)
    assertThat(CallTimeout.from(call).startWatcher {}).isNull()
  }

  @Test
  fun testNone_neverExpiresAndStartsNoWatcher() {
    assertThat(CallTimeout.NONE.deadline).isNull()
    assertThat(CallTimeout.NONE.remaining()).isEqualTo(Duration.INFINITE)
    assertThat(CallTimeout.NONE.isExpired()).isFalse()
    CallTimeout.NONE.checkNotExpired()
    assertThat(CallTimeout.NONE.startWatcher {}).isNull()
  }
}
