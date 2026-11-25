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
 * Must be paired with [RequiresHttpEngineRule] so the test is skipped when HttpEngine is not used
 * for the current test run (either because HttpEngine is unavailable on the device or because
 * OkHttp fallback is forced via `Interception.useHttpEngine = false`).
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class RequiresHttpEngine(val reason: String = "")

/**
 * JUnit [TestRule] that skips tests annotated with [RequiresHttpEngine] when HttpEngine is not
 * enabled for the current test run.
 */
class RequiresHttpEngineRule(
  private val isHttpEngineEnabled: () -> Boolean = TestUtils::isHttpEngineAvailable
) : TestRule {
  override fun apply(base: Statement, description: Description): Statement =
    object : Statement() {
      override fun evaluate() {
        val annotation =
          description.getAnnotation(RequiresHttpEngine::class.java)
            ?: description.testClass?.getAnnotation(RequiresHttpEngine::class.java)
        if (annotation != null && !isHttpEngineEnabled()) {
          val context =
            if (!TestUtils.isHttpEngineAvailable()) {
              val deviceInfo =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                  "SDK ${Build.VERSION.SDK_INT}, S ext ${TestUtils.getSExtensionVersion()}"
                } else {
                  "SDK ${Build.VERSION.SDK_INT}"
                }
              "device: $deviceInfo"
            } else {
              "OkHttp fallback forced"
            }
          val message =
            if (annotation.reason.isEmpty()) {
              "Requires HttpEngine ($context)"
            } else {
              "Requires HttpEngine ($context): ${annotation.reason}"
            }
          assumeTrue(message, false)
        }
        base.evaluate()
      }
    }
}
