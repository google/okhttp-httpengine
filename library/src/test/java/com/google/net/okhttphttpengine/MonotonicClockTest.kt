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
import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import okio.Timeout
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MonotonicClockTest {

  @Test
  fun testMonotonicTimestamp_plusMinusAndCompareTo() {
    val start = MonotonicTimestamp(1_000_000L)
    val later = start + 50.milliseconds

    assertThat(later - start).isEqualTo(50.milliseconds)
    assertThat(start - later).isEqualTo((-50).milliseconds)
    assertThat(start < later).isTrue()
    assertThat(later > start).isTrue()
    assertThat(start.compareTo(MonotonicTimestamp(1_000_000L))).isEqualTo(0)
  }

  @Test
  fun testMonotonicTimestamp_handlesSignedLongWrapAround() {
    val beforeWrap = MonotonicTimestamp(Long.MAX_VALUE - 50L)
    val afterWrap = beforeWrap + 100.nanoseconds

    assertThat(afterWrap.nanos).isLessThan(0L)
    assertThat(afterWrap > beforeWrap).isTrue()
    assertThat(beforeWrap < afterWrap).isTrue()
    assertThat(afterWrap - beforeWrap).isEqualTo(100.nanoseconds)
    assertThat(MonotonicTimestamp.minOfOrNull(beforeWrap, afterWrap)).isEqualTo(beforeWrap)
    assertThat(MonotonicTimestamp.minOfOrNull(afterWrap, beforeWrap)).isEqualTo(beforeWrap)
  }

  @Test
  fun testMonotonicTimestamp_plusNonFiniteDuration_throws() {
    val start = MonotonicTimestamp(1_000L)
    assertThrows(IllegalArgumentException::class.java) { start + Duration.INFINITE }
    assertThrows(IllegalArgumentException::class.java) { start + (-Duration.INFINITE) }
  }

  @Test
  fun testMonotonicTimestamp_minOfOrNull() {
    val earlier = MonotonicTimestamp(100L)
    val later = MonotonicTimestamp(200L)

    assertThat(MonotonicTimestamp.minOfOrNull(null, null)).isNull()
    assertThat(MonotonicTimestamp.minOfOrNull(earlier, null)).isEqualTo(earlier)
    assertThat(MonotonicTimestamp.minOfOrNull(null, later)).isEqualTo(later)
    assertThat(MonotonicTimestamp.minOfOrNull(earlier, later)).isEqualTo(earlier)
    assertThat(MonotonicTimestamp.minOfOrNull(later, earlier)).isEqualTo(earlier)
  }

  @Test
  fun testFromOkHttpTimeoutToDuration() {
    assertThat(0.fromOkHttpTimeoutToDuration()).isEqualTo(Duration.INFINITE)
    assertThat(250.fromOkHttpTimeoutToDuration()).isEqualTo(250.milliseconds)
    assertThrows(IllegalArgumentException::class.java) { (-1).fromOkHttpTimeoutToDuration() }
  }

  @Test
  fun testDurationToOkioTimeout() {
    val infinite = Duration.INFINITE.toOkioTimeout()
    assertThat(infinite.timeoutNanos()).isEqualTo(0L)
    assertThat(infinite.hasDeadline()).isFalse()

    val finite = 250.milliseconds.toOkioTimeout()
    assertThat(finite.timeoutNanos()).isEqualTo(MILLISECONDS.toNanos(250))
    assertThat(finite.hasDeadline()).isFalse()

    assertThrows(IllegalArgumentException::class.java) { Duration.ZERO.toOkioTimeout() }
    assertThrows(IllegalArgumentException::class.java) { (-1).milliseconds.toOkioTimeout() }
  }

  @Test
  fun testOkioTimeoutHelpers() {
    var now = MonotonicTimestamp(10_000L)
    val clock = MonotonicClock { now }

    val none = Timeout()
    assertThat(none.toDuration()).isEqualTo(Duration.INFINITE)
    assertThat(none.deadlineTimestampOrNull()).isNull()
    assertThat(none.isDeadlineExpired(clock)).isFalse()

    val configured = Timeout().timeout(500, MILLISECONDS).deadlineNanoTime(10_500L)
    assertThat(configured.toDuration()).isEqualTo(500.milliseconds)
    assertThat(configured.deadlineTimestampOrNull()).isEqualTo(MonotonicTimestamp(10_500L))
    assertThat(configured.isDeadlineExpired(clock)).isFalse()

    now = MonotonicTimestamp(10_500L)
    assertThat(configured.isDeadlineExpired(clock)).isTrue()

    now = MonotonicTimestamp(10_501L)
    assertThat(configured.isDeadlineExpired(clock)).isTrue()
  }
}
