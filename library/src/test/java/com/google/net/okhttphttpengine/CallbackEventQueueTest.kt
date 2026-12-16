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

import android.net.http.UploadDataSink
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@RequiresHttpEngine("Directly uses CallbackEventQueue with android.net.http types")
class CallbackEventQueueTest {

  @get:Rule val requiresHttpEngine = RequiresHttpEngineRule()

  @get:Rule val globalTimeout = Timeout.seconds(5)

  private lateinit var eventQueue: CallbackEventQueue

  @Before
  fun setUp() {
    eventQueue = CallbackEventQueue()
  }

  @Test
  fun pollAndThrowOnTimeout_timesOut_throwsSocketTimeoutException() {
    val thrown =
      assertThrows(SocketTimeoutException::class.java) {
        eventQueue.pollAndThrowOnTimeout(50.milliseconds)
      }

    assertThat(thrown).hasMessageThat().isEqualTo("timeout")
    assertThat(Thread.currentThread().isInterrupted).isFalse()
  }

  @Test
  fun pollAndThrowOnTimeout_infiniteTimeout_waitsUntilEventArrives() {
    val uploadDataProvider = eventQueue.UploadDataProvider(-1)
    val sink = NoOpUploadDataSink()
    val executor = Executors.newSingleThreadExecutor()
    try {
      val future = executor.submit {
        Thread.sleep(50)
        uploadDataProvider.rewind(sink)
      }
      val event = eventQueue.pollAndThrowOnTimeout(Duration.INFINITE)
      assertThat(event).isEqualTo(Event.UploadRewind(sink))
      future.get()
    } finally {
      executor.shutdownNow()
    }
  }

  @Test
  fun pollAndThrowOnTimeout_interrupted_throwsInterruptedIOExceptionAndPreservesInterruptFlag() {
    val callerThread = Thread.currentThread()
    val executor = Executors.newSingleThreadExecutor()
    try {
      val future = executor.submit {
        Thread.sleep(50)
        callerThread.interrupt()
      }
      val thrown =
        assertThrows(InterruptedIOException::class.java) {
          eventQueue.pollAndThrowOnTimeout(5.seconds)
        }
      assertThat(thrown).isNotInstanceOf(SocketTimeoutException::class.java)
      assertThat(thrown).hasMessageThat().isEqualTo("interrupted")
      assertThat(thrown).hasCauseThat().isInstanceOf(InterruptedException::class.java)
      assertThat(Thread.interrupted()).isTrue()
      future.get()
    } finally {
      Thread.interrupted()
      executor.shutdownNow()
    }
  }

  private class NoOpUploadDataSink : UploadDataSink() {
    override fun onReadSucceeded(finalChunk: Boolean) {}

    override fun onReadError(exception: Exception) {}

    override fun onRewindSucceeded() {}

    override fun onRewindError(exception: Exception) {}
  }
}
