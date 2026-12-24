package com.adagiostream.android.service.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.audiobookshelf.AbsLibrary
import com.adagiostream.android.service.audiobookshelf.AbsLibraryItem
import com.adagiostream.android.service.download.AudiobookDownloadManager
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.ui.screens.audiobooks.progressBadge
import com.adagiostream.android.ui.screens.music.storageAccountLabel
import com.adagiostream.android.ui.screens.music.storageAccountLabels
import com.adagiostream.android.ui.screens.music.storageSubtitle

/**
 * Pure helper that maps Audiobookshelf domain objects to namespaced Media3
 * [MediaItem]s for the Android Auto audiobook browse tree
 * (beads_adagio-59p.1.7). Mirrors [MusicAutoMediaMapper] for the Navidrome
 * tree: all IDs use an `audiobooks*` prefix so they never collide with the
 * IPTV node IDs or the `music_*` sub-tree, and the object is stateless so it
 * unit-tests on the JVM without the service stack.
 *
 * Browse shape (iOS CarPlayTemplateManager+Audiobooks parity):
 * one root "Audiobooks" node → a library picker level ONLY when more than one
 * book-type library exists → the flat book list (title, author + progress
 * hint, cover). Tapping a book resumes via the shared
 * [AudiobookPlaybackLauncher] path.
 */
object AudiobookAutoMediaMapper {

    // -------------------------------------------------------------------------
    // Media ID constants — all audiobook-tree IDs start with "audiobooks"
    // -------------------------------------------------------------------------

    const val AUDIOBOOKS_ROOT_ID = "audiobooks"
    const val AUDIOBOOK_LIBRARY_PREFIX = "audiobooks_library_"
    const val AUDIOBOOK_BOOK_PREFIX = "audiobooks_book_"

    // -------------------------------------------------------------------------
    // ID routing helpers
    // -------------------------------------------------------------------------

    /** Returns true when [id] belongs to the audiobook browse sub-tree. */
    fun isAudiobookId(id: String): Boolean =
        id == AUDIOBOOKS_ROOT_ID ||
        id.startsWith(AUDIOBOOK_LIBRARY_PREFIX) ||
        id.startsWith(AUDIOBOOK_BOOK_PREFIX)

    /** Extracts the raw library ID from an `audiobooks_library_<id>` media ID. */
    fun libraryIdFrom(mediaId: String): String = mediaId.removePrefix(AUDIOBOOK_LIBRARY_PREFIX)

    /** Extracts the raw library-item ID from an `audiobooks_book_<id>[|<accountId>]` media ID. */
    fun bookIdFrom(mediaId: String): String = mediaId.removePrefix(AUDIOBOOK_BOOK_PREFIX).substringBefore(ACCOUNT_SEPARATOR)

    /** The account a book row was browsed from, or null for a row from before rows carried it. */
    fun accountIdFrom(mediaId: String): String? = mediaId.substringAfter(ACCOUNT_SEPARATOR, "").ifEmpty { null }

    /**
     * The account a tap plays through: the one the row was browsed from, as CarPlay keeps the list's account
     * (beads_adagio-wrmk), also after it was turned off (beads_adagio-9m6w). Null when it is gone. A row without
     * one: the first enabled, as the browse uses.
     */
    fun accountFor(accountId: String?, accounts: List<Account>): Account? =
        accounts.filter { it.type is AccountType.Audiobookshelf }
            .firstOrNull { if (accountId == null) it.isEnabled else it.id == accountId }

    /** Never in an ABS id (nanoid `A-Za-z0-9_-`) or an account id (UUID). */
    internal const val ACCOUNT_SEPARATOR = '|'

    private fun withAccount(id: String, accountId: String?) = accountId?.let { "$id$ACCOUNT_SEPARATOR$it" } ?: id

    // -------------------------------------------------------------------------
    // Root node — the "Audiobooks" entry in the Root browse list
    // -------------------------------------------------------------------------

    /**
     * Returns the "Audiobooks" entry as a browsable MediaItem for the Root
     * list. Only shown when an enabled Audiobookshelf account exists.
     */
    fun audiobooksRootItem(): MediaItem = buildBrowsable(AUDIOBOOKS_ROOT_ID, "Audiobooks", null)

