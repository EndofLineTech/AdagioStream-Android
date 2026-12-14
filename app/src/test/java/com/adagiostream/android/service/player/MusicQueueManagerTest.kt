package com.adagiostream.android.service.player

import com.adagiostream.android.testutil.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.random.Random

/**
 * Pure queue-model logic for the Navidrome E3 engine (baw.3.1).
 *
 * Covers navigation (next/previous), wrap/stop behaviour per repeat mode, and
 * shuffle (all tracks present + order changed). Deterministic where shuffle is
 * involved via a seeded [Random].
 */
class MusicQueueManagerTest {

    private lateinit var manager: MusicQueueManager

    @Before
    fun setUp() {
        manager = MusicQueueManager()
    }

    // ---- setQueue / current ----------------------------------------------

    @Test
    fun `empty queue has no current and navigation returns null`() {
        manager.setQueue(emptyList())
        assertNull(manager.current())
        assertNull(manager.next())
        assertNull(manager.previous())
        assertTrue(manager.isEmpty)
        assertEquals(0, manager.size)
    }

    @Test
    fun `setQueue starts at the requested index`() {
        val tracks = TestFixtures.makeTracks(3)
        manager.setQueue(tracks, startIndex = 1)
        assertEquals(tracks[1], manager.current())
        assertEquals(1, manager.currentIndex)
    }

    @Test
    fun `setQueue clamps an out-of-bounds start index`() {
        val tracks = TestFixtures.makeTracks(3)
        manager.setQueue(tracks, startIndex = 99)
        assertEquals(tracks[2], manager.current())
        manager.setQueue(tracks, startIndex = -5)
        assertEquals(tracks[0], manager.current())
    }

    // ---- next / previous, repeat OFF -------------------------------------

    @Test
    fun `next walks forward then stops at the end when repeat is off`() {
        val tracks = TestFixtures.makeTracks(3)
        manager.setQueue(tracks, startIndex = 0)

        assertEquals(tracks[1], manager.next())
        assertEquals(tracks[2], manager.next())
        assertNull(manager.next()) // stop at end
        // current stays on the last track after a stop
        assertEquals(tracks[2], manager.current())
    }

    @Test
    fun `previous at the first track restarts current when repeat is off`() {
        val tracks = TestFixtures.makeTracks(3)
        manager.setQueue(tracks, startIndex = 0)
        assertEquals(tracks[0], manager.previous())
        assertEquals(0, manager.currentIndex)
    }

    @Test
    fun `previous walks backward`() {
        val tracks = TestFixtures.makeTracks(3)
        manager.setQueue(tracks, startIndex = 2)
        assertEquals(tracks[1], manager.previous())
        assertEquals(tracks[0], manager.previous())
    }

    // ---- repeat ALL -------------------------------------------------------

    @Test
    fun `next wraps from last to first when repeat is all`() {
        val tracks = TestFixtures.makeTracks(3)
        manager.repeatMode = RepeatMode.All
        manager.setQueue(tracks, startIndex = 2)
        assertEquals(tracks[0], manager.next())
    }

    @Test
    fun `previous wraps from first to last when repeat is all`() {
        val tracks = TestFixtures.makeTracks(3)
        manager.repeatMode = RepeatMode.All
        manager.setQueue(tracks, startIndex = 0)
        assertEquals(tracks[2], manager.previous())
    }

    // ---- repeat ONE (manual nav is a no-trap; behaves like off) ----------

    @Test
    fun `repeat one does not trap manual next`() {
        val tracks = TestFixtures.makeTracks(3)
        manager.repeatMode = RepeatMode.One
        manager.setQueue(tracks, startIndex = 0)
        assertEquals(tracks[1], manager.next())
    }

    @Test
    fun `repeat one stops manual next at end (like off)`() {
        val tracks = TestFixtures.makeTracks(3)
        manager.repeatMode = RepeatMode.One
        manager.setQueue(tracks, startIndex = 2)
        assertNull(manager.next())
    }

    // ---- single-track edge cases -----------------------------------------

    @Test
    fun `single track next stops when repeat off`() {
        manager.setQueue(TestFixtures.makeTracks(1))
        assertNull(manager.next())
    }

