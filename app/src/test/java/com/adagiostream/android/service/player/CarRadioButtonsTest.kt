package com.adagiostream.android.service.player

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** parity-8ce (beads_adagio-a3ev), as CarPlay updateNowPlayingButtons: the heart only when a song is known. */
@RunWith(RobolectricTestRunner::class)
class CarRadioButtonsTest {
    private fun names(isLoved: Boolean?, shifted: Boolean = false) =
        AudioPlaybackService.radioButtons(isFavorite = false, isLoved = isLoved, isTimeShifted = shifted).map { it.displayName.toString() }

    @Test
    fun `no song known, no heart`() {
        assertEquals(listOf("Favorite"), names(isLoved = null))
        assertEquals(listOf(JUMP_TO_LIVE, "Favorite"), names(isLoved = null, shifted = true))
    }

    @Test
    fun `a song known, the heart`() {
        assertEquals(listOf("Favorite", "Love Track"), names(isLoved = false))
        assertEquals(listOf("Favorite", "Love Track"), names(isLoved = true))
    }
}
