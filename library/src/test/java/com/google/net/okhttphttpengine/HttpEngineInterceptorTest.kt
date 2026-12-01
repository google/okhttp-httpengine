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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.CertificatePinner
import okhttp3.ConnectionSpec
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSink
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
    configureClient: OkHttpClient.Builder.() -> Unit = {},
    configureCall: (Call) -> Unit = {},
    upstreamInterceptor: ((Interceptor.Chain) -> Response)? = null,
    getDefaultProxySelector: () -> ProxySelector? = ProxySelector::getDefault,
  ): Pair<Boolean, Interceptor.Chain> {
    var result: Boolean? = null
    val interceptedChain = AtomicReference<Interceptor.Chain>()
    val client =
      OkHttpClient.Builder()
        .apply(configureClient)
        .apply {
          if (upstreamInterceptor != null) {
            addInterceptor(upstreamInterceptor)
          }
        }
        .addInterceptor { chain ->
          interceptedChain.set(chain)
          result =
            interceptor.shouldUseHttpEngine(chain, httpEngineAvailable, getDefaultProxySelector)
          okHttpResponse
        }
        .build()
    val call = client.newCall(request)
    configureCall(call)
    val response = call.execute()
    assertThat(response).isSameInstanceAs(okHttpResponse)
    return checkNotNull(result) to checkNotNull(interceptedChain.get())
  }

  private fun assertFallsBackToOkHttp(
    vararg expectedReasons: UnsupportedReason,
    request: Request = defaultRequest,
    httpEngineAvailable: Boolean = true,
    configureClient: OkHttpClient.Builder.() -> Unit = {},
    configureCall: (Call) -> Unit = {},
    upstreamInterceptor: ((Interceptor.Chain) -> Response)? = null,
    getDefaultProxySelector: () -> ProxySelector? = ProxySelector::getDefault,
  ) {
    var observedInitialUseHttpEngine: Boolean? = null
    var observedReasons: Set<UnsupportedReason>? = null
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitialUseHttpEngine = interception.useHttpEngine
          observedReasons = interception.unsupportedReasons
        }
        .build()

    val (useHttpEngine, _) =
      evaluateShouldUseHttpEngine(
        interceptor,
        httpEngineAvailable = httpEngineAvailable,
        request = request,
        configureClient = configureClient,
        configureCall = configureCall,
        upstreamInterceptor = upstreamInterceptor,
        getDefaultProxySelector = getDefaultProxySelector,
      )

    assertThat(observedInitialUseHttpEngine).isFalse()
    assertThat(observedReasons).containsExactlyElementsIn(expectedReasons)
    assertThat(useHttpEngine).isFalse()
  }

  private fun assertUsesHttpEngine(
    request: Request = defaultRequest,
    configureClient: OkHttpClient.Builder.() -> Unit = {},
    configureCall: (Call) -> Unit = {},
    upstreamInterceptor: ((Interceptor.Chain) -> Response)? = null,
    getDefaultProxySelector: () -> ProxySelector? = ProxySelector::getDefault,
  ) {
    var observedInitialUseHttpEngine: Boolean? = null
    var observedReasons: Set<UnsupportedReason>? = null
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitialUseHttpEngine = interception.useHttpEngine
          observedReasons = interception.unsupportedReasons
        }
        .build()

    val (useHttpEngine, _) =
      evaluateShouldUseHttpEngine(
        interceptor,
        httpEngineAvailable = true,
        request = request,
        configureClient = configureClient,
        configureCall = configureCall,
        upstreamInterceptor = upstreamInterceptor,
        getDefaultProxySelector = getDefaultProxySelector,
      )

    assertThat(observedInitialUseHttpEngine).isTrue()
    assertThat(observedReasons).isEmpty()
    assertThat(useHttpEngine).isTrue()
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
    var observedReasons: Set<UnsupportedReason>? = null
    var observedChain: Interceptor.Chain? = null
    var observedThread: Thread? = null

    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          callbackCalls++
          observedInitialUseHttpEngine = interception.useHttpEngine
          observedReasons = interception.unsupportedReasons
          observedChain = interception.chain
          observedThread = Thread.currentThread()
        }
        .build()

    val (useHttpEngine, expectedChain) =
      evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = true)

    assertThat(useHttpEngine).isTrue()
    assertThat(callbackCalls).isEqualTo(1)
    assertThat(observedInitialUseHttpEngine).isTrue()
    assertThat(observedReasons).isEmpty()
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
    var observedReasons: Set<UnsupportedReason>? = null
    var observedChain: Interceptor.Chain? = null

    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          callbackCalls++
          observedInitialUseHttpEngine = interception.useHttpEngine
          observedReasons = interception.unsupportedReasons
          observedChain = interception.chain
        }
        .build()

    val (useHttpEngine, expectedChain) =
      evaluateShouldUseHttpEngine(interceptor, httpEngineAvailable = false)

    assertThat(useHttpEngine).isFalse()
    assertThat(callbackCalls).isEqualTo(1)
    assertThat(observedInitialUseHttpEngine).isFalse()
    assertThat(observedReasons).containsExactly(UnsupportedReason.HttpEngineUnavailable())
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
    assertThat(builder.setOnIntercept(null)).isSameInstanceAs(builder)
  }

  @Test
  fun testBuilder_setOnIntercept_replacesPreviousCallbackAndNullClears() {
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

    val resetInterceptor = builder.setOnIntercept(null).build()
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
    val reset = builder.setOnIntercept(null).build()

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

  @Test
  fun testFallback_customDns_clientBuilder_fallsBackToOkHttp() {
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    assertFallsBackToOkHttp(UnsupportedReason.CustomDns(), configureClient = { dns(customDns) })
  }

  @Test
  fun testFallback_customDns_chainOverride_fallsBackToOkHttp() {
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomDns(),
      upstreamInterceptor = { chain -> chain.withDns(customDns).proceed(chain.request()) },
    )
  }

  @Test
  fun testFallback_defaultDns_usesHttpEngine() {
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    assertUsesHttpEngine(configureClient = { dns(Dns.SYSTEM) })
    assertUsesHttpEngine(
      configureClient = { dns(customDns) },
      upstreamInterceptor = { chain -> chain.withDns(Dns.SYSTEM).proceed(chain.request()) },
    )
  }

  @Test
  fun testFallback_customSocketFactory_clientBuilder_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomSocketFactory(),
      configureClient = { socketFactory(stubSocketFactory()) },
    )
  }

  @Test
  fun testFallback_customSocketFactory_chainOverride_fallsBackToOkHttp() {
    val customFactory = stubSocketFactory()
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomSocketFactory(),
      upstreamInterceptor = { chain ->
        chain.withSocketFactory(customFactory).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_defaultSocketFactory_usesHttpEngine() {
    val customFactory = stubSocketFactory()
    assertUsesHttpEngine(configureClient = { socketFactory(SocketFactory.getDefault()) })
    assertUsesHttpEngine(
      configureClient = { socketFactory(customFactory) },
      upstreamInterceptor = { chain ->
        chain.withSocketFactory(SocketFactory.getDefault()).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_cleartextOnlyConnectionSpecs_fallsBackToOkHttp() {
    val cleartextRequest = Request.Builder().url("http://example.test/path").build()
    assertFallsBackToOkHttp(
      UnsupportedReason.TlsDisabled(),
      request = cleartextRequest,
      configureClient = { connectionSpecs(listOf(ConnectionSpec.CLEARTEXT)) },
    )
  }

  @Test
  fun testFallback_nullSslSocketFactoryViaChain_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.TlsDisabled(),
      upstreamInterceptor = { chain ->
        chain.withSslSocketFactory(null, null).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_nullSslSocketFactoryOnly_fallsBackToOkHttp() {
    assertFallsBackWithWrappedChain(UnsupportedReason.TlsDisabled()) { delegate ->
      object : Interceptor.Chain by delegate {
        override val sslSocketFactoryOrNull: SSLSocketFactory? = null
      }
    }
  }

  @Test
  fun testFallback_nullX509TrustManagerOnly_fallsBackToOkHttp() {
    assertFallsBackWithWrappedChain(UnsupportedReason.TlsDisabled()) { delegate ->
      object : Interceptor.Chain by delegate {
        override val x509TrustManagerOrNull: X509TrustManager? = null
      }
    }
  }

  @Test
  fun testFallback_customHostnameVerifier_clientBuilder_fallsBackToOkHttp() {
    val customVerifier = HostnameVerifier { _, _ -> true }
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomHostnameVerifier(),
      configureClient = { hostnameVerifier(customVerifier) },
    )
  }

  @Test
  fun testFallback_customHostnameVerifier_chainOverride_fallsBackToOkHttp() {
    val customVerifier = HostnameVerifier { _, _ -> true }
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomHostnameVerifier(),
      upstreamInterceptor = { chain ->
        chain.withHostnameVerifier(customVerifier).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_defaultHostnameVerifier_usesHttpEngine() {
    val defaultVerifier =
      OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
        .build()
        .hostnameVerifier
    val customVerifier = HostnameVerifier { _, _ -> true }
    assertUsesHttpEngine(configureClient = { hostnameVerifier(defaultVerifier) })
    assertUsesHttpEngine(
      configureClient = { hostnameVerifier(customVerifier) },
      upstreamInterceptor = { chain ->
        chain.withHostnameVerifier(defaultVerifier).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_certificatePinner_matchingHost_fallsBackToOkHttp() {
    val pinner =
      CertificatePinner.Builder()
        .add("example.test", "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
        .build()
    assertFallsBackToOkHttp(
      UnsupportedReason.CertificatePinning(),
      configureClient = { certificatePinner(pinner) },
    )
  }

  @Test
  fun testFallback_certificatePinner_otherHost_fallsBackToOkHttp() {
    // Non-matching pin still triggers fallback so a redirect to a pinned host cannot bypass
    // pinning.
    val pinner =
      CertificatePinner.Builder()
        .add("other.example", "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
        .build()
    assertFallsBackToOkHttp(
      UnsupportedReason.CertificatePinning(),
      configureClient = { certificatePinner(pinner) },
    )
  }

  @Test
  fun testFallback_certificatePinner_chainOverride_fallsBackToOkHttp() {
    val pinner =
      CertificatePinner.Builder()
        .add("**.example.test", "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
        .build()
    assertFallsBackToOkHttp(
      UnsupportedReason.CertificatePinning(),
      upstreamInterceptor = { chain ->
        chain.withCertificatePinner(pinner).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_emptyCertificatePinner_usesHttpEngine() {
    val pinnerWithPin =
      CertificatePinner.Builder()
        .add("example.test", "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
        .build()
    assertUsesHttpEngine(configureClient = { certificatePinner(CertificatePinner.DEFAULT) })
    assertUsesHttpEngine(
      configureClient = { certificatePinner(CertificatePinner.Builder().build()) }
    )
    assertUsesHttpEngine(
      configureClient = { certificatePinner(pinnerWithPin) },
      upstreamInterceptor = { chain ->
        chain.withCertificatePinner(CertificatePinner.DEFAULT).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_callTimeout_clientBuilder_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.CallTimeout(),
      configureClient = { callTimeout(5, TimeUnit.SECONDS) },
    )
  }

  @Test
  fun testFallback_callTimeout_perCallTimeout_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.CallTimeout(),
      configureCall = { it.timeout().timeout(5, TimeUnit.SECONDS) },
    )
  }

  @Test
  fun testFallback_callTimeout_perCallDeadline_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.CallTimeout(),
      configureCall = { it.timeout().deadline(5, TimeUnit.SECONDS) },
    )
  }

  @Test
  fun testFallback_callTimeout_defaultOrCleared_usesHttpEngine() {
    assertUsesHttpEngine(configureClient = { callTimeout(0, TimeUnit.MILLISECONDS) })
    assertUsesHttpEngine(
      configureClient = { callTimeout(5, TimeUnit.SECONDS) },
      configureCall = { it.timeout().clearTimeout() },
    )
    assertUsesHttpEngine(
      configureCall = {
        it.timeout().deadline(5, TimeUnit.SECONDS)
        it.timeout().clearDeadline()
      }
    )
  }

  @Test
  fun testFallback_connectTimeout_nonDefault_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomConnectTimeout(),
      configureClient = { connectTimeout(5, TimeUnit.SECONDS) },
    )
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomConnectTimeout(),
      configureClient = { connectTimeout(0, TimeUnit.MILLISECONDS) },
    )
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomConnectTimeout(),
      configureClient = { connectTimeout(30, TimeUnit.SECONDS) },
    )
  }

  @Test
  fun testFallback_connectTimeout_chainOverride_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomConnectTimeout(),
      upstreamInterceptor = { chain ->
        chain.withConnectTimeout(5, TimeUnit.SECONDS).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_connectTimeout_default_usesHttpEngine() {
    assertUsesHttpEngine(configureClient = { connectTimeout(10, TimeUnit.SECONDS) })
    assertUsesHttpEngine(
      configureClient = { connectTimeout(5, TimeUnit.SECONDS) },
      upstreamInterceptor = { chain ->
        chain.withConnectTimeout(10, TimeUnit.SECONDS).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_supportedFeatures_useHttpEngine() {
    val customCookieJar =
      object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {}

        override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()
      }
    val oneShotBody =
      object : RequestBody() {
        override fun contentType(): MediaType = "text/plain".toMediaType()

        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
          sink.writeUtf8("hello")
        }
      }
    val postRequest =
      Request.Builder()
        .url("https://example.test/upload")
        .post(oneShotBody)
        .cacheControl(CacheControl.FORCE_NETWORK)
        .build()

    assertUsesHttpEngine(
      request = postRequest,
      configureClient = {
        readTimeout(30, TimeUnit.SECONDS)
        writeTimeout(45, TimeUnit.SECONDS)
        followRedirects(false)
        followSslRedirects(false)
        cookieJar(customCookieJar)
      },
    )
  }

  @Test
  fun testFallback_customAuthenticator_clientBuilder_fallsBackToOkHttp() {
    val authenticator = Authenticator { _, _ -> null }
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomAuthenticator(),
      configureClient = { authenticator(authenticator) },
    )
  }

  @Test
  fun testFallback_customAuthenticator_chainOverride_fallsBackToOkHttp() {
    val authenticator = Authenticator { _, _ -> null }
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomAuthenticator(),
      upstreamInterceptor = { chain ->
        chain.withAuthenticator(authenticator).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_defaultAuthenticator_usesHttpEngine() {
    val authenticator = Authenticator { _, _ -> null }
    assertUsesHttpEngine(configureClient = { authenticator(Authenticator.NONE) })
    assertUsesHttpEngine(
      configureClient = { authenticator(authenticator) },
      upstreamInterceptor = { chain ->
        chain.withAuthenticator(Authenticator.NONE).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_retryOnConnectionFailureFalse_clientBuilder_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.RetryOnConnectionFailureDisabled(),
      configureClient = { retryOnConnectionFailure(false) },
    )
  }

  @Test
  fun testFallback_retryOnConnectionFailureFalse_chainOverride_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.RetryOnConnectionFailureDisabled(),
      upstreamInterceptor = { chain ->
        chain.withRetryOnConnectionFailure(false).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_retryOnConnectionFailureTrue_usesHttpEngine() {
    assertUsesHttpEngine(configureClient = { retryOnConnectionFailure(true) })
    assertUsesHttpEngine(
      configureClient = { retryOnConnectionFailure(false) },
      upstreamInterceptor = { chain ->
        chain.withRetryOnConnectionFailure(true).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_acceptEncodingHeader_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitAcceptEncodingHeader(),
      request = defaultRequest.newBuilder().header("Accept-Encoding", "gzip").build(),
    )
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitAcceptEncodingHeader(),
      request = defaultRequest.newBuilder().header("accept-encoding", "identity").build(),
    )
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitAcceptEncodingHeader(),
      request = defaultRequest.newBuilder().header("Accept-Encoding", "").build(),
    )
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitAcceptEncodingHeader(),
      upstreamInterceptor = { chain ->
        chain.proceed(chain.request().newBuilder().header("Accept-Encoding", "br").build())
      },
    )
  }

  @Test
  fun testFallback_contentEncodingRequestHeader_usesHttpEngine() {
    val request =
      Request.Builder()
        .url("https://example.test/upload")
        .post("payload".toRequestBody("text/plain".toMediaType()))
        .header("Content-Encoding", "gzip")
        .build()
    assertUsesHttpEngine(request = request)
  }

  @Test
  fun testFallback_rangeHeaderWithoutAcceptEncoding_usesHttpEngine() {
    assertUsesHttpEngine(
      request = defaultRequest.newBuilder().header("Range", "bytes=0-1023").build()
    )
    assertUsesHttpEngine(
      request = defaultRequest.newBuilder().header("range", "bytes=1024-").build()
    )
    assertUsesHttpEngine(
      upstreamInterceptor = { chain ->
        chain.proceed(chain.request().newBuilder().header("Range", "bytes=0-99").build())
      }
    )
  }

  @Test
  fun testFallback_rangeHeaderWithAcceptEncoding_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitAcceptEncodingHeader(),
      request =
        defaultRequest
          .newBuilder()
          .header("Range", "bytes=0-1023")
          .header("Accept-Encoding", "gzip")
          .build(),
    )
  }

  @Test
  fun testFallback_cache_clientBuilder_fallsBackToOkHttp() {
    withTempCache { cache ->
      assertFallsBackToOkHttp(
        UnsupportedReason.CacheConfigured(),
        configureClient = { cache(cache) },
      )
    }
  }

  @Test
  fun testFallback_cache_chainOverride_fallsBackToOkHttp() {
    withTempCache { cache ->
      assertFallsBackToOkHttp(
        UnsupportedReason.CacheConfigured(),
        upstreamInterceptor = { chain -> chain.withCache(cache).proceed(chain.request()) },
      )
    }
  }

  @Test
  fun testFallback_nullCache_usesHttpEngine() {
    withTempCache { cache ->
      assertUsesHttpEngine(configureClient = { cache(null) })
      assertUsesHttpEngine(
        configureClient = { cache(cache) },
        upstreamInterceptor = { chain -> chain.withCache(null).proceed(chain.request()) },
      )
    }
  }

  @Test
  fun testFallback_onlyIfCached_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.OnlyIfCachedRequest(),
      request = defaultRequest.newBuilder().cacheControl(CacheControl.FORCE_CACHE).build(),
    )
    assertFallsBackToOkHttp(
      UnsupportedReason.OnlyIfCachedRequest(),
      request =
        defaultRequest.newBuilder().header("cache-control", "max-stale=60, only-if-cached").build(),
    )
    assertFallsBackToOkHttp(
      UnsupportedReason.OnlyIfCachedRequest(),
      upstreamInterceptor = { chain ->
        chain.proceed(chain.request().newBuilder().cacheControl(CacheControl.FORCE_CACHE).build())
      },
    )
  }

  @Test
  fun testFallback_cacheAndOnlyIfCached_reportsBothReasons() {
    withTempCache { cache ->
      assertFallsBackToOkHttp(
        UnsupportedReason.CacheConfigured(),
        UnsupportedReason.OnlyIfCachedRequest(),
        request = defaultRequest.newBuilder().cacheControl(CacheControl.FORCE_CACHE).build(),
        configureClient = { cache(cache) },
      )
    }
  }

  @Test
  fun testFallback_explicitProxy_fallsBackToOkHttp() {
    val httpProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.test", 8080))
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitProxy(),
      configureClient = { proxy(httpProxy) },
    )
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitProxy(),
      configureClient = { proxy(Proxy.NO_PROXY) },
    )
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitProxy(),
      upstreamInterceptor = { chain -> chain.withProxy(httpProxy).proceed(chain.request()) },
    )
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitProxy(),
      upstreamInterceptor = { chain -> chain.withProxy(Proxy.NO_PROXY).proceed(chain.request()) },
    )
    // OkHttp replaces proxySelector with NullProxySelector when proxy() is set; ensure we do not
    // double-report CustomProxySelector even when default proxy selector is unavailable.
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitProxy(),
      configureClient = { proxy(httpProxy) },
      getDefaultProxySelector = { null },
    )
  }

  @Test
  fun testFallback_explicitProxyAndCustomProxySelector_reportsBothReasons() {
    val httpProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.test", 8080))
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitProxy(),
      UnsupportedReason.CustomProxySelector(),
      configureClient = { proxySelector(stubProxySelector()) },
      upstreamInterceptor = { chain -> chain.withProxy(httpProxy).proceed(chain.request()) },
    )
    assertFallsBackToOkHttp(
      UnsupportedReason.ExplicitProxy(),
      UnsupportedReason.CustomProxySelector(),
      configureClient = { proxy(httpProxy) },
      upstreamInterceptor = { chain ->
        chain.withProxySelector(stubProxySelector()).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_nullProxy_usesHttpEngine() {
    val defaultSelector = checkNotNull(ProxySelector.getDefault())
    assertUsesHttpEngine(configureClient = { proxy(null) })
    // When OkHttpClient is built with an explicit proxy, it replaces proxySelector with
    // NullProxySelector; clearing proxy alone leaves NullProxySelector and must still fall back.
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomProxySelector(),
      configureClient = { proxy(Proxy.NO_PROXY) },
      upstreamInterceptor = { chain -> chain.withProxy(null).proceed(chain.request()) },
    )
    assertUsesHttpEngine(
      configureClient = { proxy(Proxy.NO_PROXY) },
      upstreamInterceptor = { chain ->
        chain.withProxy(null).withProxySelector(defaultSelector).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_customProxySelector_clientBuilder_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomProxySelector(),
      configureClient = { proxySelector(stubProxySelector()) },
    )
  }

  @Test
  fun testFallback_customProxySelector_chainOverride_fallsBackToOkHttp() {
    val customSelector = stubProxySelector()
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomProxySelector(),
      upstreamInterceptor = { chain ->
        chain.withProxySelector(customSelector).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_defaultProxySelector_usesHttpEngine() {
    val defaultSelector = checkNotNull(ProxySelector.getDefault())
    assertUsesHttpEngine(configureClient = { proxySelector(defaultSelector) })
    assertUsesHttpEngine(
      configureClient = { proxySelector(stubProxySelector()) },
      upstreamInterceptor = { chain ->
        chain.withProxySelector(defaultSelector).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_nullDefaultProxySelector_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomProxySelector(),
      getDefaultProxySelector = { null },
    )
  }

  @Test
  fun testFallback_defaultProxySelectorThrowsSecurityException_fallsBackToOkHttp() {
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomProxySelector(),
      getDefaultProxySelector = { throw SecurityException("denied") },
    )
  }

  @Test
  fun testFallback_customProxyAuthenticator_clientBuilder_fallsBackToOkHttp() {
    val authenticator = Authenticator { _, _ -> null }
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomProxyAuthenticator(),
      configureClient = { proxyAuthenticator(authenticator) },
    )
  }

  @Test
  fun testFallback_customProxyAuthenticator_chainOverride_fallsBackToOkHttp() {
    val authenticator = Authenticator { _, _ -> null }
    assertFallsBackToOkHttp(
      UnsupportedReason.CustomProxyAuthenticator(),
      upstreamInterceptor = { chain ->
        chain.withProxyAuthenticator(authenticator).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_defaultProxyAuthenticator_usesHttpEngine() {
    val authenticator = Authenticator { _, _ -> null }
    assertUsesHttpEngine(configureClient = { proxyAuthenticator(Authenticator.NONE) })
    assertUsesHttpEngine(
      configureClient = { proxyAuthenticator(authenticator) },
      upstreamInterceptor = { chain ->
        chain.withProxyAuthenticator(Authenticator.NONE).proceed(chain.request())
      },
    )
  }

  @Test
  fun testFallback_eventListener_usesHttpEngine() {
    assertUsesHttpEngine(configureClient = { eventListener(EventListener.NONE) })
    assertUsesHttpEngine(configureCall = { it.addEventListener(EventListener.NONE) })
    assertUsesHttpEngine(configureClient = { eventListener(object : EventListener() {}) })
    assertUsesHttpEngine(configureClient = { eventListenerFactory { object : EventListener() {} } })
    assertUsesHttpEngine(configureCall = { it.addEventListener(object : EventListener() {}) })
    assertUsesHttpEngine(
      upstreamInterceptor = { chain ->
        chain.call().addEventListener(object : EventListener() {})
        chain.proceed(chain.request())
      }
    )
  }

  @Test
  fun testFallback_duplexRequestBody_fallsBackToOkHttp() {
    val duplexBody =
      object : RequestBody() {
        override fun contentType(): MediaType = "text/plain".toMediaType()

        override fun isDuplex(): Boolean = true

        override fun writeTo(sink: BufferedSink) {}
      }
    val duplexRequest =
      Request.Builder().url("https://example.test/duplex").post(duplexBody).build()
    assertFallsBackToOkHttp(UnsupportedReason.DuplexRequestBody(), request = duplexRequest)
    assertFallsBackToOkHttp(
      UnsupportedReason.DuplexRequestBody(),
      upstreamInterceptor = { chain ->
        chain.proceed(chain.request().newBuilder().post(duplexBody).build())
      },
    )
  }

  @Test
  fun testFallback_collectsAllReasonsIncludingWhenHttpEngineUnavailable() {
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    val customVerifier = HostnameVerifier { _, _ -> true }
    val pinner =
      CertificatePinner.Builder()
        .add("example.test", "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
        .build()
    val authenticator = Authenticator { _, _ -> null }
    val httpProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.test", 8080))
    val duplexBody =
      object : RequestBody() {
        override fun contentType(): MediaType = "text/plain".toMediaType()

        override fun isDuplex(): Boolean = true

        override fun writeTo(sink: BufferedSink) {}
      }
    val request =
      Request.Builder()
        .url("https://example.test/all")
        .header("Accept-Encoding", "gzip")
        .cacheControl(CacheControl.FORCE_CACHE)
        .post(duplexBody)
        .build()

    withTempCache { cache ->
      assertFallsBackToOkHttp(
        UnsupportedReason.HttpEngineUnavailable(),
        UnsupportedReason.CustomDns(),
        UnsupportedReason.CustomSocketFactory(),
        UnsupportedReason.TlsDisabled(),
        UnsupportedReason.CustomHostnameVerifier(),
        UnsupportedReason.CertificatePinning(),
        UnsupportedReason.CallTimeout(),
        UnsupportedReason.CustomConnectTimeout(),
        UnsupportedReason.CustomAuthenticator(),
        UnsupportedReason.RetryOnConnectionFailureDisabled(),
        UnsupportedReason.ExplicitAcceptEncodingHeader(),
        UnsupportedReason.CacheConfigured(),
        UnsupportedReason.OnlyIfCachedRequest(),
        UnsupportedReason.ExplicitProxy(),
        UnsupportedReason.CustomProxySelector(),
        UnsupportedReason.CustomProxyAuthenticator(),
        UnsupportedReason.DuplexRequestBody(),
        request = request,
        httpEngineAvailable = false,
        configureClient = {
          dns(customDns)
          socketFactory(stubSocketFactory())
          hostnameVerifier(customVerifier)
          certificatePinner(pinner)
          callTimeout(5, TimeUnit.SECONDS)
          connectTimeout(5, TimeUnit.SECONDS)
          authenticator(authenticator)
          retryOnConnectionFailure(false)
          cache(cache)
          proxySelector(stubProxySelector())
          proxyAuthenticator(authenticator)
          eventListener(object : EventListener() {})
        },
        upstreamInterceptor = { chain ->
          chain.withSslSocketFactory(null, null).withProxy(httpProxy).proceed(chain.request())
        },
      )
    }
  }

  @Test
  fun testUnsupportedReasons_isUnmodifiableAndIndependentOfUseHttpEngineMutation() {
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    var unsupportedInterception: HttpEngineInterceptor.Interception? = null
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          unsupportedInterception = interception
          val reasons = interception.unsupportedReasons
          @Suppress("UNCHECKED_CAST")
          assertThrows(UnsupportedOperationException::class.java) {
            (reasons as MutableSet<UnsupportedReason>).add(UnsupportedReason.CallTimeout())
          }
          interception.useHttpEngine = true
        }
        .build()

    val (useHttpEngine, _) =
      evaluateShouldUseHttpEngine(
        interceptor,
        httpEngineAvailable = true,
        configureClient = { dns(customDns) },
      )
    assertThat(useHttpEngine).isTrue()
    assertThat(checkNotNull(unsupportedInterception).unsupportedReasons)
      .containsExactly(UnsupportedReason.CustomDns())

    var supportedInterception: HttpEngineInterceptor.Interception? = null
    val fallbackInterceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          supportedInterception = interception
          interception.useHttpEngine = false
        }
        .build()

    assertThat(evaluateShouldUseHttpEngine(fallbackInterceptor, httpEngineAvailable = true).first)
      .isFalse()
    assertThat(checkNotNull(supportedInterception).unsupportedReasons).isEmpty()
  }

  @Test
  fun testFallback_selectiveAllowlistOverride_onlyOverridesWhenSafe() {
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          val reasons = interception.unsupportedReasons
          if (
            reasons.isNotEmpty() &&
              reasons.all { it is UnsupportedReason.RetryOnConnectionFailureDisabled }
          ) {
            interception.useHttpEngine = true
          }
        }
        .build()

    // RetryOnConnectionFailureDisabled alone is overridden to use HttpEngine.
    val (retryDisabledOnly, _) =
      evaluateShouldUseHttpEngine(
        interceptor,
        httpEngineAvailable = true,
        configureClient = { retryOnConnectionFailure(false) },
      )
    assertThat(retryDisabledOnly).isTrue()

    // RetryOnConnectionFailureDisabled + CustomDns must NOT be overridden because all reasons are
    // collected.
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    val (retryDisabledAndDns, _) =
      evaluateShouldUseHttpEngine(
        interceptor,
        httpEngineAvailable = true,
        configureClient = {
          retryOnConnectionFailure(false)
          dns(customDns)
        },
      )
    assertThat(retryDisabledAndDns).isFalse()
  }

  @Test
  fun testFallback_unsupportedFeature_overrideToTrueWhenAvailable_forcesHttpEngine() {
    var observedInitialUseHttpEngine: Boolean? = null
    var observedReasons: Set<UnsupportedReason>? = null
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitialUseHttpEngine = interception.useHttpEngine
          observedReasons = interception.unsupportedReasons
          interception.useHttpEngine = true
        }
        .build()

    val (useHttpEngine, _) =
      evaluateShouldUseHttpEngine(
        interceptor,
        httpEngineAvailable = true,
        configureClient = { dns(customDns) },
      )

    assertThat(observedInitialUseHttpEngine).isFalse()
    assertThat(observedReasons).containsExactly(UnsupportedReason.CustomDns())
    assertThat(useHttpEngine).isTrue()
  }

  @Test
  fun testFallback_unsupportedFeature_whenUnavailable_overrideToTrueThrows() {
    val customDns = Dns { listOf(InetAddress.getLoopbackAddress()) }
    var observedReasons: Set<UnsupportedReason>? = null
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          assertThat(interception.useHttpEngine).isFalse()
          observedReasons = interception.unsupportedReasons
          interception.useHttpEngine = true
        }
        .build()

    val thrown =
      assertThrows(UnsupportedOperationException::class.java) {
        val unused =
          evaluateShouldUseHttpEngine(
            interceptor,
            httpEngineAvailable = false,
            configureClient = { dns(customDns) },
          )
      }

    assertThat(observedReasons)
      .containsExactly(UnsupportedReason.HttpEngineUnavailable(), UnsupportedReason.CustomDns())
    assertThat(thrown).hasMessageThat().contains("HttpEngine")
  }

  @Test
  fun testUnsupportedReason_equalityHashCodeAndToString() {
    val factories =
      listOf<() -> UnsupportedReason>(
        { UnsupportedReason.HttpEngineUnavailable() },
        { UnsupportedReason.CustomDns() },
        { UnsupportedReason.CustomSocketFactory() },
        { UnsupportedReason.TlsDisabled() },
        { UnsupportedReason.CustomHostnameVerifier() },
        { UnsupportedReason.CertificatePinning() },
        { UnsupportedReason.CallTimeout() },
        { UnsupportedReason.CustomConnectTimeout() },
        { UnsupportedReason.CustomAuthenticator() },
        { UnsupportedReason.RetryOnConnectionFailureDisabled() },
        { UnsupportedReason.ExplicitAcceptEncodingHeader() },
        { UnsupportedReason.CacheConfigured() },
        { UnsupportedReason.OnlyIfCachedRequest() },
        { UnsupportedReason.ExplicitProxy() },
        { UnsupportedReason.CustomProxySelector() },
        { UnsupportedReason.CustomProxyAuthenticator() },
        { UnsupportedReason.DuplexRequestBody() },
      )

    val firstInstances = factories.map { it() }
    val secondInstances = factories.map { it() }

    for (i in factories.indices) {
      val a = firstInstances[i]
      val b = secondInstances[i]
      assertThat(a).isEqualTo(a)
      assertThat(a).isEqualTo(b)
      assertThat(a.hashCode()).isEqualTo(b.hashCode())
      assertThat(a.equals(null)).isFalse()
      assertThat(a.equals("not a reason")).isFalse()
      assertThat(a.toString()).isEqualTo(a.javaClass.simpleName)
      for (j in factories.indices) {
        if (i != j) {
          assertThat(a).isNotEqualTo(firstInstances[j])
        }
      }
    }
    assertThat(firstInstances.map { it.toString() }.toSet()).hasSize(factories.size)
  }

  private fun assertFallsBackWithWrappedChain(
    vararg expectedReasons: UnsupportedReason,
    wrap: (Interceptor.Chain) -> Interceptor.Chain,
  ) {
    var observedInitialUseHttpEngine: Boolean? = null
    var observedReasons: Set<UnsupportedReason>? = null
    var result: Boolean? = null
    val interceptor =
      HttpEngineInterceptor.Builder()
        .setOnIntercept { interception ->
          observedInitialUseHttpEngine = interception.useHttpEngine
          observedReasons = interception.unsupportedReasons
        }
        .build()
    val client =
      OkHttpClient.Builder()
        .addInterceptor { chain ->
          result = interceptor.shouldUseHttpEngine(wrap(chain), httpEngineAvailable = true)
          okHttpResponse
        }
        .build()

    val response = client.newCall(defaultRequest).execute()

    assertThat(observedInitialUseHttpEngine).isFalse()
    assertThat(observedReasons).containsExactlyElementsIn(expectedReasons)
    assertThat(result).isFalse()
    assertThat(response).isSameInstanceAs(okHttpResponse)
  }

  private inline fun withTempCache(block: (Cache) -> Unit) {
    val cacheDir =
      File(
        ApplicationProvider.getApplicationContext<Context>().cacheDir,
        "okhttp_httpengine_test_cache_${System.nanoTime()}",
      )
    try {
      Cache(cacheDir, 1024L * 1024L).use(block)
    } finally {
      cacheDir.deleteRecursively()
    }
  }

  private fun stubSocketFactory(): SocketFactory =
    object : SocketFactory() {
      override fun createSocket(): Socket = throw UnsupportedOperationException()

      override fun createSocket(host: String?, port: Int): Socket =
        throw UnsupportedOperationException()

      override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
      ): Socket = throw UnsupportedOperationException()

      override fun createSocket(host: InetAddress?, port: Int): Socket =
        throw UnsupportedOperationException()

      override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
      ): Socket = throw UnsupportedOperationException()
    }

  private fun stubProxySelector(): ProxySelector =
    object : ProxySelector() {
      override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)

      override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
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
