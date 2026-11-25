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

import java.util.concurrent.TimeUnit.MILLISECONDS
import okhttp3.CallTest
import okhttp3.OkHttpClient
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.runners.Parameterized.Parameters

@RunWith(Parameterized::class)
class HttpEngineInterceptorCallTest(private val transportMode: TransportMode) : CallTest() {

  override val isHttpEngineEnabled: Boolean
    get() = transportMode.usesHttpEngine

  override fun createUnderTest(): OkHttpClient =
    OkHttpClient.Builder().addInterceptor(transportMode.createInterceptor()).build()

  override fun createUnderTestWithReadTimeout(timeoutMillis: Int): OkHttpClient =
    OkHttpClient.Builder()
      .readTimeout(timeoutMillis.toLong(), MILLISECONDS)
      .addInterceptor(transportMode.createInterceptor())
      .build()

  override fun createUnderTestWithCallTimeout(timeoutMillis: Int): OkHttpClient =
    OkHttpClient.Builder()
      .callTimeout(timeoutMillis.toLong(), MILLISECONDS)
      .addInterceptor(transportMode.createInterceptor())
      .build()

  companion object {
    @Parameters(name = "{0}")
    @JvmStatic
    fun parameters(): List<TransportMode> = TransportMode.forCurrentDevice()
  }
}
