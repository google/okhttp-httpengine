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

package com.google.net.okhttphttpengine.testing

import android.net.http.HttpEngine
import android.os.StrictMode
import android.os.StrictMode.ThreadPolicy
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ActivityScenario.ActivityAction
import com.google.net.okhttphttpengine.testing.testapp.MainActivity
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

class HttpEngineTestAppRule : TestRule {

  private var _engine: HttpEngine? = null

  val engine: HttpEngine
    get() = checkNotNull(_engine)

  override fun apply(base: Statement, description: Description): Statement =
    object : Statement() {
      override fun evaluate() {
        ActivityScenario.launch(MainActivity::class.java).use { activityScenario ->
          activityScenario.onActivity(
            createHttpEngineTestAppAction { engine ->
              try {
                this@HttpEngineTestAppRule._engine = engine
                base.evaluate()
              } finally {
                this@HttpEngineTestAppRule._engine = null
              }
            }
          )
        }
      }
    }

  internal fun interface HttpEngineAction {
    fun perform(engine: HttpEngine)
  }

  companion object {
    private fun createHttpEngineTestAppAction(
      httpEngineAction: HttpEngineAction
    ): ActivityAction<MainActivity> = ActivityAction { activity ->
      StrictMode.setThreadPolicy(ThreadPolicy.LAX)
      try {
        httpEngineAction.perform(activity.httpEngine)
      } catch (e: RuntimeException) {
        throw e
      } catch (e: Error) {
        throw e
      } catch (e: Exception) {
        throw RuntimeException(e)
      } catch (t: Throwable) {
        throw AssertionError("Exception and errors are both handled above!", t)
      }
    }
  }
}
