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
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HttpEngineInterceptorTest {

  private val defaultRequest = Request.Builder().url("https://example.test/path").build()
  private val okHttpResponse = fakeResponse(defaultRequest, code = 201, body = "okhttp")

  private fun evaluateShouldUseHttpEngine(
    interceptor: HttpEngineInterceptor,
    httpEngineAvailable: Boolean,
    request: Request = defaultRequest,
  ): Pair<Boolean, Interceptor.Chain> {
    var result: Boolean? = null
    val interceptedChain = AtomicReference<Interceptor.Chain>()
    val client =
      OkHttpClient.Builder()
        .addInterceptor { chain ->
          interceptedChain.set(chain)
          result = interceptor.shouldUseHttpEngine(chain, httpEngineAvailable)
          okHttpResponse
        }
        .build()
    val response = client.newCall(request).execute()
    assertThat(response).isSameInstanceAs(okHttpResponse)
    return checkNotNull(result) to checkNotNull(interceptedChain.get())
  }

  @Test
  fun testShouldUseHttpEngine_defaultCallback_httpEngineAvailable_returnsTrue() {
    val (useHttpEngine, _) =
      evaluateShouldUseHttpEngine(HttpEngineInterceptor(), httpEngineAvailable = true)

    assertThat(useHttpEngine).isTrue()
  }

  @Test
  fun testShouldUseHttpEngine_defaultCallback_httpEngineUnavailable_returnsFalse() {
    val (useHttpEngine, _) =
      evaluateShouldUseHttpEngine(HttpEngineInterceptor(), httpEngineAvailable = false)

    assertThat(useHttpEngine).isFalse()
  }

  @Test
  fun testShouldUseHttpEngine_onIntercept_httpEngineAvailable_defaultsToTrue() {
    var callbackCalls = 0
    var observedInitialUseHttpEngine: Boolean? = null
    var observedChain: Interceptor.Chain? = null
    var observedThread: Thread? = null

    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          callbackCalls++
          observedInitialUseHttpEngine = interception.useHttpEngine
          observedChain = interception.chain
          observedThread = Thread.currentThread()
        }
        .build()

    val (useHttpEngine, expectedChain) =
      evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = true)

    assertThat(useHttpEngine).isTrue()
    assertThat(callbackCalls).isEqualTo(1)
    assertThat(observedInitialUseHttpEngine).isTrue()
    assertThat(observedChain).isSameInstanceAs(expectedChain)
    assertThat(observedThread).isSameInstanceAs(Thread.currentThread())
  }

  @Test
  fun testShouldUseHttpEngine_onIntercept_httpEngineAvailable_overrideToFalse_returnsFalse() {
    var observedInitialUseHttpEngine: Boolean? = null
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitialUseHttpEngine = interception.useHttpEngine
          interception.useHttpEngine = false
        }
        .build()

    val (useHttpEngine, _) = evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = true)

    assertThat(observedInitialUseHttpEngine).isTrue()
    assertThat(useHttpEngine).isFalse()
  }

  @Test
  fun testShouldUseHttpEngine_onIntercept_httpEngineAvailable_toggleFalseThenTrue_returnsTrue() {
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          interception.useHttpEngine = false
          interception.useHttpEngine = true
        }
        .build()

    val (useHttpEngine, _) = evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = true)

    assertThat(useHttpEngine).isTrue()
  }

  @Test
  fun testShouldUseHttpEngine_onIntercept_httpEngineUnavailable_defaultsToFalse() {
    var callbackCalls = 0
    var observedInitialUseHttpEngine: Boolean? = null
    var observedChain: Interceptor.Chain? = null

    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          callbackCalls++
          observedInitialUseHttpEngine = interception.useHttpEngine
          observedChain = interception.chain
        }
        .build()

    val (useHttpEngine, expectedChain) =
      evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = false)

    assertThat(useHttpEngine).isFalse()
    assertThat(callbackCalls).isEqualTo(1)
    assertThat(observedInitialUseHttpEngine).isFalse()
    assertThat(observedChain).isSameInstanceAs(expectedChain)
  }

  @Test
  fun testShouldUseHttpEngine_onIntercept_httpEngineUnavailable_overrideToTrue_throws() {
    var callbackReachedEnd = false
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          assertThat(interception.useHttpEngine).isFalse()
          interception.useHttpEngine = true
          // Setting the property should not throw eagerly inside the setter.
          callbackReachedEnd = true
        }
        .build()

    val thrown =
      assertThrows(UnsupportedOperationException::class.java) {
        val unused = evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = false)
      }

    assertThat(callbackReachedEnd).isTrue()
    assertThat(thrown).hasMessageThat().contains("HttpEngine")
  }

  @Test
  fun testShouldUseHttpEngine_onIntercept_httpEngineUnavailable_toggleTrueThenFalse_returnsFalse() {
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          interception.useHttpEngine = true
          interception.useHttpEngine = false
        }
        .build()

    val (useHttpEngine, _) = evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = false)

    assertThat(useHttpEngine).isFalse()
  }

  @Test
  fun testShouldUseHttpEngine_onIntercept_throwsIOException_propagates() {
    val expected = IOException("boom")
    val interceptor = HttpEngineInterceptor.Builder().setOnIntercept { throw expected }.build()

    val thrown =
      assertThrows(IOException::class.java) {
        val unused = evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = true)
      }

    assertThat(thrown).isSameInstanceAs(expected)
  }

  @Test
  fun testShouldUseHttpEngine_onIntercept_throwsAfterForcingHttpEngine_propagatesOriginal() {
    val expected = IllegalStateException("callback failure")
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          interception.useHttpEngine = true
          throw expected
        }
        .build()

    val thrown =
      assertThrows(IllegalStateException::class.java) {
        val unused = evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = false)
      }

    assertThat(thrown).isSameInstanceAs(expected)
  }

  @Test
  fun testIntercept_overrideToFalse_proceedsToDownstreamInterceptor() {
    val downstreamCalls = AtomicInteger()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception -> interception.useHttpEngine = false }
        .build()
    val client =
      OkHttpClient.Builder()
        .addInterceptor(interceptor)
        .addInterceptor {
          downstreamCalls.incrementAndGet()
          okHttpResponse
        }
        .build()

    val response = client.newCall(defaultRequest).execute()

    assertThat(response).isSameInstanceAs(okHttpResponse)
    assertThat(downstreamCalls.get()).isEqualTo(1)
  }

  @Test
  fun testIntercept_onIntercept_throwsException_doesNotProceedToDownstreamInterceptor() {
    val expected = IOException("blocked")
    val downstreamCalls = AtomicInteger()
    val interceptor = HttpEngineInterceptor.Builder().setOnIntercept { throw expected }.build()
    val client =
      OkHttpClient.Builder()
        .addInterceptor(interceptor)
        .addInterceptor {
          downstreamCalls.incrementAndGet()
          okHttpResponse
        }
        .build()

    val thrown =
      assertThrows(IOException::class.java) {
        val unused = client.newCall(defaultRequest).execute()
      }

    assertThat(thrown).isSameInstanceAs(expected)
    assertThat(downstreamCalls.get()).isEqualTo(0)
  }

  @Test
  fun testBuilder_setOnIntercept_returnsSameInstanceForChaining() {
    val builder = HttpEngineInterceptor.Builder()

    assertThat(builder.setOnIntercept {}).isSameInstanceAs(builder)
    assertThat(builder.setOnIntercept()).isSameInstanceAs(builder)
  }

  @Test
  fun testBuilder_setOnIntercept_replacesPreviousCallbackAndDefaultResetsToNoOp() {
    var firstCalls = 0
    var secondCalls = 0
    val builder =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { firstCalls++ }
        .setOnIntercept { secondCalls++ }

    assertThat(evaluateShouldUseHttpEngine(builder.build(), httpEngineAvailable = true).first)
      .isTrue()
    assertThat(firstCalls).isEqualTo(0)
    assertThat(secondCalls).isEqualTo(1)

    val resetInterceptor = builder.setOnIntercept().build()
    assertThat(evaluateShouldUseHttpEngine(resetInterceptor, httpEngineAvailable = true).first)
      .isTrue()
    assertThat(firstCalls).isEqualTo(0)
    assertThat(secondCalls).isEqualTo(1)
  }

  @Test
  fun testBuilder_reuse_doesNotAffectPreviouslyBuiltInterceptors() {
    val builder = HttpEngineInterceptor.Builder()
    val invoked = mutableListOf<String>()

    val first = builder.setOnIntercept { invoked.add("first") }.build()
    val second =
      builder
        .setOnIntercept {
          invoked.add("second")
          it.useHttpEngine = false
        }
        .build()
    val reset = builder.setOnIntercept().build()

    assertThat(evaluateShouldUseHttpEngine(first, httpEngineAvailable = true).first).isTrue()
    assertThat(evaluateShouldUseHttpEngine(second, httpEngineAvailable = true).first).isFalse()
    assertThat(evaluateShouldUseHttpEngine(reset, httpEngineAvailable = true).first).isTrue()

    assertThat(invoked).containsExactly("first", "second").inOrder()
  }

  @Test
  fun testShouldUseHttpEngine_freshInterceptionPerCall() {
    val seenInterceptions = mutableListOf<HttpEngineInterceptor.Interception>()
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          seenInterceptions.add(interception)
          if (seenInterceptions.size == 1) {
            interception.useHttpEngine = false
          }
        }
        .build()

    assertThat(evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = true).first).isFalse()
    assertThat(evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = true).first).isTrue()

    assertThat(seenInterceptions).hasSize(2)
    assertThat(seenInterceptions[0]).isNotSameInstanceAs(seenInterceptions[1])
    assertThat(seenInterceptions[0].useHttpEngine).isFalse()
    assertThat(seenInterceptions[1].useHttpEngine).isTrue()
  }

  private fun fakeResponse(request: Request, code: Int, body: String): Response =
    Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(code)
      .message("OK")
      .body(body.toResponseBody(null))
      .build()
}
