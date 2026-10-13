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

package com.google.samples.cronet.okhttptransport

import android.content.Context
import android.net.http.HttpEngine
import android.util.Log
import com.google.net.okhttphttpengine.CronetInterceptor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import okhttp3.OkHttpClient

class HttpClientHolder {

  private val client = AtomicReference<OkHttpClient>()
  private val syncInitInvoked = AtomicBoolean()
  private val asyncInitInvoked = AtomicBoolean()
  @Volatile private lateinit var asyncInitTask: CompletableFuture<OkHttpClient>

  val httpClient: OkHttpClient?
    get() = client.get()

  /**
   * Initializes the vanilla OkHttp client. This should generally be done as soon as practical in
   * the application's lifecycle to ensure that an HTTP client is always available.
   */
  fun fastSynchronousInit() {
    if (syncInitInvoked.getAndSet(true)) {
      // Already invoked
      return
    }
    client.set(createOkHttpBuilder().build())
  }

  /**
   * Attempts to initialize the HttpEngine transport layer and an OkHttp client using it.
   *
   * While it's not necessary to invoke this method early on, it's desirable to begin the
   * initialization early in the application's lifecycle process to make the most of performance
   * benefits of the transport layer.
   */
  fun slowAsynchronousInit(context: Context): CompletableFuture<OkHttpClient> {
    if (asyncInitInvoked.getAndSet(true)) {
      // Already invoked
      return asyncInitTask
    }
    asyncInitTask =
      CompletableFuture.supplyAsync(
          { setupCronetEngine(HttpEngine.Builder(context)).build() },
          Executors.newSingleThreadExecutor(),
        )
        .thenApply { engine ->
          val cronetInterceptor = CronetInterceptor.newBuilder(engine).build()

          createOkHttpBuilder().addInterceptor(cronetInterceptor).build()
        }
        .whenComplete { result, exception ->
          if (exception == null) {
            client.set(result)
          } else if (!syncInitInvoked.get()) {
            Log.i(
              TAG,
              "Async HTTP engine initialization finished unsuccessfully but sync init " +
                "wasn't finished yet! Prefer to perform the fast sync init early on " +
                "to have a HTTP client available at all times.",
            )
            fastSynchronousInit()
          } // Else we just use the vanilla OkHttp client we already have.
        }
    return asyncInitTask
  }

  /**
   * Customizes the HttpEngine parameters in the provided builder.
   *
   * The application should alter this method to match its needs. For demonstration purposes, we
   * enable Brotli.
   *
   * @return the received parameter for chaining
   */
  private fun setupCronetEngine(engineBuilder: HttpEngine.Builder): HttpEngine.Builder =
    engineBuilder.setEnableBrotli(true)

  /**
   * Creates and returns a new customized OkHttp client builder.
   *
   * The application should alter this method to match its needs. For demonstration purposes we set
   * the call timeout and add a simple logging interceptor.
   */
  private fun createOkHttpBuilder(): OkHttpClient.Builder {
    // Set up your OkHttp parameters here
    return OkHttpClient.Builder().callTimeout(30, SECONDS).addInterceptor { chain ->
      Log.i(TAG, chain.request().url.toString())
      chain.proceed(chain.request())
    }
  }

  companion object {
    private const val TAG = "HttpClientHolder"
  }
}
