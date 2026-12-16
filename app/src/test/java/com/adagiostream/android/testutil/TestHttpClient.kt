package com.adagiostream.android.testutil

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
