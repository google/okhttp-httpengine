# HttpEngine (Cronet) Transport for OkHttp and Retrofit

This package allows OkHttp and Retrofit users to use
[HttpEngine](https://developer.android.com/reference/android/net/http/HttpEngine)
as their transport layer, benefiting from features like QUIC/HTTP3 support and
connection migration. (In standard Android devices, HttpEngine is in turn backed
by [Cronet](https://developer.android.com/guide/topics/connectivity/cronet)
internally.)

**[API reference docs](https://developer.android.com/develop/connectivity/cronet/okhttp-httpengine/reference/com/google/net/okhttphttpengine/package-summary)**

## First steps

### Installation

The easiest way to import this library is to include it as a Gradle dependency
in your app's `build.gradle` file. Simply add the following line and specify the
desired version. The available VERSION can be found in the
[Google Maven Repo](https://maven.google.com/web/index.html#com.google.net:okhttp-httpengine)
eg `0.1.1`.

```
implementation 'com.google.net:okhttp-httpengine:VERSION'
```

You'll also need to specify a dependency on OkHttp (which you likely already
have).

### Setting up the library

To use this library, add the HttpEngine interceptor to your `OkHttpClient`.

> **Note**: Add the HttpEngine interceptor last, otherwise the subsequent
> interceptors will be skipped.

```kotlin
Config.setContext(applicationContext)

val client = OkHttpClient.Builder()
    .addInterceptor(HttpEngineInterceptor())
    .build()
```

You must call `Config.setContext(applicationContext)` once before making
requests.

If `HttpEngine` is not available on the device (for example, on Android versions
prior to Android 14 / API level 34 without Android 12 / S extension version 7),
`HttpEngineInterceptor` acts as a no-op and transparently falls back to the
standard OkHttp network stack.

And that's it! You can now benefit from the HttpEngine goodies while using
OkHttp APIs as usual:

```java
String run(String url) throws IOException {
  Request request = new Request.Builder()
      .url(url)
      .build();
  try (Response response = client.newCall(request).execute()) {
    return response.body().string();
  }
}
```

It's almost as simple in Retrofit:

```java
Retrofit retrofit = new Retrofit.Builder()
    .baseUrl("https://api.github.com/")
    .callFactory(client)
    .build();
```

## Configuration

`HttpEngineInterceptor` creates and manages an internal `HttpEngine` instance
using default settings. Direct `HttpEngine` / `HttpEngine.Builder` configuration
is not currently exposed.

Instead, the library is configured through your `OkHttpClient` options
(currently read and write timeouts, `followRedirects`, `followSslRedirects`, and
`cookieJar`) and `HttpEngineInterceptor.Builder`. Call
`Config.setContext(applicationContext)` once before making requests.

To observe or override whether `HttpEngine` is used on a per-call basis, pass a
callback to `HttpEngineInterceptor.Builder.setOnIntercept`:

```kotlin
val interceptor = HttpEngineInterceptor.Builder()
    .setOnIntercept { interception ->
        // Observe the request via interception.chain (do not call proceed()).
        if (interception.chain.request().url.host == "fallback.example") {
            interception.useHttpEngine = false
        }
    }
    .build()
```

## Incompatibilities

While our design principle is to implement the full set of OkHttp APIs on top of
HttpEngine, it's not always possible due to limitations and/or fundamental
incompatibilities of the two layers. We are aware of the following list of
limitations and features that are not provided by the bridge:

-   The entirety of OkHttp core is bypassed. This includes caching, retries,
    authentication, and network interceptors. These features are not currently
    supported by the bridge and must be built on top of this library.
-   It's not possible to set multiple values for a single header key in outgoing
    requests, HttpEngine uses the last value provided.
-   `Accept-Encoding` is automatically populated by HttpEngine. Custom values
    are ignored.
-   The `Response` object doesn't have the following fields set:
    -   `handshake`
    -   `networkResponse`
    -   `cacheResponse`
    -   `sentRequestAtMillis` / `receivedResponseAtMillis`
-   The `Request` field under `Response` is set as seen by the outmost layer and
    doesn't reflect internal HttpEngine transformations.
-   Response parsing logic is different at places. Generally, HttpEngine is more
    lenient and will silently drop headers/fall back to default values where
    OkHttp might throw an exception (for example, parsing status codes). This
    shouldn't be a concern for typical usage patterns.
-   Generally, while errors convey the same message across plain OkHttp and this
    library, the error message details differ.
-   When sending a `RequestBody` with null
    [contentType](https://square.github.io/okhttp/3.x/okhttp/okhttp3/RequestBody.html#contentType--)
    and not zero
    [contentLength](https://square.github.io/okhttp/3.x/okhttp/okhttp3/RequestBody.html#contentLength--),
    missing and empty `Content-Type` headers are overridden to
    `application/octet-stream` (with a warning to Logcat). This is because
    HttpEngine requires a non-empty `Content-Type` on upload.
-   The WebSocket protocol is not supported by HttpEngine, and therefore is not
    supported by this library either.
-   If the HttpEngine interceptor isn't the last application interceptor, the
    subsequent interceptors are bypassed.
-   Most `OkHttpClient` network-related configuration handled by OkHttp's core
    network logic (such as certificate pinning, proxies, custom DNS, socket
    factories, and caching) is currently bypassed. Direct `HttpEngine`
    configuration is not currently exposed.
-   Intermediate `EventListener` stages are not being reported.

## For contributors

Please see [CONTRIBUTING.md](CONTRIBUTING.md).

## License

This library is licensed under Apache License Version 2.0.

## Security

Eligibility for the
[Google Open Source Software Vulnerability Rewards Program](https://bughunters.google.com/open-source-security)
is determined by the
[Google Open Source Software Vulnerability Reward Program Rules](https://bughunters.google.com/about/rules/open-source/google-open-source-software-vulnerability-reward-program-rules).
