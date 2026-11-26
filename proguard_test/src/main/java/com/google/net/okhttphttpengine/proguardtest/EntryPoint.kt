/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.net.okhttphttpengine.proguardtest

import com.google.net.okhttphttpengine.HttpEngineInterceptor
import com.google.net.okhttphttpengine.InterceptionLogger
import com.google.net.okhttphttpengine.UnsupportedReason
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Entry point kept by ProGuard to exercise okhttp-httpengine in a ProGuarded app. */
object EntryPoint {
  const val FALLBACK_HEADER_NAME = "X-OkHttp-Fallback"

  @JvmStatic
  fun sendPostRequest(url: String, requestBody: String): String {
    val client =
      OkHttpClient.Builder()
        .addInterceptor(HttpEngineInterceptor())
        .addInterceptor { chain ->
          // Only reached when HttpEngineInterceptor falls back to standard OkHttp.
          chain.proceed(chain.request().newBuilder().header(FALLBACK_HEADER_NAME, "true").build())
        }
        .build()
    val request =
      Request.Builder()
        .url(url)
        .post(requestBody.toRequestBody("text/plain; charset=utf-8".toMediaType()))
        .build()
    client.newCall(request).execute().use { response ->
      check(response.code == 200) { "Unexpected response code: ${response.code}" }
      return response.body.string()
    }
  }

  @JvmStatic
  fun sendPostRequestWithFallbackOverride(
    url: String,
    requestBody: String,
    expectedInitialUseHttpEngine: Boolean,
  ): String {
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept(InterceptionLogger::logToLogcat)
        .setOnIntercept { error("Callback should have been cleared by setOnIntercept(null)") }
        .setOnIntercept(null)
        .setOnIntercept { interception ->
          InterceptionLogger.logToLogcat(interception)
          check(interception.chain.request().url.toString() == url) {
            "Unexpected URL in Interception.chain: ${interception.chain.request().url}"
          }
          check(interception.useHttpEngine == expectedInitialUseHttpEngine) {
            "Expected initial useHttpEngine=$expectedInitialUseHttpEngine, got" +
              " ${interception.useHttpEngine}"
          }
          val reasons = interception.unsupportedReasons
          if (expectedInitialUseHttpEngine) {
            check(reasons.isEmpty()) { "Expected empty unsupportedReasons, got $reasons" }
          } else {
            val reason = reasons.single()
            check(reason is UnsupportedReason.HttpEngineUnavailable) {
              "Expected HttpEngineUnavailable, got $reason"
            }
            check(reason.toString() == "HttpEngineUnavailable") {
              "Unexpected toString() under R8/ProGuard: $reason"
            }
          }
          interception.useHttpEngine = false
        }
        .build()
    val client =
      OkHttpClient.Builder()
        .addInterceptor(interceptor)
        .addInterceptor { chain ->
          // Reached because onIntercept overrides useHttpEngine to false.
          chain.proceed(chain.request().newBuilder().header(FALLBACK_HEADER_NAME, "true").build())
        }
        .build()
    val request =
      Request.Builder()
        .url(url)
        .post(requestBody.toRequestBody("text/plain; charset=utf-8".toMediaType()))
        .build()
    client.newCall(request).execute().use { response ->
      check(response.code == 200) { "Unexpected response code: ${response.code}" }
      return response.body.string()
    }
  }
}
