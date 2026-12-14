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

import android.net.http.CallbackException
import android.net.http.HttpException
import android.net.http.NetworkException
import android.net.http.QuicException
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@RequiresHttpEngine("Directly uses android.net.http exception types")
class HttpExceptionMapperTest {

  @get:Rule val requiresHttpEngine = RequiresHttpEngineRule()

  @Test
  fun toOkHttpIOException_hostnameNotResolved_mapsToUnknownHostException() {
    val original = FakeNetworkException(NetworkException.ERROR_HOSTNAME_NOT_RESOLVED, "dns failed")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(UnknownHostException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("dns failed")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_connectionRefused_mapsToConnectException() {
    val original = FakeNetworkException(NetworkException.ERROR_CONNECTION_REFUSED, "refused")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(ConnectException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("refused")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_timedOut_mapsToSocketTimeoutException() {
    val original = FakeNetworkException(NetworkException.ERROR_TIMED_OUT, "timed out")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(SocketTimeoutException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("timed out")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_connectionTimedOut_mapsToSocketTimeoutException() {
    val original =
      FakeNetworkException(NetworkException.ERROR_CONNECTION_TIMED_OUT, "connect timed out")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(SocketTimeoutException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("connect timed out")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_connectionReset_mapsToSocketException() {
    val original = FakeNetworkException(NetworkException.ERROR_CONNECTION_RESET, "reset")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(SocketException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("reset")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_addressUnreachable_mapsToNoRouteToHostException() {
    val original = FakeNetworkException(NetworkException.ERROR_ADDRESS_UNREACHABLE, "unreachable")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(NoRouteToHostException::class.java)
    assertThat(mapped).isInstanceOf(SocketException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("unreachable")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_internetDisconnected_mapsToIOException() {
    val original = FakeNetworkException(NetworkException.ERROR_INTERNET_DISCONNECTED, "offline")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("offline")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_networkChanged_mapsToIOException() {
    val original = FakeNetworkException(NetworkException.ERROR_NETWORK_CHANGED, "network changed")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("network changed")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_connectionClosed_mapsToIOException() {
    val original = FakeNetworkException(NetworkException.ERROR_CONNECTION_CLOSED, "closed")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("closed")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_quicProtocolFailed_mapsToIOException() {
    val original = FakeNetworkException(NetworkException.ERROR_QUIC_PROTOCOL_FAILED, "quic failed")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("quic failed")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_other_mapsToIOException() {
    val original = FakeNetworkException(NetworkException.ERROR_OTHER, "net::ERR_CERT_INVALID")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("net::ERR_CERT_INVALID")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_unknownNetworkErrorCode_mapsToIOException() {
    val original = FakeNetworkException(code = 999, message = "future error")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("future error")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_quicExceptionWithQuicProtocolFailed_mapsToIOException() {
    val original = FakeQuicException(NetworkException.ERROR_QUIC_PROTOCOL_FAILED, "quic error")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("quic error")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_quicExceptionWithNetworkChanged_mapsToIOException() {
    val original = FakeQuicException(NetworkException.ERROR_NETWORK_CHANGED, "quic network changed")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("quic network changed")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_quicExceptionWithTimedOut_mapsToSocketTimeoutException() {
    val original = FakeQuicException(NetworkException.ERROR_TIMED_OUT, "quic timeout")

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(SocketTimeoutException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("quic timeout")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_callbackExceptionWrappingUncheckedException_mapsToIOException() {
    val userCause = UnsupportedOperationException("Body is one-shot")
    val original = FakeCallbackException("Exception received from UploadDataProvider", userCause)

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("Exception received from UploadDataProvider")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
    assertThat(mapped.cause).hasCauseThat().isSameInstanceAs(userCause)
  }

  @Test
  fun toOkHttpIOException_callbackExceptionWrappingIOException_preservesCallbackExceptionAsCause() {
    val userCause = ConnectException("inner connect error")
    val original = FakeCallbackException("Exception received from UploadDataProvider", userCause)

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("Exception received from UploadDataProvider")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
    assertThat(mapped.cause).hasCauseThat().isSameInstanceAs(userCause)
  }

  @Test
  fun toOkHttpIOException_callbackExceptionWithNullMessageAndCause_mapsToIOException() {
    val original = FakeCallbackException(message = null, cause = null)

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isNull()
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_plainHttpException_mapsToIOException() {
    val original = HttpException("generic http exception", null)

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped.javaClass).isEqualTo(IOException::class.java)
    assertThat(mapped).hasMessageThat().isEqualTo("generic http exception")
    assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
  }

  @Test
  fun toOkHttpIOException_nullMessage_preservesNullMessageWithoutClassNamePrefix() {
    val cases =
      listOf(
        NetworkException.ERROR_HOSTNAME_NOT_RESOLVED to UnknownHostException::class.java,
        NetworkException.ERROR_CONNECTION_REFUSED to ConnectException::class.java,
        NetworkException.ERROR_TIMED_OUT to SocketTimeoutException::class.java,
        NetworkException.ERROR_CONNECTION_TIMED_OUT to SocketTimeoutException::class.java,
        NetworkException.ERROR_CONNECTION_RESET to SocketException::class.java,
        NetworkException.ERROR_ADDRESS_UNREACHABLE to NoRouteToHostException::class.java,
        NetworkException.ERROR_OTHER to IOException::class.java,
      )

    for ((errorCode, expectedClass) in cases) {
      val original = FakeNetworkException(errorCode, message = null)
      val mapped = HttpExceptionMapper.toOkHttpIOException(original)

      assertThat(mapped.javaClass).isEqualTo(expectedClass)
      assertThat(mapped).hasMessageThat().isNull()
      assertThat(mapped).hasCauseThat().isSameInstanceAs(original)
    }
  }

  @Test
  fun toOkHttpIOException_messageDoesNotIncludeOriginalExceptionClassName() {
    val rawMessage =
      "Exception in CronetUrlRequest: net::ERR_CONNECTION_REFUSED, ErrorCode=7. " +
        "InternalErrorCode=-102. Retryable=false"
    val original = FakeNetworkException(NetworkException.ERROR_CONNECTION_REFUSED, rawMessage)

    val mapped = HttpExceptionMapper.toOkHttpIOException(original)

    assertThat(mapped).hasMessageThat().isEqualTo(rawMessage)
    assertThat(mapped).hasMessageThat().doesNotContain(original.javaClass.name)
  }

  private class FakeNetworkException(
    private val code: Int,
    message: String?,
    cause: Throwable? = null,
    private val retryable: Boolean = false,
  ) : NetworkException(message, cause) {
    override fun getErrorCode(): Int = code

    override fun isImmediatelyRetryable(): Boolean = retryable
  }

  private class FakeQuicException(
    private val code: Int,
    message: String?,
    cause: Throwable? = null,
    private val retryable: Boolean = false,
  ) : QuicException(message, cause) {
    override fun getErrorCode(): Int = code

    override fun isImmediatelyRetryable(): Boolean = retryable
  }

  private class FakeCallbackException(message: String?, cause: Throwable?) :
    CallbackException(message, cause)
}
