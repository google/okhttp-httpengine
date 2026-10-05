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

package com.google.net.okhttphttpengine;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.google.net.cronet.testing.CronetEngineTestAppRule;
import okhttp3.Call;
import okhttp3.CallTest;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class CronetInterceptorCallTest extends CallTest {

  @Rule public final CronetEngineTestAppRule engineRule = new CronetEngineTestAppRule();

  @Override
  protected Call.Factory createUnderTest() {
    return new OkHttpClient.Builder()
        .addInterceptor(CronetInterceptor.newBuilder(engineRule.getEngine()).build())
        .build();
  }

  @Override
  protected Call.Factory createUnderTestWithReadTimeout(int timeoutMillis) {
    return new OkHttpClient.Builder()
        .readTimeout(timeoutMillis, MILLISECONDS)
        .addInterceptor(CronetInterceptor.newBuilder(engineRule.getEngine()).build())
        .build();
  }

  @Override
  protected Call.Factory createUnderTestWithCallTimeout(int timeoutMillis) {
    return new OkHttpClient.Builder()
        .callTimeout(timeoutMillis, MILLISECONDS)
        .addInterceptor(CronetInterceptor.newBuilder(engineRule.getEngine()).build())
        .build();
  }

  @Test
  public void setFollowRedirectsFalse() throws Exception {
    server.enqueue(new MockResponse().setResponseCode(302).addHeader("Location: /b").setBody("A"));
    server.enqueue(new MockResponse().setBody("B"));

    underTest =
        new OkHttpClient.Builder()
            .readTimeout(1000, MILLISECONDS)
            .addInterceptor(
                CronetInterceptor.newBuilder(engineRule.getEngine())
                    .setRedirectStrategy(RedirectStrategy.withoutRedirects())
                    .build())
            .build();
    executeSynchronously("/a")
        // Cronet doesn't allow reading the body of a redirect response
        .assertBody("")
        .assertCode(302);
  }
}