    @Test
    fun `single track next repeats itself when repeat all`() {
        val tracks = TestFixtures.makeTracks(1)
        manager.repeatMode = RepeatMode.All
        manager.setQueue(tracks)
        assertEquals(tracks[0], manager.next())
    }

    // ---- shuffle: all present + order changed ----------------------------

    @Test
    fun `shuffle play order contains every track exactly once`() {
        manager.random = Random(42)
        manager.setShuffle(true)
        manager.setQueue(TestFixtures.makeTracks(10), startIndex = 0)

        val order = manager.playOrder()
        assertEquals(10, order.size)
        assertEquals((0 until 10).toList(), order.sorted())
    }

    @Test
    fun `shuffle changes the play order`() {
        manager.random = Random(42)
        manager.setShuffle(true)
        manager.setQueue(TestFixtures.makeTracks(10), startIndex = 0)

        assertFalse("shuffle order must differ from canonical", manager.playOrder() == (0 until 10).toList())
    }

    @Test
    fun `enabling shuffle keeps the current track playing first`() {
        val tracks = TestFixtures.makeTracks(10)
        manager.random = Random(7)
        manager.setQueue(tracks, startIndex = 4)
        manager.setShuffle(true)

        // Current track is pinned at the head of the shuffle order.
        assertEquals(tracks[4], manager.current())
        assertEquals(4, manager.playOrder().first())
    }

    @Test
    fun `disabling shuffle resumes natural order from the current track`() {
        val tracks = TestFixtures.makeTracks(5)
        manager.random = Random(7)
        manager.setQueue(tracks, startIndex = 0)
        manager.setShuffle(true)
        manager.next()
        val resumeTrack = manager.current()

        manager.setShuffle(false)
        // Same track is still current; order is canonical again.
        assertEquals(resumeTrack, manager.current())
        assertEquals((0 until 5).toList(), manager.playOrder())
        // Navigation now follows natural index order.
        val idx = manager.currentIndex
        if (idx < 4) assertEquals(tracks[idx + 1], manager.next())
    }

    @Test
    fun `shuffle traversal visits all tracks then stops when repeat off`() {
        val tracks = TestFixtures.makeTracks(6)
        manager.random = Random(99)
        manager.setShuffle(true)
        manager.setQueue(tracks, startIndex = 0)

        val visited = mutableListOf(manager.currentIndex)
        repeat(5) { manager.next()?.let { visited.add(manager.currentIndex) } }

        assertEquals((0 until 6).toList(), visited.sorted())
        assertNull("stops at end of shuffle order when repeat off", manager.next())
    }

    @Test
    fun `shuffle reshuffles and wraps when repeat all reaches the end`() {
        val tracks = TestFixtures.makeTracks(4)
        manager.random = Random(5)
        manager.repeatMode = RepeatMode.All
        manager.setShuffle(true)
        manager.setQueue(tracks, startIndex = 0)

        // Walk a full lap plus one — must keep yielding tracks (never null).
        repeat(tracks.size + 1) { assertTrue(manager.next() != null) }
    }

    // ---- moveItem (baw.9.3) — Up Next reorder ------------------------------

    @Test
    fun `moveItem reorders the canonical queue when shuffle is off`() {
        val tracks = TestFixtures.makeTracks(5)
        manager.setQueue(tracks, startIndex = 0)

        manager.moveItem(from = 4, to = 0) // move last track to the front

        assertEquals(tracks[4], manager.queue[0])
        assertEquals(tracks[0], manager.queue[1])
        assertEquals((0 until 5).toList(), manager.playOrder()) // still canonical order
    }

    @Test
    fun `moveItem with shuffle off replaces the queue list instance, never mutates in place`() {
        // CONTRACT (baw.18): AudioPlaybackService persists the queue only when the
        // PlaybackSource queue List INSTANCE changes (=== identity check). An
        // in-place mutation here would mean reorders never re-persist, so resume
        // after process death would silently restore the pre-reorder queue.
        val tracks = TestFixtures.makeTracks(5)
        manager.setQueue(tracks, startIndex = 0)
        val before = manager.queue

        manager.moveItem(from = 4, to = 0)

        assertFalse("moveItem must replace the queue instance", before === manager.queue)
        assertEquals(tracks, before) // the old instance is untouched
        assertEquals(tracks[4], manager.queue[0]) // the new instance is reordered
    }

