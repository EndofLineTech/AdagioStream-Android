package com.adagiostream.android.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.adagiostream.android.service.player.TimeShiftStatus
import com.adagiostream.android.service.player.TimeShiftStatus.Mode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** beads_adagio-lp6: a growing buffer doesn't change the status's semantics inside a 30 s step. */
@RunWith(RobolectricTestRunner::class)
class TimeShiftSemanticsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `semantics hold inside a 30 s step and change at the next, for each held mode`() {
        val status = mutableStateOf(TimeShiftStatus(Mode.Paused, 2_000))
        compose.setContent { Box(Modifier.testTag("status").timeShiftSemantics(status.value)) }
        fun descriptionAt(mode: Mode, ms: Long): List<String> {
            status.value = TimeShiftStatus(mode, ms)
            return compose.onNodeWithTag("status").fetchSemanticsNode().config[SemanticsProperties.ContentDescription]
        }

        for (mode in listOf(Mode.Paused, Mode.Interrupted)) {
            // Before the first step: the mode's own word, never zero, never the other mode.
            for (ms in 2_000L..29_000L step 1_000) assertEquals("$mode at $ms ms", listOf("$mode"), descriptionAt(mode, ms))
            assertEquals(listOf("$mode, 30 seconds saved"), descriptionAt(mode, 30_000))
            for (ms in 31_000L..59_000L step 1_000) {
                assertEquals("$mode at $ms ms", listOf("$mode, 30 seconds saved"), descriptionAt(mode, ms))
            }
            assertEquals(listOf("$mode, 1 minute saved"), descriptionAt(mode, 60_000))
        }
    }
}
