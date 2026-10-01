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

package com.google.net.cronet.testing.testapp;

import android.app.Activity;
import android.net.http.HttpEngine;
import android.os.Bundle;
import androidx.annotation.VisibleForTesting;

/** Entry point for the test application. */
public final class MainActivity extends Activity {

  private HttpEngine cronetEngine;

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    initCronetEngine();
  }

  private void initCronetEngine() {
    cronetEngine = new HttpEngine.Builder(this).setEnableBrotli(true).build();
  }

  @VisibleForTesting
  public HttpEngine getCronetEngine() {
    return cronetEngine;
  }
}