    @Test
    fun `moveItem keeps the currently playing track active when it moves`() {
        val tracks = TestFixtures.makeTracks(5)
        manager.setQueue(tracks, startIndex = 1) // track-1 is playing

        manager.moveItem(from = 1, to = 4) // drag the now-playing row to the end

        assertEquals(tracks[1], manager.current())
        assertEquals(4, manager.currentIndex)
    }

    @Test
    fun `moveItem shifts currentIndex when an earlier item moves past it`() {
        val tracks = TestFixtures.makeTracks(5)
        manager.setQueue(tracks, startIndex = 2) // track-2 is playing

        manager.moveItem(from = 0, to = 3) // move track-0 from before to after current

        // track-2 shifts left by one since something before it moved past it.
        assertEquals(tracks[2], manager.current())
        assertEquals(1, manager.currentIndex)
    }

    @Test
    fun `moveItem is a no-op on an empty queue`() {
        manager.moveItem(0, 1) // must not throw
        assertTrue(manager.isEmpty)
    }

    @Test
    fun `moveItem is a no-op for out-of-range or equal indices`() {
        val tracks = TestFixtures.makeTracks(3)
        manager.setQueue(tracks, startIndex = 0)

        manager.moveItem(from = 0, to = 0)
        manager.moveItem(from = -1, to = 1)
        manager.moveItem(from = 1, to = 99)

        assertEquals(tracks, manager.queue)
    }

    @Test
    fun `moveItem when shuffled reorders only the play order, not the canonical queue`() {
        val tracks = TestFixtures.makeTracks(6)
        manager.random = Random(99)
        manager.setShuffle(true)
        manager.setQueue(tracks, startIndex = 0) // track-0 pinned first in shuffle order

        val canonicalBefore = manager.queue
        val orderBefore = manager.playOrder()

        // Move the item at shuffle-order position 1 to the end of the play order.
        manager.moveItem(from = 1, to = orderBefore.lastIndex)

        // Canonical queue (album order) is untouched by a shuffle-mode reorder.
        assertEquals(canonicalBefore, manager.queue)
        // But the upcoming play order has changed.
        assertTrue(manager.playOrder() != orderBefore)
        assertEquals(orderBefore.size, manager.playOrder().toSet().size) // still a full permutation
        // The currently playing track (still pinned first) is unaffected.
        assertEquals(tracks[0], manager.current())
    }

    @Test
    fun `moveItem when shuffled preserves the currently playing track through a reorder`() {
        val tracks = TestFixtures.makeTracks(6)
        manager.random = Random(7)
        manager.setQueue(tracks, startIndex = 3)
        manager.setShuffle(true)
        manager.next() // advance so the "now playing" row isn't at shuffle position 0

        val nowPlaying = manager.current()
        val playingShufflePos = manager.playOrder().indexOf(manager.currentIndex)

        // Drag the first upcoming row to the very end — must not disturb playback.
        manager.moveItem(from = 0, to = manager.playOrder().lastIndex)

        assertEquals(nowPlaying, manager.current())
        // Re-disabling shuffle resumes the ORIGINAL canonical order untouched.
        manager.setShuffle(false)
        assertEquals(tracks, manager.queue)
        assertTrue("sanity: a playing position existed pre-move", playingShufflePos >= 0)
    }

    // ---- iOS PlaybackQueueNavigationTests parity matrix (ir7.11 / iOS aqz.4) ----
    // shuffle off/on x repeat off/one/all x first/middle/last, for next,
    // previous and auto-advance. "advance" mirrors MusicPlaybackCoordinator.onTrackEnded:
    // repeat-one restarts current, everything else is next().

    private val n = 5
    private val first = 0
    private val middle = 2
    private val last = 4

    private fun advance(): Int? = when (autoAdvanceAction(manager.repeatMode)) {
        AutoAdvanceAction.RestartCurrent -> manager.currentIndex
        AutoAdvanceAction.AdvanceToNext -> manager.next()?.let { manager.currentIndex }
    }

