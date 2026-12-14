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

import android.util.Log
import androidx.annotation.VisibleForTesting

/**
 * Convenience helpers for logging [HttpEngineInterceptor.Interception] events to Android's logcat.
 */
object InterceptionLogger {
  private const val TAG = "HttpEngineTransportForOkHttp"

  /**
   * Logs a summary of [interception] to Android's logcat under the tag
   * `HttpEngineTransportForOkHttp`, including the HTTP method, full URL, any detected
   * [unsupportedReasons][HttpEngineInterceptor.Interception.unsupportedReasons], and the current
   * stack trace.
   *
   * Logs at [Log.INFO] level if `interception.unsupportedReasons` is empty, or at [Log.WARN] level
   * listing all reasons if `interception.unsupportedReasons` is non-empty.
   *
   * **WARNING: Do NOT use this in production!** This helper spams **every** intercepted request's
   * **full URL** (including paths, query parameters, and any embedded credentials or tokens) to
   * logcat and captures a stack trace (`Exception()`) on every call, creating both a privacy/data
   * leak risk and performance overhead. Use it strictly for local debugging and early
   * experimentation to verify that calls are flowing through `HttpEngine` as expected.
   *
   * Intended to be passed directly to [HttpEngineInterceptor.Builder.setOnIntercept] as a function
   * reference:
   * ```kotlin
   * val interceptor = HttpEngineInterceptor.Builder()
   *     .setOnIntercept(InterceptionLogger::logToLogcat)
   *     .build()
   * ```
   *
   * It can also be called inside a custom [HttpEngineInterceptor.Builder.setOnIntercept] callback
   * alongside other logic (call it after modifying `interception.useHttpEngine` so the logged
   * message reflects the override):
   * ```kotlin
   * val interceptor = HttpEngineInterceptor.Builder()
   *     .setOnIntercept { interception ->
   *         // ... custom logic (e.g. modifying interception.useHttpEngine) ...
   *         InterceptionLogger.logToLogcat(interception)
   *     }
   *     .build()
   * ```
   *
   * @param interception the intercepted call details provided to the `setOnIntercept` callback
   */
  @JvmStatic
  fun logToLogcat(interception: HttpEngineInterceptor.Interception) {
    logToLogcat(
      interception = interception,
      logInfo = { tag, message, throwable -> Log.i(tag, message, throwable) },
      logWarn = { tag, message, throwable -> Log.w(tag, message, throwable) },
    )
  }

  @JvmSynthetic
  @VisibleForTesting
  internal fun logToLogcat(
    interception: HttpEngineInterceptor.Interception,
    logInfo: (tag: String, message: String, throwable: Throwable) -> Unit,
    logWarn: (tag: String, message: String, throwable: Throwable) -> Unit,
  ) {
    val request = interception.chain.request()
    val useHttpEngine = interception.useHttpEngine
    val unsupportedReasons = interception.unsupportedReasons
    val transportSummary =
      if (useHttpEngine) {
        "Using HttpEngine"
      } else {
        "Falling back to OkHttp"
      }
    val overrideNote =
      if (useHttpEngine != unsupportedReasons.isEmpty()) {
        " (overridden via useHttpEngine = $useHttpEngine)"
      } else {
        ""
      }
    val message = "$transportSummary$overrideNote for ${request.method} ${request.url}"
    val stackTrace = Exception()
    if (unsupportedReasons.isEmpty()) {
      logInfo(TAG, message, stackTrace)
    } else {
      val reasons = unsupportedReasons.map(UnsupportedReason::toString).sorted().joinToString()
      logWarn(TAG, "$message; unsupported reasons: [$reasons]", stackTrace)
    }
  }
}
