package com.adagiostream.android.service.player

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    @Test
    fun `the boundary is posted even when the stop throws`() {
        val boundary = CountDownLatch(1)
        val thread = VlcPlayerThread { it(); boundary.countDown() } // runs on vlc-player; fine for one stop
        val player = mockk<MediaPlayer> { every { stop() } throws IllegalStateException("native stop failed") }
        thread.stop(player, rethrow = false)
        assertTrue("boundary never posted", boundary.await(5, TimeUnit.SECONDS))
        assertFalse("a throwing stop must not leave events stale forever", thread.gens.isStale)
        thread.shutdown()
    }

    @Test
    fun `a superseded queued open never runs and releases its media`() {
        val boundaries = CountDownLatch(2)
        val thread = VlcPlayerThread { it(); boundaries.countDown() }
        val player = mockk<MediaPlayer>(relaxed = true)
        val stale = mockk<Media>(relaxed = true)
        val slowStop = CountDownLatch(1)
        thread.run("slow stop") { slowStop.await() } // holds vlc-player, like a dead-RTSP stop
        val gen = thread.stop(player)
        thread.open(player, gen, stale)
        thread.stop(player) // next/stop while the open is still queued
        slowStop.countDown()
        assertTrue(boundaries.await(5, TimeUnit.SECONDS))
        verify { stale.release() }
        verify(exactly = 0) { player.setMedia(any()); player.play() }
        thread.shutdown()
    }
}