    /**
     * Children of the "Audiobooks" root, given the already-fetched book-type
     * [bookLibraries] (iOS parity, ciu.1/6z5):
     *
     *  - more than one library → one browsable node per library (picker level)
     *  - exactly one library   → straight to that library's flat book list
     *    (no pointless drill-down); [booksFor] returns the cached books for a
     *    library ID, or null when not fetched yet → empty children until the
     *    caller's background fetch lands and fires notifyChildrenChanged
     *  - no book libraries     → empty (Auto shows its empty state)
     */
    fun audiobooksRootChildren(
        bookLibraries: List<AbsLibrary>,
        booksFor: (String) -> List<AbsLibraryItem>?,
        coverArtUri: (String) -> Uri? = { null },
        accountId: String? = null,
    ): List<MediaItem> = when {
        bookLibraries.size > 1 -> bookLibraries.map { library ->
            buildBrowsable("$AUDIOBOOK_LIBRARY_PREFIX${library.id}", library.name, null)
        }
        bookLibraries.size == 1 ->
            bookItems(booksFor(bookLibraries[0].id) ?: emptyList(), accountId, coverArtUri)
        else -> emptyList()
    }

    // -------------------------------------------------------------------------
    // Book rows
    // -------------------------------------------------------------------------

    /**
     * Maps [books] to playable (never browsable) items: title, author +
     * progress-hint subtitle ([bookSubtitle]), and cover art resolved through
     * [coverArtUri] (account-derived tokened URL — never logged).
     */
    fun bookItems(books: List<AbsLibraryItem>, accountId: String? = null, coverArtUri: (String) -> Uri? = { null }): List<MediaItem> =
        books.map { book ->
            val subtitle = bookSubtitle(book)
            MediaItem.Builder()
                .setMediaId(withAccount("$AUDIOBOOK_BOOK_PREFIX${book.id}", accountId))
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(book.media?.metadata?.title ?: "Untitled")
                        .apply { if (subtitle != null) { setArtist(subtitle); setSubtitle(subtitle) } }
                        .apply { coverArtUri(book.id)?.let { setArtworkUri(it) } }
                        .setIsPlayable(true)
                        .setIsBrowsable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
                        .build()
                )
                .build()
        }

    /**
     * Row subtitle: author plus a progress hint ("Finished" / "N% listened"
     * via the shared [progressBadge] rules), joined with " · " — the exact
     * iOS `audiobookRowDetail` shape. Null when neither part exists.
     */
    fun bookSubtitle(item: AbsLibraryItem): String? {
        val author = item.media?.metadata?.displayAuthor?.takeIf { it.isNotEmpty() }
        return listOfNotNull(author, progressBadge(item))
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" · ")
    }

    // -------------------------------------------------------------------------
    // Downloads list (beads_adagio-97s8, parity-3c0)
    // -------------------------------------------------------------------------

    /** The "Downloads" entry in the Root list: shown only when something is downloaded, as Podcasts needs a library. */
    fun downloadsRootItem(): MediaItem = buildBrowsable(DOWNLOADS_ID, "Downloads", null)

    /** The downloads the car lists: finished, with an account. */
    fun carDownloads(rows: List<AudiobookDownloadEntity>) =
        rows.filter { it.status == DownloadStatus.COMPLETED && it.accountId.isNotBlank() }

    /**
     * The car's Downloads list: every finished book and episode on the phone, from the database only, so it works
     * offline from a cold start. Ids are the ones the book and episode taps already play, offline through the
     * coordinator's download fallback, with the row's account. The second line is the storage screen's (#173):
     * [labels] from [storageAccountLabels]. Ownerless rows are left out: no account would find their files.
     * [coverArtUri] gets the account and the book, or an episode's show, whose saved cover it is (7jhi).
     */
    fun downloadItems(
        rows: List<AudiobookDownloadEntity>,
        labels: Map<String, String>?,
        coverArtUri: (accountId: String, itemId: String) -> Uri? = { _, _ -> null },
    ): List<MediaItem> = carDownloads(rows).map { row ->
        val (itemId, episodeId) = AudiobookDownloadManager.parseRecordId(row.id)
        val subtitle = storageSubtitle(row.author.orEmpty(), storageAccountLabel(row.accountId, labels)).ifEmpty { null }
        MediaItem.Builder()
            .setMediaId(
                if (episodeId != null) PodcastAutoMediaMapper.episodeMediaId(itemId, episodeId, row.accountId)
                else withAccount("$AUDIOBOOK_BOOK_PREFIX$itemId", row.accountId),
            )
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(row.title)
                    .apply { if (subtitle != null) { setArtist(subtitle); setSubtitle(subtitle) } }
                    .apply { coverArtUri(row.accountId, itemId)?.let { setArtworkUri(it) } }
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setMediaType(if (episodeId != null) MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE else MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
                    .build()
            )
            .build()
    }

    // -------------------------------------------------------------------------
    // Private builders
    // -------------------------------------------------------------------------

    private fun buildBrowsable(id: String, title: String, subtitle: String?): MediaItem =
        MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .apply { if (subtitle != null) setSubtitle(subtitle) }
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS)
                    .build()
            )
            .build()
}
