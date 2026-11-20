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

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
  @Test
  fun sendPostRequest_roundTripsWithLocalServer() {
    val expectedRequestBody = "Hello from okhttp-httpengine!"
    val expectedResponseBody = "Hello from test server!"
    val executor = Executors.newSingleThreadExecutor()

    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { serverSocket ->
      serverSocket.soTimeout = 10_000
      val serverFuture =
        executor.submit<Pair<String, String>> {
          serverSocket.accept().use { socket ->
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readHttpLine(input)
            var contentLength = 0
            while (true) {
              val line = readHttpLine(input)
              if (line.isEmpty()) break
              if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(":").trim().toInt()
              }
            }
            val bodyBytes = input.readNBytes(contentLength)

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

            Pair(requestLine, String(bodyBytes, UTF_8))
          }
        }

      try {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val url = "http://127.0.0.1:${serverSocket.localPort}/test"
        val actualResponseBody = EntryPoint.sendPostRequest(context, url, expectedRequestBody)
        assertEquals(expectedResponseBody, actualResponseBody)

        val (requestLine, actualRequestBody) = serverFuture.get(10, TimeUnit.SECONDS)
        assertEquals("POST /test HTTP/1.1", requestLine)
        assertEquals(expectedRequestBody, actualRequestBody)
      } finally {
        executor.shutdownNow()
      }
    }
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
