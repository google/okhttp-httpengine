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

import java.io.Closeable

/** Closes this, ignoring any checked exceptions. */
internal fun Closeable.closeQuietly() {
  try {
    close()
  } catch (rethrown: RuntimeException) {
    throw rethrown
  } catch (_: Exception) {}
}

/**
 * Executes [block], closing this [Closeable] via [closeQuietly] only if [block] throws.
 *
 * Use this when processing a response resource (such as an `HttpEngineBodySource` or
 * `ResponseBody`) before transferring ownership to the caller (for example during response
 * conversion, cookie persistence, or follow-up/authentication handling). Because ownership has not
 * yet been handed off, an exception thrown here would otherwise leak underlying resources (such as
 * an uncanceled `UrlRequest`, retained direct buffer, or armed `CallTimeout.Watcher`), matching
 * OkHttp's response-body ownership model.
 *
 * On failure, checked exceptions from `close()` are ignored while any unchecked failure
 * (`RuntimeException` or `Error`) is attached via [Throwable.addSuppressed] so the original
 * exception is never masked. On normal completion (including a non-local `return` from [block]),
 * this resource is left open so ownership transfers cleanly to the caller.
 */
internal inline fun <R> Closeable.closeQuietlyOnThrow(block: () -> R): R =
  try {
    block()
  } catch (t: Throwable) {
    try {
      closeQuietly()
    } catch (suppressed: Throwable) {
      t.addSuppressed(suppressed)
    }
    throw t
  }
