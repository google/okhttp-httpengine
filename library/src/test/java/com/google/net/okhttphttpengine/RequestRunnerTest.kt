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
import android.net.http.HeaderBlock
import android.net.http.NetworkException
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import okio.Buffer
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.mockito.Mockito.mock

@RunWith(AndroidJUnit4::class)
@RequiresHttpEngine("Directly uses RequestRunner with android.net.http types")
class RequestRunnerTest {

  @get:Rule val requiresHttpEngine = RequiresHttpEngineRule()

  @get:Rule val globalTimeout = Timeout.seconds(5)

  private lateinit var eventQueue: CallbackEventQueue
  private lateinit var runner: RequestRunner

  @Before
  fun setUp() {
    eventQueue = CallbackEventQueue()
    runner =
      RequestRunner(
        urlRequest = dummyUrlRequest,
        readTimeoutMillis = 1_000,
        eventQueue = eventQueue,
        requestBodyWriter = null,
      )
  }

  @Test
  fun execute_failedWithHostnameNotResolved_throwsUnknownHostException() {
    val failure = FakeNetworkException(NetworkException.ERROR_HOSTNAME_NOT_RESOLVED, "dns failed")
    eventQueue.onFailed(dummyUrlRequest, null, failure)

    val thrown = assertThrows(UnknownHostException::class.java) { runner.execute() }

    assertThat(thrown).hasMessageThat().isEqualTo("dns failed")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  @Test
  fun execute_failedWithConnectionRefused_throwsConnectException() {
    val failure = FakeNetworkException(NetworkException.ERROR_CONNECTION_REFUSED, "refused")
    eventQueue.onFailed(dummyUrlRequest, null, failure)

    val thrown = assertThrows(ConnectException::class.java) { runner.execute() }

    assertThat(thrown).hasMessageThat().isEqualTo("refused")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  @Test
  fun execute_failedWithOther_throwsIOExceptionWithOriginalCause() {
    val failure = FakeNetworkException(NetworkException.ERROR_OTHER, "net::ERR_CERT_INVALID")
    eventQueue.onFailed(dummyUrlRequest, null, failure)

    val thrown = assertThrows(IOException::class.java) { runner.execute() }

    assertThat(thrown.javaClass).isEqualTo(IOException::class.java)
    assertThat(thrown).hasMessageThat().isEqualTo("net::ERR_CERT_INVALID")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  @Test
  fun execute_failedWithCallbackException_throwsIOExceptionPreservingCauseChain() {
    val rootCause = UnsupportedOperationException("Body is one-shot")
    val failure = FakeCallbackException("Exception received from UploadDataProvider", rootCause)
    eventQueue.onFailed(dummyUrlRequest, null, failure)

    val thrown = assertThrows(IOException::class.java) { runner.execute() }

    assertThat(thrown.javaClass).isEqualTo(IOException::class.java)
    assertThat(thrown).hasMessageThat().isEqualTo("Exception received from UploadDataProvider")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
    assertThat(thrown.cause).hasCauseThat().isSameInstanceAs(rootCause)
  }

  @Test
  fun bodyRead_failedWithConnectionReset_throwsSocketException() {
    val responseInfo = FakeUrlResponseInfo()
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val (_, source) = runner.execute()

    val failure = FakeNetworkException(NetworkException.ERROR_CONNECTION_RESET, "reset mid-body")
    eventQueue.onFailed(dummyUrlRequest, responseInfo, failure)

    val thrown = assertThrows(SocketException::class.java) { source.read(Buffer(), 1024) }

    assertThat(thrown.javaClass).isEqualTo(SocketException::class.java)
    assertThat(thrown).hasMessageThat().isEqualTo("reset mid-body")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  @Test
  fun bodyRead_failedWithTimedOut_throwsSocketTimeoutException() {
    val responseInfo = FakeUrlResponseInfo()
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val (_, source) = runner.execute()

    val failure = FakeNetworkException(NetworkException.ERROR_TIMED_OUT, "timed out mid-body")
    eventQueue.onFailed(dummyUrlRequest, responseInfo, failure)

    val thrown = assertThrows(SocketTimeoutException::class.java) { source.read(Buffer(), 1024) }

    assertThat(thrown).hasMessageThat().isEqualTo("timed out mid-body")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  @Test
  fun bodyRead_failedWithOther_throwsIOExceptionWithOriginalCause() {
    val responseInfo = FakeUrlResponseInfo()
    eventQueue.onResponseStarted(dummyUrlRequest, responseInfo)
    val (_, source) = runner.execute()

    val failure =
      FakeNetworkException(NetworkException.ERROR_OTHER, "net::ERR_CONTENT_LENGTH_MISMATCH")
    eventQueue.onFailed(dummyUrlRequest, responseInfo, failure)

    val thrown = assertThrows(IOException::class.java) { source.read(Buffer(), 1024) }

    assertThat(thrown.javaClass).isEqualTo(IOException::class.java)
    assertThat(thrown).hasMessageThat().isEqualTo("net::ERR_CONTENT_LENGTH_MISMATCH")
    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure)
  }

  private class FakeNetworkException(private val code: Int, message: String?) :
    NetworkException(message, null) {
    override fun getErrorCode(): Int = code

    override fun isImmediatelyRetryable(): Boolean = false
  }

  private class FakeCallbackException(message: String?, cause: Throwable?) :
    CallbackException(message, cause)

  private class FakeUrlResponseInfo : UrlResponseInfo() {
    override fun getUrl(): String = "https://example.test/"

    override fun getUrlChain(): List<String> = listOf("https://example.test/")

    override fun getHttpStatusCode(): Int = 200

    override fun getHttpStatusText(): String = "OK"

    override fun getHeaders(): HeaderBlock =
      object : HeaderBlock() {
        override fun getAsList(): List<Map.Entry<String, String>> = emptyList()

        override fun getAsMap(): Map<String, List<String>> = emptyMap()
      }

    override fun wasCached(): Boolean = false

    override fun getNegotiatedProtocol(): String = "http/1.1"

    override fun getReceivedByteCount(): Long = 0
  }

  companion object {
    // Lazy so loading RequestRunnerTest on devices without HttpEngine does not initialize
    // android.net.http.UrlRequest before RequiresHttpEngineRule skips the test.
    private val dummyUrlRequest: UrlRequest by lazy { mock(UrlRequest::class.java) }
  }
}
