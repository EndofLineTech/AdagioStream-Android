package com.adagiostream.android.testutil

import app.cash.turbine.ReceiveTurbine

/**
 * Awaits the next item that is not [transient] — typically a load's
 * `Loading` state — and returns the settled state after it
 * (beads_adagio-bku, beads_adagio-k77).
 *
 * Load states are StateFlows, and a StateFlow drops intermediate values a
 * collector hasn't read yet. Under [MainDispatcherRule] a ViewModel's
 * `Loading` write reaches Turbine's collector only once the load suspends
 * into Dispatchers.IO, while the result is written from the IO thread. On a
 * loaded machine the IO thread can finish the MockWebServer round trip
 * before the test thread delivers `Loading`, so the collector sees only the
 * result: a strict `assertEquals(Loading, awaitItem())` then fails, and an
 * `awaitItem() // Loading` swallows the result and times out.
 *
 * Tests whose subject is the `Loading` emission itself need a delayed
 * response instead (MockResponse.headersDelay) to hold the window open.
 */
suspend fun <T> ReceiveTurbine<T>.awaitSettled(transient: T): T {
    while (true) {
        val item = awaitItem()
        if (item != transient) return item
    }
}
