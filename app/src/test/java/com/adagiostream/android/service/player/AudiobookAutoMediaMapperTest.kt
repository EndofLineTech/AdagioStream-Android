package com.adagiostream.android.service.player

import android.net.Uri
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.audiobookshelf.AbsLibrary
import com.adagiostream.android.service.audiobookshelf.AbsLibraryItem
import com.adagiostream.android.service.audiobookshelf.AbsMedia
import com.adagiostream.android.service.audiobookshelf.AbsMediaProgress
import com.adagiostream.android.service.audiobookshelf.AbsMetadata
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.testutil.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit tests for [AudiobookAutoMediaMapper] (beads_adagio-59p.1.7).
 *
 * Mirrors [MusicAutoMediaMapperTest]'s goals:
 *
 * 1. **Audiobook browse path** — node IDs round-trip, the library-picker-vs-
 *    flat-list decision matches the iOS CarPlay shape, and book rows carry the
 *    author + progress-hint subtitle.
 *
 * 2. **Routing non-regression guard** — audiobook IDs are never captured by
 *    the IPTV or music sub-trees, and vice versa.
 */
@RunWith(RobolectricTestRunner::class)
class AudiobookAutoMediaMapperTest {

    private fun library(id: String, name: String = "Library $id") =
        AbsLibrary(id = id, name = name, mediaType = "book")

    private fun book(
        id: String,
        title: String? = "Book $id",
        author: String? = "Author $id",
        progress: Double? = null,
        isFinished: Boolean? = null,
        currentTime: Double? = null,
    ) = AbsLibraryItem(
        id = id,
        media = AbsMedia(metadata = AbsMetadata(title = title, authorName = author)),
        userMediaProgress = if (progress != null || isFinished != null) {
            AbsMediaProgress(progress = progress, isFinished = isFinished, currentTime = currentTime)
        } else {
            null
        },
    )

    // =========================================================================
    // isAudiobookId — routing guard
    // =========================================================================

    @Test
    fun `isAudiobookId returns true for all audiobook node IDs`() {
        assertTrue(AudiobookAutoMediaMapper.isAudiobookId(AudiobookAutoMediaMapper.AUDIOBOOKS_ROOT_ID))
        assertTrue(AudiobookAutoMediaMapper.isAudiobookId("audiobooks_library_lib1"))
        assertTrue(AudiobookAutoMediaMapper.isAudiobookId("audiobooks_book_item1"))
    }

    @Test
    fun `isAudiobookId returns false for IPTV and music node IDs`() {
        // IPTV well-known nodes + prefixes
        assertFalse(AudiobookAutoMediaMapper.isAudiobookId("root"))
        assertFalse(AudiobookAutoMediaMapper.isAudiobookId("favorites"))
        assertFalse(AudiobookAutoMediaMapper.isAudiobookId("loved_songs"))
        assertFalse(AudiobookAutoMediaMapper.isAudiobookId("custom_playlist_abc"))
        assertFalse(AudiobookAutoMediaMapper.isAudiobookId("custom_group_xyz"))
        assertFalse(AudiobookAutoMediaMapper.isAudiobookId("Sports"))
        // Music sub-tree
        assertFalse(AudiobookAutoMediaMapper.isAudiobookId(MusicAutoMediaMapper.MUSIC_ROOT_ID))
        assertFalse(AudiobookAutoMediaMapper.isAudiobookId("music_track_t1"))
        assertFalse(AudiobookAutoMediaMapper.isAudiobookId("music_album_al1"))
        // Edge: empty string
        assertFalse(AudiobookAutoMediaMapper.isAudiobookId(""))
    }

    /** Cross guard: no audiobook ID may be swallowed by the music routing. */
    @Test
    fun `audiobook node IDs are never music IDs`() {
        assertFalse(MusicAutoMediaMapper.isMusicId(AudiobookAutoMediaMapper.AUDIOBOOKS_ROOT_ID))
        assertFalse(MusicAutoMediaMapper.isMusicId("audiobooks_library_lib1"))
        assertFalse(MusicAutoMediaMapper.isMusicId("audiobooks_book_item1"))
    }

    // =========================================================================
    // ID round-trip (build/parse)
    // =========================================================================

    @Test
    fun `libraryIdFrom strips the audiobooks_library_ prefix`() {
        val built = "${AudiobookAutoMediaMapper.AUDIOBOOK_LIBRARY_PREFIX}lib-42"
        assertEquals("lib-42", AudiobookAutoMediaMapper.libraryIdFrom(built))
    }

