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

package com.google.samples.cronet.okhttptransport;

import static java.util.concurrent.TimeUnit.SECONDS;

import android.content.Context;
import android.net.http.HttpEngine;
import android.util.Log;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.net.okhttphttpengine.CronetInterceptor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import okhttp3.OkHttpClient;

final class HttpClientHolder {
  private static final String TAG = "HttpClientHolder";

  private final AtomicReference<OkHttpClient> client = new AtomicReference<>();
  private final AtomicBoolean syncInitInvoked = new AtomicBoolean();
  private final AtomicBoolean asyncInitInvoked = new AtomicBoolean();
  private volatile Task<OkHttpClient> asyncInitTask = null;

  @Nullable
  OkHttpClient getHttpClient() {
    return client.get();
  }

  /**
   * Initializes the vanilla OkHttp client. This should generally be done as soon as practical in
   * the application's lifecycle to ensure that an HTTP client is always available.
   */
  void fastSynchronousInit() {
    if (syncInitInvoked.getAndSet(true)) {
      // Already invoked
      return;
    }
    client.set(createOkHttpBuilder().build());
  }

  /**
   * Attempts to initialize the HttpEngine transport layer and an OkHttp client using it.
   *
   * <p>While it's not necessary to invoke this method early on, it's desirable to begin the
   * initialization early in the application's lifecycle process to make the most of performance
   * benefits of the transport layer.
   */
  Task<OkHttpClient> slowAsynchronousInit(Context context) {
    if (asyncInitInvoked.getAndSet(true)) {
      // Already invoked
      return asyncInitTask;
    }
    asyncInitTask =
        Tasks.call(
                Executors.newSingleThreadExecutor(),
                () -> setupCronetEngine(new HttpEngine.Builder(context)).build())
            .continueWith(
                task -> {
                  HttpEngine engine = task.getResult();

                  CronetInterceptor cronetInterceptor =
                      CronetInterceptor.newBuilder(engine).build();

                  return createOkHttpBuilder().addInterceptor(cronetInterceptor).build();
                })
            .addOnCompleteListener(
                task -> {
                  if (task.isSuccessful()) {
                    client.set(task.getResult());
                  } else if (!syncInitInvoked.get()) {
                    Log.i(
                        TAG,
                        "Async HTTP engine initialization finished unsuccessfully but sync init "
                            + "wasn't finished yet! Prefer to perform the fast sync init early on "
                            + "to have a HTTP client available at all times.");
                    fastSynchronousInit();
                  } // Else we just use the vanilla OkHttp client we already have.
                });
    return asyncInitTask;
  }

  /**
   * Customizes the HttpEngine parameters in the provided builder.
   *
   * <p>The application should alter this method to match its needs. For demonstration purposes, we
   * enable Brotli.
   *
   * @return the received parameter for chaining
   */
  private HttpEngine.Builder setupCronetEngine(HttpEngine.Builder engineBuilder) {
    return engineBuilder.setEnableBrotli(true);
  }

  /**
   * Creates and returns a new customized OkHttp client builder.
   *
   * <p>The application should alter this method to match its needs. For demonstration purposes we
   * set the call timeout and add a simple logging interceptor.
   */
  private OkHttpClient.Builder createOkHttpBuilder() {
    // Set up your OkHttp parameters here
    return new OkHttpClient.Builder()
        .callTimeout(30, SECONDS)
        .addInterceptor(
            chain -> {
              android.util.Log.i(TAG, chain.request().url().toString());
              return chain.proceed(chain.request());
            });
  }
}
