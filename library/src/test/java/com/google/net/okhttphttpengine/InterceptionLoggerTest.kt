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

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.lang.reflect.Modifier
import java.net.InetAddress
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InterceptionLoggerTest {

  private val defaultRequest = Request.Builder().url("https://example.test/path").build()

  private data class LoggedEntry(
    val isWarn: Boolean,
    val tag: String,
    val message: String,
    val throwable: Throwable,
  )

  private fun captureLogToLogcat(
    interception: HttpEngineInterceptor.Interception
  ): List<LoggedEntry> {
    val entries = mutableListOf<LoggedEntry>()
    InterceptionLogger.logToLogcat(
      interception = interception,
      logInfo = { tag, message, throwable ->
        entries.add(LoggedEntry(isWarn = false, tag, message, throwable))
      },
      logWarn = { tag, message, throwable ->
        entries.add(LoggedEntry(isWarn = true, tag, message, throwable))
      },
    )
    return entries
  }

  private fun evaluateShouldUseHttpEngine(
    interceptor: HttpEngineInterceptor,
    httpEngineAvailable: Boolean,
    request: Request = defaultRequest,
    configureClient: OkHttpClient.Builder.() -> Unit = {},
  ): Boolean {
    var result: Boolean? = null
    val okHttpResponse =
      Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body("okhttp".toResponseBody(null))
        .build()
    val client =
      OkHttpClient.Builder()
        .apply(configureClient)
        .addInterceptor { chain ->
          result = interceptor.shouldUseHttpEngine(chain, httpEngineAvailable)
          okHttpResponse
        }
        .build()
    val response = client.newCall(request).execute()
    assertThat(response).isSameInstanceAs(okHttpResponse)
    return checkNotNull(result)
  }

  @Test
  fun testLogToLogcat_isJvmStatic() {
    val method =
      InterceptionLogger::class
        .java
        .getMethod("logToLogcat", HttpEngineInterceptor.Interception::class.java)
    assertThat(Modifier.isStatic(method.modifiers)).isTrue()
  }

  @Test
  fun testLogToLogcat_supportedRequest_logsInfoWithMethodFullUrlAndStackTrace() {
    val url = "https://example.test:8443/api/v1/items?query=value&token=secret#frag"
    val request =
      Request.Builder().url(url).post("payload".toRequestBody("text/plain".toMediaType())).build()
    var loggedEntries: List<LoggedEntry> = emptyList()
    var observedUseHttpEngineAfter: Boolean? = null
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          loggedEntries = captureLogToLogcat(interception)
          observedUseHttpEngineAfter = interception.useHttpEngine
        }
        .build()

    val useHttpEngine =
      evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = true, request = request)

    assertThat(useHttpEngine).isTrue()
    assertThat(observedUseHttpEngineAfter).isTrue()
    assertThat(loggedEntries).hasSize(1)
    val entry = loggedEntries.single()
    assertThat(entry.isWarn).isFalse()
    assertThat(entry.tag).isEqualTo("HttpEngineTransportForOkHttp")
    assertThat(entry.message).isEqualTo("Using HttpEngine for POST $url")
    assertThat(entry.throwable).isInstanceOf(Exception::class.java)
    assertThat(entry.throwable.stackTrace.map { it.methodName })
      .contains("testLogToLogcat_supportedRequest_logsInfoWithMethodFullUrlAndStackTrace")
  }

  @Test
  fun testLogToLogcat_supportedRequestOverriddenToFalse_logsInfoWithOverrideNote() {
    val url = "https://example.test/path?a=1"
    val request = Request.Builder().url(url).delete().build()
    var loggedEntries: List<LoggedEntry> = emptyList()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          interception.useHttpEngine = false
          loggedEntries = captureLogToLogcat(interception)
        }
        .build()

    val useHttpEngine =
      evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = true, request = request)

    assertThat(useHttpEngine).isFalse()
    val entry = loggedEntries.single()
    assertThat(entry.isWarn).isFalse()
    assertThat(entry.tag).isEqualTo("HttpEngineTransportForOkHttp")
    assertThat(entry.message)
      .isEqualTo("Falling back to OkHttp (overridden via useHttpEngine = false) for DELETE $url")
    assertThat(entry.throwable).isInstanceOf(Exception::class.java)
  }

  @Test
  fun testLogToLogcat_singleUnsupportedReason_logsWarningWithReasonMethodFullUrlAndStackTrace() {
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    val url = "https://example.test/api?k=v"
    val request = Request.Builder().url(url).get().build()
    var loggedEntries: List<LoggedEntry> = emptyList()
    var observedUseHttpEngineAfter: Boolean? = null
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          loggedEntries = captureLogToLogcat(interception)
          observedUseHttpEngineAfter = interception.useHttpEngine
        }
        .build()

    val useHttpEngine =
      evaluateShouldUseHttpEngine(
        interceptor,
        httpEngineAvailable = true,
        request = request,
        configureClient = { dns(customDns) },
      )

    assertThat(useHttpEngine).isFalse()
    assertThat(observedUseHttpEngineAfter).isFalse()
    assertThat(loggedEntries).hasSize(1)
    val entry = loggedEntries.single()
    assertThat(entry.isWarn).isTrue()
    assertThat(entry.tag).isEqualTo("HttpEngineTransportForOkHttp")
    assertThat(entry.message)
      .isEqualTo("Falling back to OkHttp for GET $url; unsupported reasons: [CustomDns]")
    assertThat(entry.throwable).isInstanceOf(Exception::class.java)
    assertThat(entry.throwable.stackTrace.map { it.methodName })
      .contains(
        "testLogToLogcat_singleUnsupportedReason_logsWarningWithReasonMethodFullUrlAndStackTrace"
      )
  }

  @Test
  fun testLogToLogcat_multipleUnsupportedReasons_logsWarningListingAllReasonsSorted() {
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    val request =
      Request.Builder()
        .url("https://example.test/multi?x=1&y=2")
        .header("Accept-Encoding", "gzip")
        .build()
    var loggedEntries: List<LoggedEntry> = emptyList()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception -> loggedEntries = captureLogToLogcat(interception) }
        .build()

    val useHttpEngine =
      evaluateShouldUseHttpEngine(
        interceptor,
        httpEngineAvailable = false,
        request = request,
        configureClient = {
          dns(customDns)
          retryOnConnectionFailure(false)
        },
      )

    assertThat(useHttpEngine).isFalse()
    val entry = loggedEntries.single()
    assertThat(entry.isWarn).isTrue()
    assertThat(entry.tag).isEqualTo("HttpEngineTransportForOkHttp")
    assertThat(entry.message)
      .isEqualTo(
        "Falling back to OkHttp for GET https://example.test/multi?x=1&y=2;" +
          " unsupported reasons: [CustomDns, ExplicitAcceptEncodingHeader," +
          " HttpEngineUnavailable, RetryOnConnectionFailureDisabled]"
      )
    assertThat(entry.throwable).isInstanceOf(Exception::class.java)
  }

  @Test
  fun testLogToLogcat_unsupportedRequestOverriddenToTrue_logsWarningWithOverrideNoteAndReasons() {
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    var loggedEntries: List<LoggedEntry> = emptyList()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          interception.useHttpEngine = true
          loggedEntries = captureLogToLogcat(interception)
        }
        .build()

    val useHttpEngine =
      evaluateShouldUseHttpEngine(
        interceptor,
        httpEngineAvailable = true,
        configureClient = { dns(customDns) },
      )

    assertThat(useHttpEngine).isTrue()
    val entry = loggedEntries.single()
    assertThat(entry.isWarn).isTrue()
    assertThat(entry.tag).isEqualTo("HttpEngineTransportForOkHttp")
    assertThat(entry.message)
      .isEqualTo(
        "Using HttpEngine (overridden via useHttpEngine = true)" +
          " for GET https://example.test/path; unsupported reasons: [CustomDns]"
      )
    assertThat(entry.throwable).isInstanceOf(Exception::class.java)
  }

  @Test
  fun testLogToLogcat_functionReferencePassedToSetOnIntercept_preservesDecision() {
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    val interceptor =
      HttpEngineInterceptor.Builder().setOnIntercept(InterceptionLogger::logToLogcat).build()

    assertThat(evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = true)).isTrue()
    assertThat(evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = false)).isFalse()
    assertThat(
        evaluateShouldUseHttpEngine(
          interceptor,
          httpEngineAvailable = true,
          configureClient = { dns(customDns) },
        )
      )
      .isFalse()
  }
}
