package com.adagiostream.android.testutil

import mockwebserver3.MockResponse
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * OkHttp client for MockWebServer tests (beads_adagio-bku).
 *
 * The timeouts only bound a hang: loopback calls answer in milliseconds, and
 * no test depends on them firing (timeout tests build their own short-timeout
 * client). The old per-test 5 s value turned a host stall on a shared
 * machine (concurrent Gradle builds, swapping) into a spurious TimedOut
 * error. 30 s leaves the Turbine (10 s) and runTest timeouts to catch real
 * hangs first.
 */
fun testHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .build()

/**
 * 200 response with 1 s delayed headers, for tests whose subject is the
 * in-flight `Loading` state (strict transitions, no-op-while-Loading). The
 * delay holds the window open so Turbine reliably observes `Loading` before
 * the result overwrites it; see [awaitSettled].
 */
fun mockSlow(body: String): MockResponse =
    MockResponse.Builder().code(200).body(body).headersDelay(1, TimeUnit.SECONDS).build()
