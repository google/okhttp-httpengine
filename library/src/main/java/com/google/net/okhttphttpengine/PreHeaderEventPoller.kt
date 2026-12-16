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

import android.net.http.UrlRequest
import android.os.Build
import androidx.annotation.RequiresExtension
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration

/**
 * Polls pre-header [Event]s from [eventQueue] while enforcing [connectTimeout], per-phase
 * read/write timeouts, and [callTimeout].
 *
 * Because HttpEngine does not expose a native per-request connect timeout or status-change
 * notifications, this emulates OkHttp's `connectTimeout` by querying [UrlRequest.getStatus] only
 * when a wait elapses before an event arrives (zero overhead on the happy path):
 * - While in pre-request stages, each wait is bounded by `minOf(remainingInStage, phaseTimeout)`
 *   (where `remainingInStage` is [connectTimeout] before a stage is first observed, or the time
 *   remaining until [stageDeadline] thereafter). When `phaseTimeout >= connectTimeout`, this checks
 *   at most once per [connectTimeout] (zero extra polling); when `phaseTimeout < connectTimeout`,
 *   this polls status at the caller's `phaseTimeout` cadence so a transition into a post-connect
 *   stage is noticed promptly rather than waiting for [connectTimeout].
 * - If an event arrives during a pre-request wait, clears [lastObservedStatus] and [stageDeadline]
 *   so subsequent [pollNextEvent] calls (e.g., waiting for response headers after `UploadRead`) do
 *   not carry stale pre-connect state.
 * - If the status is `INVALID`, a terminal failure or cancellation event is already in flight; wait
 *   for that event (still bounded by [callTimeout]) instead of masking it as a connect timeout.
 * - If the request has reached a post-connect request/response stage
 *   ([UrlRequest.Status.SENDING_REQUEST], [UrlRequest.Status.WAITING_FOR_RESPONSE], or
 *   [UrlRequest.Status.READING_RESPONSE]), record it in [lastObservedStatus] and switch permanently
 *   to the per-phase read/write timeout.
 * - Otherwise (pre-request connection stages `IDLE` through `SSL_HANDSHAKE`, including socket-pool
 *   waits, proxy/PAC resolution, DNS `RESOLVING_HOST`, TCP/QUIC `CONNECTING`, and `SSL_HANDSHAKE`),
 *   never abort on the per-phase timeout: if the stage changed (or this is the first check), record
 *   the new status and set [stageDeadline] to `now + connectTimeout` (or `null` when
 *   [connectTimeout] is infinite); if the request remains in the same stage past [stageDeadline],
 *   abort with [SocketTimeoutException].
 *
 * Differences with standard OkHttp and caveats:
 * - Standard OkHttp's `connectTimeout` bounds only TCP socket connection establishment (DNS
 *   resolution is not covered). Here, every pre-request HttpEngine stage (`IDLE`..`SSL_HANDSHAKE`)
 *   is individually bounded by [connectTimeout], and advancing to a new stage resets the timeout so
 *   earlier stages like DNS do not eat into the socket connection budget.
 * - Because HttpEngine does not notify on status transitions, timeouts reset when a check runs
 *   rather than at the exact instant a stage changes. A request stalled in a single stage from the
 *   start therefore times out after `connectTimeout + min(connectTimeout, phaseTimeout)` (at most
 *   ~`2x` [connectTimeout], guaranteeing at least `1x` [connectTimeout] in that stage), multiple
 *   slow stages each receive a fresh [connectTimeout], and switching to per-phase timeouts grants
 *   the full per-phase timeout from that check (so a post-connect stall can take up to ~`2x` the
 *   per-phase timeout after the transition).
 * - When `phaseTimeout < connectTimeout`, [UrlRequest.getStatus] is polled every `phaseTimeout`
 *   while connection setup lasts longer than `phaseTimeout`.
 * - HttpEngine's `CONNECTING` status does not distinguish individual Happy Eyeballs attempts.
 */
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
internal class PreHeaderEventPoller(
  private val urlRequest: UrlRequestHandle,
  private val eventQueue: CallbackEventQueue,
  private val connectTimeout: Duration,
  private val callTimeout: CallTimeout,
  /** Monotonic clock used to track time spent in a single pre-request stage. */
  private val clock: MonotonicClock = MonotonicClock.SYSTEM,
) {
  private var lastObservedStatus: Int? = null
  private var stageDeadline: MonotonicTimestamp? = null

  init {
    require(connectTimeout > Duration.ZERO) { "connectTimeout must be positive: $connectTimeout" }
  }

  /**
   * Waits for the next pre-header [Event], enforcing [connectTimeout], [phaseTimeout] (the caller's
   * read or write timeout for the current phase), and [callTimeout].
   */
  @Throws(IOException::class)
  fun pollNextEvent(phaseTimeout: Duration): Event {
    require(phaseTimeout > Duration.ZERO) { "phaseTimeout must be positive: $phaseTimeout" }
    if (
      lastObservedStatus?.let(::isPostConnectStatus) == true ||
        (connectTimeout.isInfinite() && phaseTimeout.isInfinite())
    ) {
      return eventQueue.pollAndThrowOnTimeout(phaseTimeout, callTimeout)
    }
    while (true) {
      val remainingInStage =
        stageDeadline?.let { (it - clock.now()).coerceAtLeast(Duration.ZERO) } ?: connectTimeout
      val waitDuration = minOf(remainingInStage, phaseTimeout)
      eventQueue.pollOrNullOnTimeout(waitDuration, callTimeout)?.let {
        lastObservedStatus = null
        stageDeadline = null
        return it
      }
      val status = queryStatus()
      val now = clock.now()
      val currentStageDeadline = stageDeadline
      when {
        status == UrlRequest.Status.INVALID -> {
          // INVALID indicates HttpEngine has already finished, failed, or canceled the UrlRequest
          // and its terminal Event is already in flight on eventQueue. Wait for that event (still
          // bounded by callTimeout) instead of masking the real error/cancellation as a timeout.
          return eventQueue.pollAndThrowOnTimeout(Duration.INFINITE, callTimeout)
        }
        isPostConnectStatus(status) -> {
          lastObservedStatus = status
          stageDeadline = null
          return eventQueue.pollAndThrowOnTimeout(phaseTimeout, callTimeout)
        }
        status != lastObservedStatus -> {
          lastObservedStatus = status
          stageDeadline = if (connectTimeout.isFinite()) now + connectTimeout else null
        }
        currentStageDeadline != null && now >= currentStageDeadline ->
          throw SocketTimeoutException("timeout")
      }
    }
  }

  private fun queryStatus(): Int {
    val status = CompletableFuture<Int>()
    urlRequest.getStatus { status.complete(it) }
    // Naive blocking is fine here: in practice UrlRequest.getStatus() invokes its callback almost
    // immediately (it only requires a Cronet network thread hop).
    return status.join()
  }

  companion object {
    internal fun isPostConnectStatus(status: Int): Boolean =
      when (status) {
        UrlRequest.Status.SENDING_REQUEST,
        UrlRequest.Status.WAITING_FOR_RESPONSE,
        UrlRequest.Status.READING_RESPONSE -> true
        else -> false
      }
  }
}
