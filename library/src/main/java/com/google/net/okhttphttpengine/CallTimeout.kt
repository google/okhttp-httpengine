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

import androidx.annotation.VisibleForTesting
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit.NANOSECONDS
import kotlin.time.Duration
import okhttp3.Call
import okio.AsyncTimeout
import okio.Timeout

/**
 * Tracks and enforces an OkHttp [Call.timeout] deadline across the entire lifecycle of a call
 * executed via HttpEngine: redirects, uploads, response headers, and response body reading/closing.
 *
 * OkHttp's own `RealCall` exits its `AsyncTimeout` as soon as [HttpEngineInterceptor.intercept]
 * returns response headers (because no OkHttp `Exchange` is open), leaving response body reads
 * unguarded. This class captures the effective call deadline when interception starts and provides
 * an [AsyncTimeout]-backed [Watcher] to cancel the request asynchronously if the deadline elapses
 * during or between response body reads.
 *
 * Known limitation: canceling a call timeout via `Call.timeout().cancel()` (for example in
 * `okhttp-sse` or other long-lived streaming clients) cannot be detected via public OkHttp/Okio
 * APIs because Okio's [Timeout.cancel] does not clear [Timeout.timeoutNanos] or
 * [Timeout.deadlineNanoTime]; the captured deadline continues to be enforced for the response body.
 * See `README.md` for details and workarounds.
 */
internal class CallTimeout
private constructor(
  private val call: Call?,
  val deadline: MonotonicTimestamp?,
  /** Monotonic clock used to evaluate [deadline] (injectable for deterministic unit tests). */
  private val clock: MonotonicClock,
) {
  init {
    require(deadline == null || call != null) { "call must be non-null when deadline is set" }
  }

  // Latched to true once an async Watcher triggers (or exits after timing out), so callers can
  // uniformly check isExpired() / checkNotExpired() without inspecting Watcher state separately.
  @Volatile private var timedOut: Boolean = false

  /**
   * Returns the non-negative remaining [Duration] until the call deadline, [Duration.ZERO] if the
   * deadline has elapsed (or an active [Watcher] has already triggered), or [Duration.INFINITE] if
   * no call timeout or deadline is configured.
   */
  fun remaining(): Duration =
    if (timedOut) {
      Duration.ZERO
    } else {
      deadline?.let { (it - clock.now()).coerceAtLeast(Duration.ZERO) } ?: Duration.INFINITE
    }

  /** Returns `true` if a call deadline is configured and has elapsed. */
  fun isExpired(): Boolean = remaining() == Duration.ZERO

  /**
   * Cancels the call and throws [InterruptedIOException]`("timeout")` (wrapping [cause], if
   * provided) if the call deadline has elapsed.
   */
  @Throws(InterruptedIOException::class)
  fun checkNotExpired(cause: IOException? = null) {
    if (isExpired()) {
      throwTimedOut(cause)
    }
  }

  /**
   * Cancels the call and throws [InterruptedIOException]`("timeout")`.
   *
   * Matches OkHttp's `RealCall.timeoutExit()` (and `okio.AsyncTimeout.newTimeoutException()`),
   * which intentionally throw `InterruptedIOException("timeout")` rather than
   * `SocketTimeoutException` to represent overall call-level timeouts.
   */
  @Throws(InterruptedIOException::class)
  fun throwTimedOut(cause: IOException? = null): Nothing {
    call?.cancel()
    throw InterruptedIOException("timeout").apply {
      if (cause != null) {
        initCause(cause)
      }
    }
  }

  /**
   * Starts an asynchronous [AsyncTimeout]-backed [Watcher] that latches expiration on this
   * [CallTimeout], cancels [call], and invokes [onTimedOut] if the call deadline elapses before
   * [Watcher.exit] is called.
   *
   * Returns `null` if no call timeout or deadline is configured.
   */
  fun startWatcher(onTimedOut: () -> Unit): Watcher? {
    if (deadline == null) {
      return null
    }
    return Watcher(onTimedOut).apply { start(remaining()) }
  }

  /**
   * Active [AsyncTimeout] monitor for an in-flight response stream.
   *
   * User-thread polling alone is insufficient once response headers have been returned: the caller
   * may pause in application code between `ResponseBody` reads (or fail to read/close the body
   * promptly), during which no bridge poll is running. OkHttp's own `RealCall` uses
   * [okio.AsyncTimeout] for the exact same reason so the call is canceled and underlying network
   * resources are released immediately when the deadline elapses — even while user code is running.
   *
   * [okio.AsyncTimeout] does not spawn a thread per call; it schedules all active timeouts onto
   * Okio's single shared daemon `"Okio Watchdog"` thread (already used by OkHttp).
   * [AsyncTimeout.timedOut] only latches expiration on [CallTimeout] and triggers non-blocking
   * cancellation so it never blocks the shared watchdog.
   */
  internal inner class Watcher(private val onTimedOut: () -> Unit) {
    private val asyncTimeout =
      object : AsyncTimeout() {
        override fun timedOut() {
          triggerTimeout()
        }
      }

    fun start(remaining: Duration) {
      if (remaining <= Duration.ZERO) {
        triggerTimeout()
        return
      }
      if (remaining.isInfinite()) {
        return
      }
      asyncTimeout.timeout(remaining.inWholeNanoseconds, NANOSECONDS)
      asyncTimeout.enter()
    }

    /**
     * Exits the watcher, latching expiration on [CallTimeout] if the timeout had already triggered.
     * Idempotent.
     */
    fun exit() {
      if (asyncTimeout.exit()) {
        timedOut = true
      }
    }

    private fun triggerTimeout() {
      timedOut = true
      call?.cancel()
      onTimedOut()
    }
  }

  companion object {
    /** A no-op [CallTimeout] with no deadline that never expires. */
    val NONE: CallTimeout = CallTimeout(call = null, deadline = null, clock = MonotonicClock.SYSTEM)

    fun from(call: Call, clock: MonotonicClock = MonotonicClock.SYSTEM): CallTimeout =
      CallTimeout(call, computeDeadline(call.timeout(), clock.now()), clock)

    /**
     * Computes the effective call deadline from [callTimeout] as of [now].
     *
     * If both a relative timeout ([Timeout.timeoutNanos]) and an absolute deadline
     * ([Timeout.deadlineNanoTime]) are configured, returns whichever expires first; returns `null`
     * if neither is configured.
     */
    @VisibleForTesting
    internal fun computeDeadline(
      callTimeout: Timeout,
      now: MonotonicTimestamp,
    ): MonotonicTimestamp? {
      val relativeDuration = callTimeout.toDuration()
      val absoluteDeadline = callTimeout.deadlineTimestampOrNull()
      // Compare durations relative to `now` rather than subtracting two MonotonicTimestamps:
      // pairing a very large relative timeout (e.g. Long.MAX_VALUE ns) with an already-expired
      // absolute deadline would otherwise overflow signed 64-bit subtraction and ignore the
      // expired deadline.
      return when {
        absoluteDeadline == null -> relativeDuration.takeIf { it.isFinite() }?.let { now + it }
        relativeDuration.isFinite() && relativeDuration < (absoluteDeadline - now) ->
          now + relativeDuration
        else -> absoluteDeadline
      }
    }
  }
}