    private fun linear(mode: RepeatMode, at: Int) {
        manager = MusicQueueManager()
        manager.repeatMode = mode
        manager.setQueue(TestFixtures.makeTracks(n), startIndex = at)
    }

    /** Shuffle on (seeded), cursor at shuffle [position]; returns the play order. */
    private fun shuffled(mode: RepeatMode, position: Int): List<Int> {
        manager = MusicQueueManager()
        manager.random = Random(11)
        manager.repeatMode = mode
        manager.setShuffle(true)
        manager.setQueue(TestFixtures.makeTracks(n), startIndex = 0)
        repeat(position) { manager.next() }
        val order = manager.playOrder()
        assertEquals("precondition: cursor at $position", order[position], manager.currentIndex)
        return order
    }

    private fun cursor(): Int = manager.playOrder().indexOf(manager.currentIndex)

    @Test
    fun `matrix - linear next`() {
        val cases = listOf(
            Triple(RepeatMode.Off, first, 1), Triple(RepeatMode.Off, middle, 3), Triple(RepeatMode.Off, last, null),
            Triple(RepeatMode.One, first, 1), Triple(RepeatMode.One, middle, 3), Triple(RepeatMode.One, last, null),
            Triple(RepeatMode.All, first, 1), Triple(RepeatMode.All, middle, 3), Triple(RepeatMode.All, last, 0),
        )
        for ((mode, from, expected) in cases) {
            linear(mode, from)
            assertEquals("next $mode from $from", expected, manager.next()?.let { manager.currentIndex })
            assertEquals("index after next $mode from $from", expected ?: from, manager.currentIndex)
        }
    }

    @Test
    fun `matrix - linear previous`() {
        val cases = listOf(
            Triple(RepeatMode.Off, first, 0), Triple(RepeatMode.Off, middle, 1), Triple(RepeatMode.Off, last, 3),
            Triple(RepeatMode.One, first, 0), Triple(RepeatMode.One, middle, 1), Triple(RepeatMode.One, last, 3),
            Triple(RepeatMode.All, first, 4), Triple(RepeatMode.All, middle, 1), Triple(RepeatMode.All, last, 3),
        )
        for ((mode, from, expected) in cases) {
            linear(mode, from)
            manager.previous()
            assertEquals("previous $mode from $from", expected, manager.currentIndex)
        }
    }

    @Test
    fun `matrix - linear advance`() {
        val cases = listOf(
            Triple(RepeatMode.Off, first, 1), Triple(RepeatMode.Off, middle, 3), Triple(RepeatMode.Off, last, null),
            Triple(RepeatMode.One, first, 0), Triple(RepeatMode.One, middle, 2), Triple(RepeatMode.One, last, 4),
            Triple(RepeatMode.All, first, 1), Triple(RepeatMode.All, middle, 3), Triple(RepeatMode.All, last, 0),
        )
        for ((mode, from, expected) in cases) {
            linear(mode, from)
            assertEquals("advance $mode from $from", expected, advance())
            assertEquals(expected ?: from, manager.currentIndex)
        }
    }

    @Test
    fun `matrix - shuffle next follows order from first and middle`() {
        for (mode in RepeatMode.entries) {
            for (pos in listOf(first, middle)) {
                val order = shuffled(mode, pos)
                manager.next()
                assertEquals("next $mode pos $pos", order[pos + 1], manager.currentIndex)
                assertEquals(pos + 1, cursor())
            }
        }
    }

    @Test
    fun `matrix - shuffle next at end stops unless repeat all`() {
        for (mode in listOf(RepeatMode.Off, RepeatMode.One)) {
            val order = shuffled(mode, last)
            assertNull("end of shuffle order stops for $mode", manager.next())
            assertEquals("order untouched on stop", order, manager.playOrder())
            assertEquals("cursor untouched on stop", order[last], manager.currentIndex)
        }
    }

    @Test
    fun `matrix - shuffle next at end with repeat all reshuffles and wraps`() {
        shuffled(RepeatMode.All, last)
        val next = manager.next()
        assertEquals("full reshuffle is a permutation", (0 until n).toList(), manager.playOrder().sorted())
        assertEquals(0, cursor())
        assertEquals(manager.queue[manager.playOrder()[0]], next)
    }

