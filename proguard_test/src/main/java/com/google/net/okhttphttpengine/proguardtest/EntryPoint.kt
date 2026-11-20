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

import android.content.Context
import android.net.http.HttpEngine
import com.google.net.okhttphttpengine.HttpEngineInterceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Entry point kept by ProGuard to exercise okhttp-httpengine in a ProGuarded app. */
object EntryPoint {
  @JvmStatic
  fun sendPostRequest(context: Context, url: String, requestBody: String): String {
    val httpEngine = HttpEngine.Builder(context).build()
    val client =
      OkHttpClient.Builder()
        .addInterceptor(HttpEngineInterceptor.newBuilder(httpEngine).build())
        .addInterceptor {
          throw AssertionError("HttpEngineInterceptor should have intercepted the request")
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
