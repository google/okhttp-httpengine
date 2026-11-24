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
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConfigTest {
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
  fun testConfig_setContextTwice_throwsIllegalStateExceptionAndPreservesFirstContext() {
    val firstContext =
      object : ContextWrapper(null) {
        override fun getApplicationContext(): Context? = null
      }
    val secondContext =
      object : ContextWrapper(null) {
        override fun getApplicationContext(): Context? = null
      }

    Config.setContext(firstContext)
    val thrown =
      assertThrows(IllegalStateException::class.java) { Config.setContext(secondContext) }

    assertThat(thrown).hasMessageThat().contains("Context has already been set")
    assertThat(Config.getContext()).isSameInstanceAs(firstContext)
  }

  @Test
  fun testInterceptorConstruction_doesNotRequireContext() {
    assertThat(HttpEngineInterceptor()).isNotNull()
    assertThat(HttpEngineInterceptor.Builder().build()).isNotNull()
  }
}