    @Test
    fun `bookIdFrom strips the audiobooks_book_ prefix`() {
        val built = "${AudiobookAutoMediaMapper.AUDIOBOOK_BOOK_PREFIX}li_abc123"
        assertEquals("li_abc123", AudiobookAutoMediaMapper.bookIdFrom(built))
    }

    @Test
    fun `library node IDs built by audiobooksRootChildren round-trip through libraryIdFrom`() {
        val items = AudiobookAutoMediaMapper.audiobooksRootChildren(
            bookLibraries = listOf(library("l1"), library("l2")),
            booksFor = { null },
        )
        assertEquals(listOf("l1", "l2"), items.map { AudiobookAutoMediaMapper.libraryIdFrom(it.mediaId) })
    }

    @Test
    fun `book item IDs round-trip through bookIdFrom`() {
        val items = AudiobookAutoMediaMapper.bookItems(listOf(book("b1"), book("b2")))
        assertEquals(listOf("b1", "b2"), items.map { AudiobookAutoMediaMapper.bookIdFrom(it.mediaId) })
    }

    // =========================================================================
    // audiobooksRootItem
    // =========================================================================

    @Test
    fun `audiobooksRootItem has correct ID, is browsable, is not playable`() {
        val item = AudiobookAutoMediaMapper.audiobooksRootItem()

        assertEquals(AudiobookAutoMediaMapper.AUDIOBOOKS_ROOT_ID, item.mediaId)
        assertTrue("audiobooksRootItem must be browsable", item.mediaMetadata.isBrowsable ?: false)
        assertFalse("audiobooksRootItem must not be playable", item.mediaMetadata.isPlayable ?: true)
        assertEquals("Audiobooks", item.mediaMetadata.title?.toString())
    }

    // =========================================================================
    // audiobooksRootChildren — library-picker vs flat-list decision
    // =========================================================================

    @Test
    fun `more than one library produces a browsable picker node per library`() {
        var booksForCalled = false
        val items = AudiobookAutoMediaMapper.audiobooksRootChildren(
            bookLibraries = listOf(library("l1", "Fiction"), library("l2", "Non-fiction")),
            booksFor = { booksForCalled = true; emptyList() },
        )

        assertEquals(2, items.size)
        assertEquals("audiobooks_library_l1", items[0].mediaId)
        assertEquals("audiobooks_library_l2", items[1].mediaId)
        assertEquals("Fiction", items[0].mediaMetadata.title?.toString())
        assertEquals("Non-fiction", items[1].mediaMetadata.title?.toString())
        items.forEach { item ->
            assertTrue("${item.mediaId} must be browsable", item.mediaMetadata.isBrowsable ?: false)
            assertFalse("${item.mediaId} must not be playable", item.mediaMetadata.isPlayable ?: true)
        }
        assertFalse("picker level must not resolve books", booksForCalled)
    }

    @Test
    fun `exactly one library goes straight to the flat playable book list`() {
        val items = AudiobookAutoMediaMapper.audiobooksRootChildren(
            bookLibraries = listOf(library("l1")),
            booksFor = { libraryId ->
                assertEquals("l1", libraryId)
                listOf(book("b1"), book("b2"))
            },
        )

        assertEquals(2, items.size)
        assertEquals("audiobooks_book_b1", items[0].mediaId)
        assertEquals("audiobooks_book_b2", items[1].mediaId)
        items.forEach { item ->
            assertTrue("${item.mediaId} must be playable", item.mediaMetadata.isPlayable ?: false)
            assertFalse("${item.mediaId} must not be browsable", item.mediaMetadata.isBrowsable ?: true)
        }
    }

    /** Books not fetched yet (or the fetch failed) → empty children, no crash. */
    @Test
    fun `single library with unfetched books returns empty children`() {
        val items = AudiobookAutoMediaMapper.audiobooksRootChildren(
            bookLibraries = listOf(library("l1")),
            booksFor = { null },
        )
        assertEquals(0, items.size)
    }

    @Test
    fun `no book libraries returns empty children`() {
        val items = AudiobookAutoMediaMapper.audiobooksRootChildren(
            bookLibraries = emptyList(),
            booksFor = { listOf(book("b1")) },
        )
        assertEquals(0, items.size)
    }

    // =========================================================================
    // bookItems — playable rows with author + progress subtitle and cover art
    // =========================================================================

    @Test
    fun `bookItems maps title and falls back to Untitled`() {
        val items = AudiobookAutoMediaMapper.bookItems(listOf(book("b1", title = "Dune"), book("b2", title = null)))
        assertEquals("Dune", items[0].mediaMetadata.title?.toString())
        assertEquals("Untitled", items[1].mediaMetadata.title?.toString())
    }

