/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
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
import androidx.annotation.RequiresApi
import com.google.common.truth.Truth.assertThat
import kotlin.math.min
import kotlin.random.Random
import okio.Buffer

object TestUtils {
  private const val MIN_S_EXTENSION_VERSION = 7

  /**
   * Returns the S SDK extension version on Android 11 (API level 30) and above, or `0` on older
   * versions.
   */
  fun getSExtensionVersion(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      Api30Impl.getSExtensionVersion()
    } else {
      0
    }

  /**
   * Returns `true` if Android's platform `android.net.http.HttpEngine` API is available on this
   * device, i.e. Android 14 (API level 34) or higher, or Android 12–13 (API levels 31–33) with S
   * extension version 7 or higher.
   */
  fun isHttpEngineAvailable(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
      (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        getSExtensionVersion() >= MIN_S_EXTENSION_VERSION)

  // Isolate the SdkExtensions call in a separate class so ART on API levels < 30 does not need to
  // resolve android.os.ext.SdkExtensions while verifying TestUtils.
  @RequiresApi(Build.VERSION_CODES.R)
  private object Api30Impl {
    fun getSExtensionVersion(): Int = SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S)
  }

  /**
   * Generates a buffer with random bytes.
   *
   * @param byteCount The number of bytes to generate.
   * @return A buffer with random bytes.
   */
  fun generateRandomBytes(byteCount: Int): Buffer {
    val buffer = Buffer()
    val bytes = ByteArray(8192)

    while (buffer.size < byteCount) {
      Random.nextBytes(bytes)
      val remaining = byteCount - buffer.size.toInt()
      val toWrite = min(bytes.size, remaining)
      buffer.write(bytes, 0, toWrite)
    }

    assertThat(buffer.size).isEqualTo(byteCount.toLong())

    return buffer
  }

  /**
   * Generates an array with random bytes.
   *
   * @param byteCount The number of bytes to generate.
   * @return An array with random bytes.
   */
  fun generateRandomBytesArray(byteCount: Int): ByteArray =
    generateRandomBytes(byteCount).readByteArray()
}
