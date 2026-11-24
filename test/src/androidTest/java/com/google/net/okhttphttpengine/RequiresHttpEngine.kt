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

import android.os.Build
import org.junit.Assume.assumeTrue
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * Marks a test class or method as requiring Android's `android.net.http.HttpEngine` API.
 *
 * Must be paired with [RequiresHttpEngineRule] so the test is skipped on devices where HttpEngine
 * is unavailable (and `HttpEngineInterceptor` falls back to standard OkHttp).
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class RequiresHttpEngine(val reason: String = "")

/** JUnit [TestRule] that skips tests annotated with [RequiresHttpEngine] when unavailable. */
class RequiresHttpEngineRule : TestRule {
  override fun apply(base: Statement, description: Description): Statement =
    object : Statement() {
      override fun evaluate() {
        val annotation =
          description.getAnnotation(RequiresHttpEngine::class.java)
            ?: description.testClass?.getAnnotation(RequiresHttpEngine::class.java)
        if (annotation != null && !TestUtils.isHttpEngineAvailable()) {
          val deviceInfo =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
              "SDK ${Build.VERSION.SDK_INT}, S ext ${TestUtils.getSExtensionVersion()}"
            } else {
              "SDK ${Build.VERSION.SDK_INT}"
            }
          val message =
            if (annotation.reason.isEmpty()) {
              "Requires HttpEngine (device: $deviceInfo)"
            } else {
              "Requires HttpEngine (device: $deviceInfo): ${annotation.reason}"
            }
          assumeTrue(message, false)
        }
        base.evaluate()
      }
    }
}