    @Test
    fun `bookItems resolves cover art from the item id when a resolver is provided`() {
        val items = AudiobookAutoMediaMapper.bookItems(listOf(book("b1"))) { id ->
            Uri.parse("https://abs.example/api/items/$id/cover?token=t")
        }
        assertEquals(
            Uri.parse("https://abs.example/api/items/b1/cover?token=t"),
            items[0].mediaMetadata.artworkUri,
        )
    }

    @Test
    fun `bookItems leaves artwork null without a resolver`() {
        assertNull(AudiobookAutoMediaMapper.bookItems(listOf(book("b1")))[0].mediaMetadata.artworkUri)
    }

    @Test
    fun `bookItems sets the subtitle on both subtitle and artist fields`() {
        val item = AudiobookAutoMediaMapper.bookItems(
            listOf(book("b1", author = "Frank Herbert", progress = 0.45)),
        )[0]
        assertEquals("Frank Herbert · 45% listened", item.mediaMetadata.subtitle?.toString())
        assertEquals("Frank Herbert · 45% listened", item.mediaMetadata.artist?.toString())
    }

    // =========================================================================
    // bookSubtitle — progress hint formatting (shared progressBadge rules)
    // =========================================================================

    @Test
    fun `subtitle is author plus percent listened for an in-progress book`() {
        assertEquals(
            "Frank Herbert · 45% listened",
            AudiobookAutoMediaMapper.bookSubtitle(book("b1", author = "Frank Herbert", progress = 0.45)),
        )
    }

    @Test
    fun `subtitle is author plus Finished when the server flag is set`() {
        assertEquals(
            "Frank Herbert · Finished",
            AudiobookAutoMediaMapper.bookSubtitle(book("b1", author = "Frank Herbert", isFinished = true)),
        )
    }

    @Test
    fun `subtitle is author plus Finished within 10 s of the end without the flag`() {
        assertEquals(
            "Frank Herbert · Finished",
            AudiobookAutoMediaMapper.bookSubtitle(book("b1", author = "Frank Herbert", progress = 0.999, currentTime = 3596.4)),
        )
    }

    @Test
    fun `subtitle percent rounds like iOS and 30 s left is not finished`() {
        assertEquals(
            "Frank Herbert · 46% listened",
            AudiobookAutoMediaMapper.bookSubtitle(book("b1", author = "Frank Herbert", progress = 0.456)),
        )
        assertEquals(
            "Frank Herbert · 99% listened",
            AudiobookAutoMediaMapper.bookSubtitle(book("b1", author = "Frank Herbert", progress = 3570.0 / 3600.0, currentTime = 3570.0)),
        )
    }

    @Test
    fun `subtitle is author only for an unstarted book`() {
        assertEquals(
            "Frank Herbert",
            AudiobookAutoMediaMapper.bookSubtitle(book("b1", author = "Frank Herbert")),
        )
    }

    @Test
    fun `subtitle is the progress hint alone when the author is missing`() {
        assertEquals(
            "45% listened",
            AudiobookAutoMediaMapper.bookSubtitle(book("b1", author = null, progress = 0.45)),
        )
    }

    @Test
    fun `subtitle is null when neither author nor progress exists`() {
        assertNull(AudiobookAutoMediaMapper.bookSubtitle(book("b1", author = null)))
    }

    // =========================================================================
    // The account a browsed item came from (beads_adagio-wrmk)
    // =========================================================================

    private fun abs(id: String, enabled: Boolean = true) = Account(
        id = id, name = "ABS $id", isEnabled = enabled,
        type = AccountType.Audiobookshelf(host = "https://abs.example", username = "user-$id", accessToken = "at", refreshToken = "rt"),
    )

    @Test
    fun `a book row carries the account it was browsed from`() {
        val item = AudiobookAutoMediaMapper.bookItems(listOf(book("b_1")), accountId = "acct-b")[0]
        assertEquals("b_1", AudiobookAutoMediaMapper.bookIdFrom(item.mediaId))
        assertEquals("acct-b", AudiobookAutoMediaMapper.accountIdFrom(item.mediaId))
    }

    @Test
    fun `the root's flat book list carries the account too`() {
        val items = AudiobookAutoMediaMapper.audiobooksRootChildren(listOf(library("l1")), { listOf(book("b1")) }, accountId = "acct-b")
        assertEquals("acct-b", AudiobookAutoMediaMapper.accountIdFrom(items[0].mediaId))
    }

