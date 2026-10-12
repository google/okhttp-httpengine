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

package com.google.net.cronet.testing

import android.net.http.HttpEngine
import android.os.StrictMode
import android.os.StrictMode.ThreadPolicy
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ActivityScenario.ActivityAction
import com.google.net.cronet.testing.testapp.MainActivity
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

class CronetEngineTestAppRule : TestRule {

  private var _engine: HttpEngine? = null

  val engine: HttpEngine
    get() = checkNotNull(_engine)

  override fun apply(base: Statement, description: Description): Statement {
    return object : Statement() {
      override fun evaluate() {
        ActivityScenario.launch(MainActivity::class.java).use { activityScenario ->
          activityScenario.onActivity(
            createCronetTestAppAction { engine ->
              try {
                this@CronetEngineTestAppRule._engine = engine
                base.evaluate()
              } finally {
                this@CronetEngineTestAppRule._engine = null
              }
            }
          )
        }
      }
    }
  }

  internal fun interface CronetEngineAction {
    fun perform(engine: HttpEngine)
  }

  companion object {
    private fun createCronetTestAppAction(
      cronetEngineAction: CronetEngineAction
    ): ActivityAction<MainActivity> {
      return ActivityAction { activity ->
        StrictMode.setThreadPolicy(ThreadPolicy.LAX)
        try {
          cronetEngineAction.perform(activity.cronetEngine)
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
}
