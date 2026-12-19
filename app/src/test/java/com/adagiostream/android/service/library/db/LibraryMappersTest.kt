package com.adagiostream.android.service.library.db

import com.adagiostream.android.service.navidrome.Album
import com.adagiostream.android.service.navidrome.Artist
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline cache must keep the server-side star (beads_adagio-4ik). */
class LibraryMappersTest {
    @Test
    fun `artist starred survives the Room round trip`() {
        val artist = Artist(id = "ar1", name = "Radiohead", updatedAt = 1, starred = true)
        assertTrue(artist.toEntity().starred)
        assertTrue(artist.toEntity().toRecord().starred)
    }

    @Test
    fun `album starred survives the Room round trip`() {
        val album = Album(id = "al1", artistId = "ar1", title = "OK Computer", updatedAt = 1, starred = true)
        assertTrue(album.toEntity().starred)
        assertTrue(album.toEntity().toRecord().starred)
    }
}
