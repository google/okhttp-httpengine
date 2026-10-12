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

import com.google.common.truth.Truth.assertThat
import java.util.Random
import kotlin.math.min
import okio.Buffer

object TestUtils {

  /**
   * Generates a buffer with random bytes.
   *
   * @param byteCount The number of bytes to generate.
   * @return A buffer with random bytes.
   */
  @JvmStatic
  fun generateRandomBytes(byteCount: Int): Buffer {
    val buffer = Buffer()
    val bytes = ByteArray(8192)
    val random = Random()

    while (buffer.size < byteCount) {
      random.nextBytes(bytes)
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
  @JvmStatic
  fun generateRandomBytesArray(byteCount: Int): ByteArray {
    return generateRandomBytes(byteCount).readByteArray()
  }
}
