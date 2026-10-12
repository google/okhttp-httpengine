/*
 * Copyright 2022 Google LLC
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
import com.google.net.cronet.testing.CronetEngineTestAppRule
import java.util.concurrent.TimeUnit.MILLISECONDS
import mockwebserver3.MockResponse
import okhttp3.Call
import okhttp3.CallTest
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CronetInterceptorCallTest : CallTest() {

  @get:Rule val engineRule = CronetEngineTestAppRule()

  override fun createUnderTest(): Call.Factory {
    return OkHttpClient.Builder()
      .addInterceptor(CronetInterceptor.newBuilder(engineRule.engine).build())
      .build()
  }

  override fun createUnderTestWithReadTimeout(timeoutMillis: Int): Call.Factory {
    return OkHttpClient.Builder()
      .readTimeout(timeoutMillis.toLong(), MILLISECONDS)
      .addInterceptor(CronetInterceptor.newBuilder(engineRule.engine).build())
      .build()
  }

  override fun createUnderTestWithCallTimeout(timeoutMillis: Int): Call.Factory {
    return OkHttpClient.Builder()
      .callTimeout(timeoutMillis.toLong(), MILLISECONDS)
      .addInterceptor(CronetInterceptor.newBuilder(engineRule.engine).build())
      .build()
  }

  @Test
  fun setFollowRedirectsFalse() {
    server.enqueue(MockResponse.Builder().code(302).addHeader("Location: /b").body("A").build())
    server.enqueue(MockResponse.Builder().body("B").build())

    underTest =
      OkHttpClient.Builder()
        .readTimeout(1000, MILLISECONDS)
        .addInterceptor(
          CronetInterceptor.newBuilder(engineRule.engine)
            .setRedirectStrategy(RedirectStrategy.withoutRedirects())
            .build()
        )
        .build()
    executeSynchronously("/a")
      // Cronet doesn't allow reading the body of a redirect response
      .assertBody("")
      .assertCode(302)
  }
}
