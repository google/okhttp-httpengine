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
import android.util.Log
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.io.ByteStreams
import com.google.common.truth.Truth.assertThat
import com.google.net.cronet.testing.CronetEngineTestAppRule
import java.security.KeyFactory
import java.security.KeyPair
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Locale
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.Sink
import okio.Timeout
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.runners.Parameterized.Parameter
import org.junit.runners.Parameterized.Parameters

/**
 * A benchmark test that measures the time it takes the bridge to read a large response body from a
 * local test server.
 *
 * To get meaningful results, this benchmark should be run on a real device, with
 * [Fixed Performance Mode](https://developer.android.com/games/optimize/adpf/fixed-performance-mode)
 * enabled, e.g. `adb shell cmd power set-fixed-performance-mode-enabled true`. Validate it's
 * enabled by checking that CPU clocks are locked. If they are not, try rebooting the device, and
 * enabling the mode again. Check if device is overheating, e.g. `adb shell dumpsys thermalservice`.
 * It's also recommended to stop all background work, e.g. `adb shell am kill-all`, enable Airplane
 * mode, and keep the screen on. This produces more stable results with lower variance, which are
 * capable of indicating smaller performance changes with higher confidence.
 *
 * You may want to increase the response size (e.g. 100-250mb) when running on a local device.
 * Larger response sizes tend to be more sensitive to the performance changes. This benchmark seems
 * to have a fixed overhead, so increasing the response size helps to reduce its influence.
 *
 * The benchmark results (read duration in milliseconds) are output to the Logcat, one line for each
 * iteration. The benchmark is run with 5 warmup iterations and 10 test iterations.
 *
 * At the time of writing, this benchmark was used to measure the performance impact of changing
 * bridge buffer when reading the response body from Cronet, see
 * [google/cronet-transport-for-okhttp#47](https://github.com/google/cronet-transport-for-okhttp/issues/47).
 *
 * This benchmark must be run on API 33+ devices because it uses [Thread.onSpinWait].
 */
@RunWith(Parameterized::class)
// This test suite relies on the Network Security Config to trust the test certificates for HTTPS
// operation. Network Security Config is only supported on Android API 24+.
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.N)
class LargeReadBenchmarkTest {

  @get:Rule val server = MockWebServer()

  @get:Rule val cronetEngineRule = CronetEngineTestAppRule()

  @JvmField @Parameter(0) var iterationName: String = ""

  @JvmField @Parameter(1) var responseSizeMb: Int = 0

  @JvmField @Parameter(2) var protocol: Protocol = Protocol.HTTP_1_1

  /**
   * Every time OkHttp completes a read, we will spin loop for this amount of time. This can be used
   * to simulate work being done on the OkHttp caller threads in between reads.
   */
  @JvmField @Parameter(3) var workDurationUs: Int = 0

  /**
   * Enables HTTPS on the test server. Separately, the test certificate is also specified in the
   * Network Security Config of the APK under test so that the client will trust it.
   */
  @Before
  fun setUpHttps() {
    val context = InstrumentationRegistry.getInstrumentation().context

    val certificate =
      context.resources.openRawResource(R.raw.localhost_cert).use { certIs ->
        val certificateFactory = CertificateFactory.getInstance("X.509")
        certificateFactory.generateCertificate(certIs) as X509Certificate
      }

    val privateKey =
      context.resources.openRawResource(R.raw.localhost_key).use { keyIs ->
        val keySpec = PKCS8EncodedKeySpec(ByteStreams.toByteArray(keyIs))
        KeyFactory.getInstance("RSA").generatePrivate(keySpec)
      }

    val keyPair = KeyPair(certificate.publicKey, privateKey)
    val heldCertificate = HeldCertificate(keyPair, certificate)
    val handshakeCertificates =
      HandshakeCertificates.Builder().heldCertificate(heldCertificate).build()

    if (protocol == Protocol.HTTP_1_1) {
      server.protocols = listOf(Protocol.HTTP_1_1)
    } else {
      // MockWebServer requires the list to contain Protocol.HTTP_1_1.
      server.protocols = listOf(protocol, Protocol.HTTP_1_1)
    }

    server.useHttps(handshakeCertificates.sslSocketFactory(), false)
  }

  @Test
  fun testCronetInterceptor() {
    val callFactory: Call.Factory =
      OkHttpClient.Builder()
        .addInterceptor(CronetInterceptor.newBuilder(cronetEngineRule.engine).build())
        .build()
    runAndMeasure("CronetInterceptor", callFactory)
  }

  @Test
  fun testOkHttpClient() {
    val callFactory: Call.Factory = OkHttpClient.Builder().build()
    runAndMeasure("OkHttpClient", callFactory)
  }