    @Test
    fun `matrix - shuffle advance`() {
        // One replays the playing index without moving the cursor.
        for (pos in listOf(first, middle, last)) {
            val order = shuffled(RepeatMode.One, pos)
            assertEquals(order[pos], advance())
            assertEquals(pos, cursor())
        }
        // Off: step, stop at end.
        var order = shuffled(RepeatMode.Off, middle)
        assertEquals(order[middle + 1], advance())
        shuffled(RepeatMode.Off, last)
        assertNull(advance())
        // All: step, wrap at end with a full reshuffle.
        order = shuffled(RepeatMode.All, first)
        assertEquals(order[first + 1], advance())
        shuffled(RepeatMode.All, last)
        val wrapped = advance()
        assertEquals(0, cursor())
        assertEquals((0 until n).toList(), manager.playOrder().sorted())
        assertEquals(manager.playOrder()[0], wrapped)
    }

    @Test
    fun `matrix - shuffle previous`() {
        for (mode in RepeatMode.entries) {
            for (pos in listOf(middle, last)) {
                val order = shuffled(mode, pos)
                manager.previous()
                assertEquals("prev $mode pos $pos", order[pos - 1], manager.currentIndex)
            }
            val order = shuffled(mode, first)
            manager.previous()
            val expectedPos = if (mode == RepeatMode.All) last else first
            assertEquals("prev $mode at start", order[expectedPos], manager.currentIndex)
            assertEquals(expectedPos, cursor())
        }
    }

    @Test
    fun `setQueue with shuffle on pins the start track first`() {
        for (index in listOf(first, middle, last)) {
            manager = MusicQueueManager().apply { random = Random(index); setShuffle(true) }
            manager.setQueue(TestFixtures.makeTracks(n), startIndex = index)
            assertEquals(index, manager.playOrder().first())
            assertEquals((0 until n).toList(), manager.playOrder().sorted())
            assertEquals(index, manager.currentIndex)
        }
    }

    @Test
    fun `clearing the queue keeps shuffle and repeat preferences`() {
        shuffled(RepeatMode.All, middle)
        manager.setQueue(emptyList())
        assertEquals(-1, manager.currentIndex)
        assertEquals(emptyList<Int>(), manager.playOrder())
        assertTrue(manager.shuffleEnabled)
        assertEquals(RepeatMode.All, manager.repeatMode)
    }

    @Test
    fun `toggling shuffle on with no queue leaves the order empty`() {
        manager.toggleShuffle()
        assertTrue(manager.shuffleEnabled)
        assertEquals(emptyList<Int>(), manager.playOrder())
    }

    // ---- jump (ir7.11 / iOS PlaybackQueue.jump) -----------------------------

    @Test
    fun `jump under shuffle moves the cursor and keeps the order`() {
        val order = shuffled(RepeatMode.Off, first)
        manager.jump(order[3])
        assertEquals(order, manager.playOrder())
        assertEquals(order[3], manager.currentIndex)
        assertEquals(3, cursor())
        manager.previous()
        assertEquals("history preserved", order[2], manager.currentIndex)
    }

    @Test
    fun `jump with shuffle off only sets the index`() {
        linear(RepeatMode.Off, first)
        manager.jump(4)
        assertEquals(4, manager.currentIndex)
        assertEquals((0 until n).toList(), manager.playOrder())
    }

    @Test
    fun `jump out of range is a no-op`() {
        linear(RepeatMode.Off, middle)
        manager.jump(99)
        manager.jump(-1)
        assertEquals(middle, manager.currentIndex)
    }

    // ---- repeat mode cycle ------------------------------------------------

    @Test
    fun `cycleRepeatMode goes off to all to one to off`() {
        assertEquals(RepeatMode.Off, manager.repeatMode)
        manager.cycleRepeatMode(); assertEquals(RepeatMode.All, manager.repeatMode)
        manager.cycleRepeatMode(); assertEquals(RepeatMode.One, manager.repeatMode)
        manager.cycleRepeatMode(); assertEquals(RepeatMode.Off, manager.repeatMode)
    }
}
