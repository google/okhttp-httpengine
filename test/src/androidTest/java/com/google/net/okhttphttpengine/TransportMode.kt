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

/**
 * Transport mode under which an [HttpEngineInterceptor] test executes.
 *
 * On devices that support `HttpEngine`, dual-mode tests run in both [HTTP_ENGINE] (default
 * behavior) and [FORCED_OKHTTP_FALLBACK] (forcing fallback via
 * [HttpEngineInterceptor.Interception.useHttpEngine]). On devices where `HttpEngine` is
 * unavailable, tests run once in [OKHTTP_FALLBACK] (default behavior, which automatically falls
 * back to OkHttp).
 */
enum class TransportMode(
  /** Whether `HttpEngine` is expected to handle supported calls in this mode. */
  val usesHttpEngine: Boolean
) {
  /** Default [HttpEngineInterceptor] on a device where `HttpEngine` is available. */
  HTTP_ENGINE(usesHttpEngine = true),

  /** Default [HttpEngineInterceptor] on a device where `HttpEngine` is unavailable. */
  OKHTTP_FALLBACK(usesHttpEngine = false),

  /**
   * [HttpEngineInterceptor] with [HttpEngineInterceptor.Interception.useHttpEngine] forced to
   * `false` on a device where `HttpEngine` is available.
   */
  FORCED_OKHTTP_FALLBACK(usesHttpEngine = false);

  /** Creates an [HttpEngineInterceptor] configured for this [TransportMode]. */
  fun createInterceptor(): HttpEngineInterceptor =
    when (this) {
      HTTP_ENGINE -> {
        check(TestUtils.isHttpEngineAvailable()) {
          "HTTP_ENGINE mode requires HttpEngine to be available on this device"
        }
        HttpEngineInterceptor()
      }
      OKHTTP_FALLBACK -> {
        check(!TestUtils.isHttpEngineAvailable()) {
          "OKHTTP_FALLBACK mode requires HttpEngine to be unavailable on this device"
        }
        HttpEngineInterceptor()
      }
      FORCED_OKHTTP_FALLBACK -> {
        check(TestUtils.isHttpEngineAvailable()) {
          "FORCED_OKHTTP_FALLBACK mode requires HttpEngine to be available on this device"
        }
        HttpEngineInterceptor.Builder()
          .setOnIntercept { interception -> interception.useHttpEngine = false }
          .build()
      }
    }

  companion object {
    /**
     * Returns the [TransportMode]s to test on the current device.
     *
     * When `HttpEngine` is available, returns both [HTTP_ENGINE] and [FORCED_OKHTTP_FALLBACK].
     * Otherwise, returns only [OKHTTP_FALLBACK].
     */
    fun forCurrentDevice(): List<TransportMode> =
      if (TestUtils.isHttpEngineAvailable()) {
        listOf(HTTP_ENGINE, FORCED_OKHTTP_FALLBACK)
      } else {
        listOf(OKHTTP_FALLBACK)
      }
  }
}
