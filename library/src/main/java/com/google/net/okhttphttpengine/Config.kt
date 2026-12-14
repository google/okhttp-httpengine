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

/** Global configuration for the HttpEngine transport for OkHttp. */
object Config {
  @Volatile private var applicationContext: Context? = null

  /**
   * Sets the application [Context] used by the library.
   *
   * This must be called exactly once before making any requests through [HttpEngineInterceptor].
   *
   * @throws IllegalStateException if a context has already been set.
   */
  @JvmStatic
  fun setContext(applicationContext: Context) {
    check(this.applicationContext == null) {
      "Context has already been set. Config.setContext() must be called only once."
    }
    this.applicationContext = applicationContext.applicationContext ?: applicationContext
  }

  @JvmSynthetic
  internal fun getContext(): Context =
    checkNotNull(applicationContext) {
      "Context has not been set. Call Config.setContext() before making requests."
    }

  @JvmSynthetic
  internal fun replaceContextForTesting(applicationContext: Context?): Context? {
    val previous = this.applicationContext
    this.applicationContext = applicationContext
    return previous
  }
}
