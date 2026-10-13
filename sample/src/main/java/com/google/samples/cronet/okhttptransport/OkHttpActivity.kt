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

package com.google.samples.cronet.okhttptransport

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import android.widget.Toast
import com.google.common.base.Stopwatch
import com.google.common.base.Ticker
import java.io.IOException
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response

class OkHttpActivity : Activity() {

  private val castedApplication: CronetTransportApplication
    get() = application as CronetTransportApplication

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_main)
  }

  @SuppressLint("SetTextI18n")
  fun onRequestButtonClicked(view: View) {
    val client = castedApplication.httpClient

    val totalSize = AtomicInteger()
    val finishedRequests = AtomicInteger()
    val failed = AtomicBoolean()

    val stopwatch =
      Stopwatch.createUnstarted(
        object : Ticker() {
          override fun read(): Long = SystemClock.elapsedRealtimeNanos()
        }
      )

    val callback =
      object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          if (failed.getAndSet(true)) {
            return
          }
          runOnUiThread {
            findViewById<TextView>(R.id.displayMessage).text = "Failed : ${e.message}"
          }
        }

        @Throws(IOException::class)
        override fun onResponse(call: Call, response: Response) {
          if (failed.get()) {
            return
          }

          val total = totalSize.addAndGet(checkNotNull(response.body).bytes().size)
          val finished = finishedRequests.incrementAndGet()
          if (finished == ImageRepository.numberOfImages()) {
            stopwatch.stop()
            runOnUiThread {
              findViewById<TextView>(R.id.displayMessage).text =
                "$client fetched $total bytes in ${stopwatch.elapsed(MILLISECONDS)} millis"
            }
          }
        }
      }

    stopwatch.start()
    for (i in 0 until ImageRepository.numberOfImages()) {
      val request = Request.Builder().url(ImageRepository.getImage(i)).build()
      client.newCall(request).enqueue(callback)
    }
  }

  fun onInitButtonClicked(v: View) {
    val task = castedApplication.invokeAsyncHttpClientInit()
    @Suppress("unused")
    val unused = task.whenComplete { _, exception ->
      val message =
        if (exception == null) {
          "Successfully initialized Cronet transport"
        } else {
          "An error has occurred: ${exception.message}"
        }

      runOnUiThread { Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show() }
    }
  }
}
