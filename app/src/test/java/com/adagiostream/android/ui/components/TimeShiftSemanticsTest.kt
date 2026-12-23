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
    fun `semantics hold inside a 30 s step and change at the next`() {
        val status = mutableStateOf(TimeShiftStatus(Mode.Paused, 30_000))
        compose.setContent { Box(Modifier.testTag("status").timeShiftSemantics(status.value)) }
        fun description() = compose.onNodeWithTag("status").fetchSemanticsNode().config[SemanticsProperties.ContentDescription]

        val first = description()
        assertEquals(listOf("Paused, 30 seconds saved"), first)
        for (ms in 31_000L..59_000L step 1_000) {
            status.value = TimeShiftStatus(Mode.Paused, ms)
            assertEquals("at $ms ms", first, description())
        }
        status.value = TimeShiftStatus(Mode.Paused, 60_000)
        assertEquals(listOf("Paused, 1 minute saved"), description())
    }
}
