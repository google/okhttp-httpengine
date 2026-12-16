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

import java.util.concurrent.TimeUnit.NANOSECONDS
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import okio.Timeout

/**
 * A point on the JVM's monotonic clock (same origin as [System.nanoTime] and
 * [okio.Timeout.deadlineNanoTime]), wrapped in a value class so monotonic timestamps cannot be
 * accidentally mixed with raw [Long] counts or [Duration]s.
 *
 * Comparisons and differences use wrap-around-safe signed subtraction (`a - b`), matching
 * [System.nanoTime] semantics.
 */
@JvmInline
internal value class MonotonicTimestamp(val nanos: Long) : Comparable<MonotonicTimestamp> {
  /**
   * Returns a timestamp shifted by [duration].
   *
   * Requires [duration] to be finite.
   */
  operator fun plus(duration: Duration): MonotonicTimestamp {
    require(duration.isFinite()) { "Cannot add non-finite duration to timestamp: $duration" }
    return MonotonicTimestamp(nanos + duration.inWholeNanoseconds)
  }

  /** Returns the signed [Duration] from [other] to `this` (`this - other`). */
  operator fun minus(other: MonotonicTimestamp): Duration = (nanos - other.nanos).nanoseconds

  /**
   * Compares two timestamps using wrap-around-safe signed difference (`this.nanos - other.nanos`),
   * matching [System.nanoTime] semantics.
   */
  override fun compareTo(other: MonotonicTimestamp): Int = (nanos - other.nanos).compareTo(0L)

  companion object {
    /** Returns the earlier of [a] and [b], ignoring `null`. */
    fun minOfOrNull(a: MonotonicTimestamp?, b: MonotonicTimestamp?): MonotonicTimestamp? =
      when {
        a == null -> b
        b == null -> a
        a <= b -> a
        else -> b
      }
  }
}

/**
 * Source of the current [MonotonicTimestamp], defaulting to [SYSTEM] ([System.nanoTime]).
 *
 * Injected into timeout-handling classes so unit tests can drive deadlines deterministically with a
 * fake clock without sleeping.
 */
internal fun interface MonotonicClock {
  /** Returns the current point on the monotonic clock. */
  fun now(): MonotonicTimestamp

  companion object {
    /** System monotonic clock backed by [System.nanoTime]. */
    val SYSTEM: MonotonicClock = MonotonicClock { MonotonicTimestamp(System.nanoTime()) }
  }
}

/**
 * Converts an OkHttp timeout in milliseconds (where `0` means no timeout) to a positive [Duration]
 * (using [Duration.INFINITE] for `0`).
 */
internal fun Int.fromOkHttpTimeoutToDuration(): Duration {
  require(this >= 0) { "timeout < 0: $this" }
  return if (this == 0) Duration.INFINITE else milliseconds
}

/**
 * Creates a mutable Okio [Timeout] initialized with this positive [Duration] as its per-operation
 * timeout (or no timeout if [Duration.INFINITE]).
 */
internal fun Duration.toOkioTimeout(): Timeout {
  require(this > Duration.ZERO) { "timeout must be positive: $this" }
  return Timeout().apply {
    if (isFinite()) {
      timeout(inWholeNanoseconds, NANOSECONDS)
    }
  }
}

/**
 * Returns this Okio [Timeout]'s relative per-operation timeout ([Timeout.timeoutNanos], ignoring
 * any deadline) as a [Duration], mapping Okio's sentinel `0L` (no timeout) to [Duration.INFINITE].
 */
internal fun Timeout.toDuration(): Duration {
  val nanos = timeoutNanos()
  return if (nanos == 0L) Duration.INFINITE else nanos.nanoseconds
}

/**
 * Returns this Okio [Timeout]'s absolute deadline as a [MonotonicTimestamp], or `null` if no
 * deadline is configured.
 */
internal fun Timeout.deadlineTimestampOrNull(): MonotonicTimestamp? =
  if (hasDeadline()) MonotonicTimestamp(deadlineNanoTime()) else null

/** Returns `true` if this Okio [Timeout] has a deadline that has elapsed according to [clock]. */
internal fun Timeout.isDeadlineExpired(clock: MonotonicClock): Boolean {
  val deadline = deadlineTimestampOrNull() ?: return false
  return deadline <= clock.now()
}