  private fun runAndMeasure(testName: String, callFactory: Call.Factory) {
    val responseSizeBytes = responseSizeMb * 1024 * 1024
    val responseBody = TestUtils.generateRandomBytes(responseSizeBytes)

    server.enqueue(
      MockResponse()
        .setBody(responseBody)
        .clearHeaders()
        .addHeader("content-length", responseSizeBytes.toString())
    )

    val request = Request.Builder().url(server.url("/")).build()
    val call = callFactory.newCall(request)
    val response = call.execute()
    val sink = BlackholeSinkWithWork()

    val readStartNs = System.nanoTime()
    val bytesRead = response.body.source().readAll(sink)
    val readEndNs = System.nanoTime()

    logResults(testName, sink.readsCount, response.protocol, readStartNs, readEndNs)

    assertThat(response.code).isEqualTo(200)
    assertThat(bytesRead).isEqualTo(responseSizeBytes.toLong())
    assertThat(response.protocol).isEqualTo(protocol)
    assertThat(server.takeRequest().handshake).isNotNull()
  }

  private fun logResults(
    testName: String,
    readsCount: Int,
    protocol: Protocol,
    readStartNs: Long,
    readEndNs: Long,
  ) {
    val readDurationMs = (readEndNs - readStartNs) / 1_000_000L

    val workDurationString = if (workDurationUs > 0) "${workDurationUs}us" else "no"

    Log.e(
      "LargeReadBenchmarkTest",
      String.format(
        Locale.US,
        "%s - %s - %dMB response, %d reads, %s, %s work, read duration: %dms",
        testName,
        iterationName,
        responseSizeMb,
        readsCount,
        protocol,
        workDurationString,
        readDurationMs,
      ),
    )
  }

  /**
   * A sink that does CPU intensive work on each read, which is intended to simulate response
   * parsing by a consumer application. On each read, it first discards all bytes written to it and
   * then occupies the CPU for [workDurationUs].
   */
  private inner class BlackholeSinkWithWork : Sink {

    var readsCount = 0

    override fun write(source: Buffer, byteCount: Long) {
      source.skip(byteCount)
      readsCount++
      if (workDurationUs > 0) {
        doWork()
      }
    }

    private fun doWork() {
      val startNs = System.nanoTime()
      while (System.nanoTime() - startNs < workDurationUs * 1000) {
        // Ideally we should call Thread#onSpinWait() here, but that requires API 33+.
      }
    }

    override fun flush() {
      // Do nothing
    }

    override fun timeout(): Timeout {
      return Timeout.NONE
    }

    override fun close() {
      // Do nothing
    }
  }

  companion object {
    @Parameters(name = "{0}")
    @JvmStatic
    fun parameters(): Collection<Array<Any>> {
      val runs = 1
      val response1mb = 1
      val response5mb = 5
      val response10mb = 10
      val noWork = 0
      val work20us = 20
      val work100us = 100
      val work200us = 200

      val params = mutableListOf<Array<Any>>()
      var caseId = 1

      params.addAll(params(caseId++, runs, response1mb, Protocol.HTTP_1_1, noWork))
      params.addAll(params(caseId++, runs, response5mb, Protocol.HTTP_1_1, noWork))
      params.addAll(params(caseId++, runs, response10mb, Protocol.HTTP_1_1, noWork))
      params.addAll(params(caseId++, runs, response10mb, Protocol.HTTP_1_1, work20us))
      params.addAll(params(caseId++, runs, response10mb, Protocol.HTTP_1_1, work100us))
      params.addAll(params(caseId++, runs, response10mb, Protocol.HTTP_1_1, work200us))
      params.addAll(params(caseId++, runs, response1mb, Protocol.HTTP_2, noWork))
      params.addAll(params(caseId++, runs, response5mb, Protocol.HTTP_2, noWork))
      params.addAll(params(caseId++, runs, response10mb, Protocol.HTTP_2, noWork))
      params.addAll(params(caseId++, runs, response10mb, Protocol.HTTP_2, work20us))
      params.addAll(params(caseId++, runs, response10mb, Protocol.HTTP_2, work100us))
      params.addAll(params(caseId++, runs, response10mb, Protocol.HTTP_2, work200us))

      return params
    }

    private fun params(
      caseId: Int,
      runs: Int,
      responseSizeMb: Int,
      protocol: Protocol,
      workDurationUs: Int,
    ): Collection<Array<Any>> {
      val parameters = mutableListOf<Array<Any>>()
      for (i in 1..runs) {
        val testName = String.format(Locale.US, "TestCase#%02d - Run#%02d", caseId, i)
        parameters.add(arrayOf(testName, responseSizeMb, protocol, workDurationUs))
      }
      return parameters
    }
  }
}
