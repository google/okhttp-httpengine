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

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import java.util.concurrent.atomic.AtomicReference

/** Global configuration for the HttpEngine transport for OkHttp. */
object Config {
  private const val TAG = "HttpEngineTransportForOkHttp"

  private val applicationContext = AtomicReference<Context?>(null)

  /**
   * Sets the [Context] used by the library.
   *
   * This must be called before making any requests through [HttpEngineInterceptor]. Any [Context]
   * may be passed — it does not need to be an application context: the library extracts and stores
   * the application context via [Context.getApplicationContext] (falling back to [context] itself
   * if [Context.getApplicationContext] returns `null`), so passing a short-lived context such as an
   * [Activity][android.app.Activity] will not leak it.
   *
   * This method is thread-safe: if a context has already been set, subsequent or concurrent losing
   * calls are no-ops that preserve the first application context (a warning is logged if the call
   * resolves to a different application context).
   */
  @JvmStatic
  fun setContext(context: Context) {
    setContext(
      context = context,
      logWarn = { tag, message, throwable -> Log.w(tag, message, throwable) },
    )
  }

  @JvmSynthetic
  @VisibleForTesting
  internal fun setContext(
    context: Context,
    logWarn: (tag: String, message: String, throwable: Throwable) -> Unit,
  ) {
    val resolvedContext = context.applicationContext ?: context
    if (this.applicationContext.compareAndSet(null, resolvedContext)) {
      return
    }
    val existingContext = this.applicationContext.get()
    if (existingContext != null && existingContext !== resolvedContext) {
      // Log a warning instead of throwing because test frameworks like Robolectric reuse the same
      // sandbox ClassLoader across @Test methods (so this static field persists) while creating a
      // new Application instance for every test.
      logWarn(
        TAG,
        "Config.setContext() resolved to a different application Context than the one already" +
          " set; ignoring the new application Context.",
        Exception(),
      )
    }
  }

  @JvmSynthetic
  internal fun getContext(): Context =
    checkNotNull(applicationContext.get()) {
      "Context has not been set. Call Config.setContext() before making requests."
    }

  @JvmSynthetic
  internal fun replaceContextForTesting(applicationContext: Context?): Context? =
    this.applicationContext.getAndSet(applicationContext)
}
