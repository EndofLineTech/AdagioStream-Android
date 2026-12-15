package com.adagiostream.android.ui.screens.nowplaying

import com.adagiostream.android.service.audiobookshelf.AbsChapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** beads_adagio-ir7.15.3: pure logic behind the audiobook chapter list (Android-only). */
class AudiobookChapterListLogicTest {

    private val ch1 = AbsChapter(id = 1, title = "Opening", start = 0.0, end = 600.0)
    private val ch2 = AbsChapter(id = 2, title = "Middle", start = 600.0, end = 3725.9)
    private val ch3 = AbsChapter(id = 3, title = "", start = 3725.9, end = 7200.0)
    private val chapters = listOf(ch1, ch2, ch3)

    // --- rows ---

    @Test
    fun `rows show the title and start time, m-ss under an hour and h-mm-ss from an hour`() {
        val rows = chapterRows(chapters)
        assertEquals(listOf("0:00", "10:00", "1:02:05"), rows.map { it.startLabel })
        assertEquals("Opening", rows[0].title)
        assertEquals("Middle", rows[1].title)
    }

    @Test
    fun `blank title falls back to its 1-based chapter number`() {
        assertEquals("Chapter 3", chapterRows(chapters)[2].title)
    }

    @Test
    fun `seek target is the chapter's book-global start`() {
        assertEquals(listOf(0.0, 600.0, 3725.9), chapterRows(chapters).map { it.seekSeconds })
    }

    @Test
    fun `negative start seeks to zero and labels 0-00`() {
        val row = chapterRows(listOf(AbsChapter(id = 1, title = "x", start = -3.0, end = 10.0))).single()
        assertEquals(0.0, row.seekSeconds, 0.0)
        assertEquals("0:00", row.startLabel)
    }

    @Test
    fun `no chapters gives no rows`() {
        assertEquals(emptyList<ChapterRow>(), chapterRows(emptyList()))
    }

    // --- current chapter index ---

    @Test
    fun `current chapter index is its position in the list`() {
        assertEquals(1, currentChapterIndex(chapters, ch2))
    }

    @Test
    fun `no current chapter, or one not in the list, has no index`() {
        assertNull(currentChapterIndex(chapters, null))
        assertNull(currentChapterIndex(chapters, AbsChapter(id = 99, title = "other", start = 1.0, end = 2.0)))
    }
}
