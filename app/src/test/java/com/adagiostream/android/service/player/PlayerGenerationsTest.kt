package com.adagiostream.android.service.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * beads_adagio-ir7.17: libVLC 3.x stop() is synchronous, so stop/open run on a
 * player thread. [PlayerGenerations] decides which queued open may run and when
 * events stop being stale.
 */
class PlayerGenerationsTest {

    @Test
    fun `rapid requests - only the latest queued open runs`() {
        val gens = PlayerGenerations()
        val queued = List(5) { gens.request() } // next x5, all queued behind a slow stop
        // The player thread drains the queue afterwards: only the newest may open.
        assertEquals(listOf(queued.last()), queued.filter(gens::isLatest))
    }

    @Test
    fun `a stop after a play makes the queued open stale`() {
        val gens = PlayerGenerations()
        val play = gens.request()
        gens.request() // user stop()
        assertFalse(gens.isLatest(play))
    }

    @Test
    fun `events are stale until the latest request reaches its boundary`() {
        val gens = PlayerGenerations()
        assertFalse(gens.isStale)
        val a = gens.request()
        val b = gens.request()
        assertTrue(gens.isStale)
        gens.reached(a) // old stop finished: its Stopped is still from a superseded media
        assertTrue(gens.isStale)
        gens.reached(b)
        assertFalse(gens.isStale)
    }

    @Test
    fun `a late boundary from an older request does not clear a newer one`() {
        val gens = PlayerGenerations()
        val a = gens.request()
        gens.reached(a)
        val b = gens.request()
        gens.reached(a)
        assertTrue(gens.isStale)
        gens.reached(b)
        assertFalse(gens.isStale)
    }
}
