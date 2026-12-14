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

import android.net.http.HttpException
import android.net.http.NetworkException
import android.os.Build
import androidx.annotation.RequiresExtension
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Translates HttpEngine [HttpException]s into standard OkHttp-compatible [IOException] subclasses.
 *
 * Every returned exception preserves the original [HttpException] as its [Throwable.cause] (using
 * [Throwable.initCause] for `java.net` exceptions whose constructors lack a `Throwable` overload on
 * minSdk 24 / Java 17) and preserves [HttpException.message] directly without prepending internal
 * platform exception class names.
 *
 * Only [NetworkException] error codes with unambiguous standard `java.net` equivalents are mapped
 * to specific subclasses:
 * - [NetworkException.ERROR_HOSTNAME_NOT_RESOLVED] -> [UnknownHostException]
 * - [NetworkException.ERROR_CONNECTION_REFUSED] -> [ConnectException]
 * - [NetworkException.ERROR_TIMED_OUT], [NetworkException.ERROR_CONNECTION_TIMED_OUT] ->
 *   [SocketTimeoutException]
 * - [NetworkException.ERROR_CONNECTION_RESET] -> [SocketException]
 * - [NetworkException.ERROR_ADDRESS_UNREACHABLE] -> [NoRouteToHostException] (a [SocketException])
 *
 * The following remain plain [IOException] (still wrapping the original [HttpException] as cause):
 * - [NetworkException.ERROR_INTERNET_DISCONNECTED] and [NetworkException.ERROR_NETWORK_CHANGED]:
 *   can occur during DNS lookup, connection setup, or active I/O, so no single subclass applies
 *   unambiguously.
 * - [NetworkException.ERROR_CONNECTION_CLOSED]: standard OkHttp surfaces clean peer closure before
 *   headers or on HTTP/2 streams as `IOException` rather than top-level `EOFException` or
 *   `SocketException`.
 * - [NetworkException.ERROR_QUIC_PROTOCOL_FAILED]: QUIC has no standard OkHttp equivalent and QUIC
 *   failures can be retryable transport errors rather than HTTP [java.net.ProtocolException]s.
 * - [NetworkException.ERROR_OTHER] and unknown future error codes: the public Android SDK
 *   [NetworkException] API only exposes [NetworkException.getErrorCode] and
 *   [NetworkException.isImmediatelyRetryable]; internal Cronet/Chromium error codes are not part of
 *   the public API. Consequently, `ERROR_OTHER` conflates TLS/SSL failures (certificate validation,
 *   hostname mismatch, TLS protocol errors), HTTP protocol errors (malformed responses, stray 407,
 *   truncated fixed/chunked bodies, oversized headers), content decoding errors, and empty
 *   responses. To avoid brittle parsing of undocumented internal exception messages across Android
 *   and Mainline versions, `ERROR_OTHER` is surfaced as [IOException].
 * - [android.net.http.CallbackException] and other non-[NetworkException] [HttpException]s: kept as
 *   [IOException] (never unwrapping non-[IOException] causes such as
 *   `UnsupportedOperationException` from rewinding a one-shot request body) so both
 *   `Call.execute()` and `Call.enqueue()` receive an [IOException] with the full cause chain
 *   intact.
 */
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
internal object HttpExceptionMapper {

  fun toOkHttpIOException(exception: HttpException): IOException {
    val message = exception.message
    if (exception !is NetworkException) {
      return IOException(message, exception)
    }

    val mapped: IOException =
      when (exception.errorCode) {
        NetworkException.ERROR_HOSTNAME_NOT_RESOLVED -> UnknownHostException(message)
        NetworkException.ERROR_CONNECTION_REFUSED -> ConnectException(message)
        NetworkException.ERROR_TIMED_OUT,
        NetworkException.ERROR_CONNECTION_TIMED_OUT -> SocketTimeoutException(message)
        NetworkException.ERROR_CONNECTION_RESET -> SocketException(message)
        NetworkException.ERROR_ADDRESS_UNREACHABLE -> NoRouteToHostException(message)
        else -> return IOException(message, exception)
      }
    mapped.initCause(exception)
    return mapped
  }
}
