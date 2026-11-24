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
import android.os.ext.SdkExtensions
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting

/** Checks whether Android's platform `android.net.http.HttpEngine` API is available at runtime. */
internal object HttpEngineAvailability {
  private const val MIN_SDK_WITHOUT_EXTENSIONS = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
  private const val MIN_SDK_WITH_EXTENSIONS = Build.VERSION_CODES.S
  private const val MIN_S_EXTENSION_VERSION = 7

  /**
   * Returns `true` if `android.net.http.HttpEngine` is available on this device, i.e. the device is
   * running Android 14 (API level 34) or higher, or Android 12–13 (API levels 31–33) with S
   * extensions version 7 or higher.
   */
  @ChecksSdkIntAtLeast(api = MIN_S_EXTENSION_VERSION, extension = MIN_SDK_WITH_EXTENSIONS)
  fun isAvailable(): Boolean = isAvailable(Build.VERSION.SDK_INT, ::getSExtensionVersion)

  @VisibleForTesting
  fun isAvailable(sdkInt: Int, getSExtensionVersion: () -> Int): Boolean =
    sdkInt >= MIN_SDK_WITHOUT_EXTENSIONS ||
      (sdkInt >= MIN_SDK_WITH_EXTENSIONS && getSExtensionVersion() >= MIN_S_EXTENSION_VERSION)

  private fun getSExtensionVersion(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      Api30Impl.getSExtensionVersion()
    } else {
      0
    }

  // Isolate the SdkExtensions call in a separate class so ART on API levels < 30 does not need to
  // resolve android.os.ext.SdkExtensions while verifying HttpEngineAvailability.
  @RequiresApi(Build.VERSION_CODES.R)
  private object Api30Impl {
    fun getSExtensionVersion(): Int = SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S)
  }
}
