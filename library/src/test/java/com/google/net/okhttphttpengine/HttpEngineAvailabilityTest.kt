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
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HttpEngineAvailabilityTest {
  @Test
  fun testIsAvailable_belowS_returnsFalseWithoutCheckingExtensions() {
    val failIfCalled: () -> Int = { throw AssertionError("Should not query SdkExtensions") }

    assertThat(HttpEngineAvailability.isAvailable(Build.VERSION_CODES.N, failIfCalled)).isFalse()
    assertThat(HttpEngineAvailability.isAvailable(Build.VERSION_CODES.R, failIfCalled)).isFalse()
  }

  @Test
  fun testIsAvailable_sToT_checksSExtensionVersion() {
    for (sdkInt in Build.VERSION_CODES.S..Build.VERSION_CODES.TIRAMISU) {
      assertThat(HttpEngineAvailability.isAvailable(sdkInt) { 0 }).isFalse()
      assertThat(HttpEngineAvailability.isAvailable(sdkInt) { 6 }).isFalse()
      assertThat(HttpEngineAvailability.isAvailable(sdkInt) { 7 }).isTrue()
      assertThat(HttpEngineAvailability.isAvailable(sdkInt) { 12 }).isTrue()
    }
  }

  @Test
  fun testIsAvailable_uAndAbove_returnsTrueWithoutCheckingExtensions() {
    val failIfCalled: () -> Int = { throw AssertionError("Should not query SdkExtensions") }

    assertThat(
        HttpEngineAvailability.isAvailable(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, failIfCalled)
      )
      .isTrue()
    assertThat(
        HttpEngineAvailability.isAvailable(Build.VERSION_CODES.UPSIDE_DOWN_CAKE + 2, failIfCalled)
      )
      .isTrue()
  }
}