    @Test
    fun `a book id from before rows carried an account names none`() {
        assertEquals("b1", AudiobookAutoMediaMapper.bookIdFrom("audiobooks_book_b1"))
        assertNull(AudiobookAutoMediaMapper.accountIdFrom("audiobooks_book_b1"))
    }

    @Test
    fun `a tap plays through the row's account, not the first one`() {
        val accounts = listOf(abs("acct-a"), abs("acct-b"))
        assertEquals("acct-b", AudiobookAutoMediaMapper.accountFor("acct-b", accounts)?.id)
        assertEquals("a row without one: the first, as before", "acct-a", AudiobookAutoMediaMapper.accountFor(null, accounts)?.id)
        assertNull("gone", AudiobookAutoMediaMapper.accountFor("acct-c", accounts))
        // beads_adagio-9m6w: CarPlay still plays through the account it listed the book under.
        assertEquals("turned off", "acct-b", AudiobookAutoMediaMapper.accountFor("acct-b", listOf(abs("acct-a"), abs("acct-b", enabled = false)))?.id)
        assertEquals("a row without one: never a turned off one", "acct-b", AudiobookAutoMediaMapper.accountFor(null, listOf(abs("acct-a", enabled = false), abs("acct-b")))?.id)
    }

    // =========================================================================
    // Downloads list (beads_adagio-97s8, parity-3c0)
    // =========================================================================

    private fun download(id: String, accountId: String = "home", status: String = DownloadStatus.COMPLETED, author: String? = "Author") =
        AudiobookDownloadEntity(id = id, accountId = accountId, title = "Title $id", author = author, status = status, createdAt = 0, updatedAt = 0)

    @Test
    fun `downloads list books and episodes with ids the tap handlers play, labelled as the storage screen labels them`() {
        val cover = Uri.parse("content://cover/show")
        val items = AudiobookAutoMediaMapper.downloadItems(
            listOf(download("b1"), download("episode:show:ep", author = "The Show")),
            labels = mapOf("home" to "Home"),
            coverArtUri = { accountId, itemId -> cover.takeIf { accountId == "home" && itemId == "show" } },
        )
        assertEquals(listOf("audiobooks_book_b1|home", PodcastAutoMediaMapper.episodeMediaId("show", "ep", "home")), items.map { it.mediaId })
        assertEquals(listOf("Title b1", "Title episode:show:ep"), items.map { it.mediaMetadata.title.toString() })
        assertEquals(listOf("Home · Author", "Home · The Show"), items.map { it.mediaMetadata.subtitle.toString() })
        assertEquals("the episode's show cover", listOf(null, cover), items.map { it.mediaMetadata.artworkUri })
        assertTrue(items.all { it.mediaMetadata.isPlayable == true && it.mediaMetadata.isBrowsable == false })
        assertEquals("book", "b1", AudiobookAutoMediaMapper.bookIdFrom(items[0].mediaId))
        assertEquals("home", AudiobookAutoMediaMapper.accountIdFrom(items[0].mediaId))
        assertEquals("show" to "ep", PodcastAutoMediaMapper.episodeIdsFrom(items[1].mediaId))
        assertEquals("home", PodcastAutoMediaMapper.accountIdFrom(items[1].mediaId))
    }

    @Test
    fun `downloads list only finished copies that have an account`() {
        val items = AudiobookAutoMediaMapper.downloadItems(
            listOf(download("done"), download("queued", status = DownloadStatus.QUEUED), download("failed", status = DownloadStatus.FAILED), download("ownerless", accountId = " ")),
            labels = mapOf("home" to "Home"),
        )
        assertEquals(listOf("audiobooks_book_done|home"), items.map { it.mediaId })
    }

    /** As #173: a removed account's copy still lists, called removed; no login ever shows. */
    @Test
    fun `a removed account's download lists as removed, and no row shows a login`() {
        val named = TestFixtures.makeAccount(id = "home", name = "bob", type = AccountType.Audiobookshelf(host = "http://abs.example", username = "bob"))
        val items = AudiobookAutoMediaMapper.downloadItems(
            listOf(download("b1"), download("b2", accountId = "gone", author = null)),
            labels = com.adagiostream.android.ui.screens.music.storageAccountLabels(listOf(named)),
        )
        assertEquals(listOf("Audiobookshelf · Author", "Removed account"), items.map { it.mediaMetadata.subtitle.toString() })
        items.forEach { assertFalse(it.mediaMetadata.toString(), listOf(it.mediaMetadata.title, it.mediaMetadata.subtitle).any { s -> "bob" in s.toString() || "abs.example" in s.toString() }) }
    }
}
