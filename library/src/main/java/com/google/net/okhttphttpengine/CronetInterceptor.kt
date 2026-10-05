/*
 * Copyright 2022 Google LLC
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

import android.net.http.HttpEngine
import android.net.http.UrlRequest
import android.util.Log
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource

/**
 * An OkHttp interceptor that redirects HTTP traffic to use Cronet instead of using the OkHttp
 * network stack.
 *
 * The interceptor should be used as the last application interceptor to ensure that all other
 * interceptors are visited before sending the request on wire and after a response is returned.
 *
 * The interceptor is a plug-and-play replacement for the OkHttp stack for the most part, however,
 * there are some caveats to keep in mind:
 * 1. The entirety of OkHttp core is bypassed. This includes caching configuration and network
 *    interceptors.
 * 2. Some response fields are not being populated due to mismatches between Cronet's and OkHttp's
 *    architecture. TODO(danstahr): add a concrete list).
 */
class CronetInterceptor private constructor(private val converter: RequestResponseConverter) :
  Interceptor, AutoCloseable {
  private val activeCalls: MutableMap<Call, UrlRequest> = ConcurrentHashMap()
  private val scheduledExecutor: ScheduledExecutorService = ScheduledThreadPoolExecutor(1)

  init {
    // TODO(danstahr): There's no other way to know if the call is canceled but polling
    //  (https://github.com/square/okhttp/issues/7164).
    @Suppress("unused")
    val unusedFuture =
      scheduledExecutor.scheduleWithFixedDelay(
        {
          val activeCallsIterator = activeCalls.entries.iterator()

          while (activeCallsIterator.hasNext()) {
            try {
              val activeCall = activeCallsIterator.next()
              if (activeCall.key.isCanceled()) {
                activeCallsIterator.remove()
                activeCall.value.cancel()
              }
            } catch (e: RuntimeException) {
              Log.w(TAG, "Unable to propagate cancellation status", e)
            }
          }
        },
        CANCELLATION_CHECK_INTERVAL_MILLIS,
        CANCELLATION_CHECK_INTERVAL_MILLIS,
        MILLISECONDS,
      )
  }

  @Throws(IOException::class)
  override fun intercept(chain: Interceptor.Chain): Response {
    if (chain.call().isCanceled()) {
      throw IOException("Canceled")
    }

    val request = chain.request()

    val requestAndOkHttpResponse =
      converter.convert(request, chain.readTimeoutMillis(), chain.writeTimeoutMillis())

    activeCalls[chain.call()] = requestAndOkHttpResponse.request

    try {
      requestAndOkHttpResponse.request.start()
      return toInterceptorResponse(requestAndOkHttpResponse.getResponse(), chain.call())
    } catch (e: RuntimeException) {
      // If the response is retrieved successfully the caller is responsible for closing
      // the response, which will remove it from the active calls map.
      activeCalls.remove(chain.call())
      throw e
    } catch (e: IOException) {
      activeCalls.remove(chain.call())
      throw e
    }
  }

  override fun close() {
    scheduledExecutor.shutdown()
  }

  /** A builder for [CronetInterceptor]. */
  class Builder internal constructor(private val cronetEngine: HttpEngine) {
    private var uploadDataProviderExecutorSize = DEFAULT_THREAD_POOL_SIZE
    // Not setting the default straight away to lazy initialize the object if it ends up not being
    // used.
    private var redirectStrategy: RedirectStrategy? = null

    /**
     * Sets the size of upload data provider executor. The same executor is used for all upload data
     * providers within the interceptor.
     *
     * @see android.net.http.UrlRequest.Builder.setUploadDataProvider
     */
    fun setUploadDataProviderExecutorSize(size: Int): Builder {
      require(size > 0) { "The number of threads must be positive!" }
      uploadDataProviderExecutorSize = size
      return this
    }

    /**
     * Sets the strategy for following redirects.
     *
     * Note that the Cronet (i.e. Chromium) wide safeguards will still apply if one attempts to
     * follow redirects too many times.
     */
    fun setRedirectStrategy(redirectStrategy: RedirectStrategy): Builder {
      this.redirectStrategy = redirectStrategy
      return this
    }

    /** Builds the interceptor. The same builder can be used to build multiple interceptors. */
    fun build(): CronetInterceptor {
      val finalRedirectStrategy = redirectStrategy ?: RedirectStrategy.defaultStrategy()
      redirectStrategy = finalRedirectStrategy

      val converter =
        RequestResponseConverter(
          cronetEngine,
          Executors.newFixedThreadPool(uploadDataProviderExecutorSize),
          // There must always be enough executors to blocking-read the OkHttp request bodies
          // otherwise deadlocks can occur.
          RequestBodyConverterImpl.create(Executors.newCachedThreadPool()),
          ResponseConverter(),
          finalRedirectStrategy,
        )

      return CronetInterceptor(converter)
    }

    private companion object {
      private const val DEFAULT_THREAD_POOL_SIZE = 4
    }
  }

  private fun toInterceptorResponse(response: Response, call: Call): Response {
    val body = checkNotNull(response.body)

    if (body is CronetInterceptorResponseBody) {
      return response
    }

    return response.newBuilder().body(CronetInterceptorResponseBody(body, call)).build()
  }

  private inner class CronetInterceptorResponseBody(
    private val delegate: ResponseBody,
    private val call: Call,
  ) : ResponseBody() {
    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun source(): BufferedSource = delegate.source()

    override fun close() {
      delegate.close()
      activeCalls.remove(call)
    }
  }

  companion object {
    private const val TAG = "CronetInterceptor"

    private const val CANCELLATION_CHECK_INTERVAL_MILLIS = 500L

    /** Creates a [CronetInterceptor] builder. */
    @JvmStatic fun newBuilder(cronetEngine: HttpEngine): Builder = Builder(cronetEngine)
  }
}
