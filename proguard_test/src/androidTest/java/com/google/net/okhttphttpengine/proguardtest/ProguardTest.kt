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

package com.google.net.okhttphttpengine.proguardtest

import android.os.Build
import android.os.ext.SdkExtensions
import androidx.annotation.RequiresApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProguardTest {
  private data class RecordedHttpRequest(
    val requestLine: String,
    val body: String,
    val sawFallbackHeader: Boolean,
  )

  @Test
  fun sendPostRequest_roundTripsWithLocalServer() {
    val expectedRequestBody = "Hello from okhttp-httpengine!"
    val expectedResponseBody = "Hello from test server!"
    val recorded =
      runWithLocalServer(expectedResponseBody) { url ->
        assertEquals(expectedResponseBody, EntryPoint.sendPostRequest(url, expectedRequestBody))
      }
    assertEquals("POST /test HTTP/1.1", recorded.requestLine)
    assertEquals(expectedRequestBody, recorded.body)
    assertEquals(!isHttpEngineAvailable(), recorded.sawFallbackHeader)
  }

  @Test
  fun sendPostRequestWithFallbackOverride_roundTripsViaOkHttpFallback() {
    val expectedRequestBody = "Hello from onIntercept fallback!"
    val expectedResponseBody = "Hello from test server!"
    val recorded =
      runWithLocalServer(expectedResponseBody) { url ->
        val actualResponseBody =
          EntryPoint.sendPostRequestWithFallbackOverride(
            url,
            expectedRequestBody,
            expectedInitialUseHttpEngine = isHttpEngineAvailable(),
          )
        assertEquals(expectedResponseBody, actualResponseBody)
      }
    assertEquals("POST /test HTTP/1.1", recorded.requestLine)
    assertEquals(expectedRequestBody, recorded.body)
    assertEquals(true, recorded.sawFallbackHeader)
  }

  private fun runWithLocalServer(
    expectedResponseBody: String,
    block: (url: String) -> Unit,
  ): RecordedHttpRequest {
    val executor = Executors.newSingleThreadExecutor()
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { serverSocket ->
      serverSocket.soTimeout = 10_000
      val serverFuture =
        executor.submit<RecordedHttpRequest> {
          serverSocket.accept().use { socket ->
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readHttpLine(input)
            var contentLength = 0
            var sawFallbackHeader = false
            while (true) {
              val line = readHttpLine(input)
              if (line.isEmpty()) break
              if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(":").trim().toInt()
              } else if (
                line.startsWith("${EntryPoint.FALLBACK_HEADER_NAME}:", ignoreCase = true)
              ) {
                sawFallbackHeader = line.substringAfter(":").trim() == "true"
              }
            }
            val bodyBytes = readExactBytes(input, contentLength)

            val responseBytes = expectedResponseBody.toByteArray(UTF_8)
            val responseHeaders =
              "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${responseBytes.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
            socket.getOutputStream().write(responseHeaders.toByteArray(UTF_8))
            socket.getOutputStream().write(responseBytes)
            socket.getOutputStream().flush()

            RecordedHttpRequest(requestLine, String(bodyBytes, UTF_8), sawFallbackHeader)
          }
        }

      try {
        block("http://127.0.0.1:${serverSocket.localPort}/test")
        return serverFuture.get(10, TimeUnit.SECONDS)
      } finally {
        executor.shutdownNow()
      }
    }
  }

  private fun isHttpEngineAvailable(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
      (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Api30Impl.getSExtensionVersion() >= 7)

  // Isolate the SdkExtensions call so ART on API levels < 30 does not need to resolve
  // android.os.ext.SdkExtensions while verifying ProguardTest.
  @RequiresApi(Build.VERSION_CODES.R)
  private object Api30Impl {
    fun getSExtensionVersion(): Int = SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S)
  }

  private fun readExactBytes(input: InputStream, length: Int): ByteArray {
    val result = ByteArray(length)
    var offset = 0
    while (offset < length) {
      val bytesRead = input.read(result, offset, length - offset)
      if (bytesRead == -1) break
      offset += bytesRead
    }
    return result.copyOf(offset)
  }

  private fun readHttpLine(input: InputStream): String {
    val buffer = ByteArrayOutputStream()
    while (true) {
      val b = input.read()
      if (b == -1 || b == '\n'.code) break
      buffer.write(b)
    }
    val bytes = buffer.toByteArray()
    val length =
      if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
    return String(bytes, 0, length, UTF_8)
  }
}
