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
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConfigTest {
  private data class LoggedWarning(val tag: String, val message: String, val throwable: Throwable)

  private var savedContext: Context? = null

  @Before
  fun setUp() {
    savedContext = Config.replaceContextForTesting(null)
  }

  @After
  fun tearDown() {
    val unused = Config.replaceContextForTesting(savedContext)
  }

  @Test
  fun testConfig_getContextBeforeSetContext_throwsIllegalStateException() {
    val thrown = assertThrows(IllegalStateException::class.java) { Config.getContext() }
    assertThat(thrown).hasMessageThat().contains("Context has not been set")
  }

  @Test
  fun testConfig_setContext_setsAndReturnsContext() {
    val appContext: Context = ApplicationProvider.getApplicationContext()

    Config.setContext(appContext)

    assertThat(Config.getContext()).isSameInstanceAs(appContext)
  }

  @Test
  fun testConfig_setContext_isJvmStatic() {
    val method = Config::class.java.getMethod("setContext", Context::class.java)
    assertThat(Modifier.isStatic(method.modifiers)).isTrue()
  }

  @Test
  fun testConfig_setContext_extractsApplicationContext() {
    val appContext: Context = ApplicationProvider.getApplicationContext()
    val wrappedContext =
      object : ContextWrapper(appContext) {
        override fun getApplicationContext(): Context = appContext
      }

    Config.setContext(wrappedContext)

    assertThat(Config.getContext()).isSameInstanceAs(appContext)
  }

  @Test
  fun testConfig_setContext_nullApplicationContext_fallsBackToProvidedContext() {
    val contextWithNullAppContext =
      object : ContextWrapper(null) {
        override fun getApplicationContext(): Context? = null
      }

    Config.setContext(contextWithNullAppContext)

    assertThat(Config.getContext()).isSameInstanceAs(contextWithNullAppContext)
  }

  @Test
  fun testConfig_setContextTwice_withSameContext_isNoOpWithoutWarning() {
    val appContext: Context = ApplicationProvider.getApplicationContext()
    val warnings = mutableListOf<LoggedWarning>()

    setContextCapturingWarnings(appContext, warnings)
    setContextCapturingWarnings(appContext, warnings)

    assertThat(Config.getContext()).isSameInstanceAs(appContext)
    assertThat(warnings).isEmpty()
  }

  @Test
  fun testConfig_setContextTwice_withDifferentWrappersForSameAppContext_isNoOpWithoutWarning() {
    val appContext: Context = ApplicationProvider.getApplicationContext()
    val firstWrapper =
      object : ContextWrapper(appContext) {
        override fun getApplicationContext(): Context = appContext
      }
    val secondWrapper =
      object : ContextWrapper(appContext) {
        override fun getApplicationContext(): Context = appContext
      }
    val warnings = mutableListOf<LoggedWarning>()

    setContextCapturingWarnings(firstWrapper, warnings)
    setContextCapturingWarnings(secondWrapper, warnings)

    assertThat(Config.getContext()).isSameInstanceAs(appContext)
    assertThat(warnings).isEmpty()
  }

  @Test
  fun testConfig_setContextTwice_withDifferentContext_preservesFirstContextAndLogsWarning() {
    val firstContext = createContextWithNullAppContext()
    val secondContext = createContextWithNullAppContext()
    val warnings = mutableListOf<LoggedWarning>()

    setContextCapturingWarnings(firstContext, warnings)
    setContextCapturingWarnings(secondContext, warnings)

    assertThat(Config.getContext()).isSameInstanceAs(firstContext)
    assertThat(warnings).hasSize(1)
    val warning = warnings.single()
    assertThat(warning.tag).isEqualTo("HttpEngineTransportForOkHttp")
    assertThat(warning.message)
      .isEqualTo(
        "Config.setContext() resolved to a different application Context than the one already" +
          " set; ignoring the new application Context."
      )
    assertThat(warning.throwable).isInstanceOf(Exception::class.java)
    assertThat(warning.throwable.stackTrace.map { it.methodName })
      .contains(
        "testConfig_setContextTwice_withDifferentContext_preservesFirstContextAndLogsWarning"
      )
  }

  @Test
  fun testConfig_setContextTwice_publicMethodWithDifferentContext_isNoOpAndPreservesFirstContext() {
    val firstContext = createContextWithNullAppContext()
    val secondContext = createContextWithNullAppContext()

    Config.setContext(firstContext)
    Config.setContext(secondContext)

    assertThat(Config.getContext()).isSameInstanceAs(firstContext)
  }

  @Test
  fun testConfig_setContextConcurrently_withDistinctContexts_preservesSingleWinnerAndLogsWarnings() {
    val threadCount = 8
    val iterations = 50
    val executor = Executors.newFixedThreadPool(threadCount)
    try {
      repeat(iterations) {
        val unused = Config.replaceContextForTesting(null)
        val startBarrier = CyclicBarrier(threadCount)
        val contexts = List(threadCount) { createContextWithNullAppContext() }
        val warnings = CopyOnWriteArrayList<LoggedWarning>()

        val futures = contexts.map { context ->
          executor.submit {
            startBarrier.await(10, TimeUnit.SECONDS)
            setContextCapturingWarnings(context, warnings)
          }
        }

        for (future in futures) {
          future.get(10, TimeUnit.SECONDS)
        }

        assertThat(contexts).contains(Config.getContext())
        assertThat(warnings).hasSize(threadCount - 1)
      }
    } finally {
      executor.shutdownNow()
    }
  }

  @Test
  fun testConfig_setContextConcurrently_withSameContext_setsContextWithoutWarnings() {
    val threadCount = 8
    val iterations = 50
    val executor = Executors.newFixedThreadPool(threadCount)
    try {
      repeat(iterations) {
        val unused = Config.replaceContextForTesting(null)
        val startBarrier = CyclicBarrier(threadCount)
        val sharedContext = createContextWithNullAppContext()
        val warnings = CopyOnWriteArrayList<LoggedWarning>()

        val futures =
          List(threadCount) {
            executor.submit {
              startBarrier.await(10, TimeUnit.SECONDS)
              setContextCapturingWarnings(sharedContext, warnings)
            }
          }

        for (future in futures) {
          future.get(10, TimeUnit.SECONDS)
        }

        assertThat(Config.getContext()).isSameInstanceAs(sharedContext)
        assertThat(warnings).isEmpty()
      }
    } finally {
      executor.shutdownNow()
    }
  }

  @Test
  fun testInterceptorConstruction_doesNotRequireContext() {
    assertThat(HttpEngineInterceptor()).isNotNull()
    assertThat(HttpEngineInterceptor.Builder().build()).isNotNull()
  }

  private fun setContextCapturingWarnings(context: Context, warnings: MutableList<LoggedWarning>) {
    Config.setContext(
      context = context,
      logWarn = { tag, message, throwable -> warnings.add(LoggedWarning(tag, message, throwable)) },
    )
  }

  private fun createContextWithNullAppContext(): Context =
    object : ContextWrapper(null) {
      override fun getApplicationContext(): Context? = null
    }
}
