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
import com.google.net.okhttphttpengine.testing.HttpEngineTestAppRule
import java.util.concurrent.TimeUnit.MILLISECONDS
import okhttp3.CallTest
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HttpEngineInterceptorCallTest : CallTest() {

  @get:Rule val engineRule = HttpEngineTestAppRule()

  override fun createUnderTest(): OkHttpClient =
    OkHttpClient.Builder()
      .addInterceptor(HttpEngineInterceptor.newBuilder(engineRule.engine).build())
      .build()

  override fun createUnderTestWithReadTimeout(timeoutMillis: Int): OkHttpClient =
    OkHttpClient.Builder()
      .readTimeout(timeoutMillis.toLong(), MILLISECONDS)
      .addInterceptor(HttpEngineInterceptor.newBuilder(engineRule.engine).build())
      .build()

  override fun createUnderTestWithCallTimeout(timeoutMillis: Int): OkHttpClient =
    OkHttpClient.Builder()
      .callTimeout(timeoutMillis.toLong(), MILLISECONDS)
      .addInterceptor(HttpEngineInterceptor.newBuilder(engineRule.engine).build())
      .build()
}
