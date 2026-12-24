package com.adagiostream.android.ui.components

import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.adagiostream.android.service.player.TimeShiftStatus
import com.adagiostream.android.service.player.TimeShiftStatus.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

/**
 * beads_adagio-9ml9: the status speaks the amount in 5 s steps, as on iOS, and a step is never re-read on
 * its own. TalkBack speaks a content change of a focused node only for the content-description, text or
 * state-description subtypes (google/talkback EventTypeWindowContentChangedFeedbackRule); a plain text
 * change in Compose goes out as UNDEFINED, which it doesn't speak but which refreshes its copy of the node.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // Compose finds the uncovered nodes with Region
class TimeShiftSemanticsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val status = mutableStateOf(TimeShiftStatus(Mode.Paused, 2_000))
    private val sent = mutableListOf<AccessibilityEvent>()
    private lateinit var root: View

    @Before
    fun screenReaderOn() {
        shadowOf(compose.activity.getSystemService(AccessibilityManager::class.java)).setEnabled(true)
        compose.setContent { Text(status.value.text, Modifier.testTag("status").timeShiftSemantics(status.value)) }
        // Compose's root view sends its events through its parent.
        val host = compose.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        root = host.getChildAt(0)
        (root as RootForTest).forceAccessibilityForTesting(true)
        host.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onRequestSendAccessibilityEvent(host: ViewGroup, child: View, event: AccessibilityEvent): Boolean {
                sent += AccessibilityEvent(event)
                return super.onRequestSendAccessibilityEvent(host, child, event)
            }
        }
    }

    private fun showAt(mode: Mode, ms: Long): String? {
        status.value = TimeShiftStatus(mode, ms)
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        val config = compose.onNodeWithTag("status").fetchSemanticsNode().config
        assertNull("no description to re-read", config.getOrNull(SemanticsProperties.ContentDescription))
        return config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
    }

    @Test
    fun `reads the amount in 5 s steps, plain Paused before the first, for each held mode`() {
        for (mode in listOf(Mode.Paused, Mode.Interrupted)) {
            for (ms in 2_000L..4_000L step 1_000) assertEquals("$mode at $ms ms", "Paused", showAt(mode, ms))
            for (ms in 5_000L..9_000L step 1_000) assertEquals("$mode at $ms ms", "$mode, 5 seconds saved", showAt(mode, ms))
            assertEquals("$mode, 10 seconds saved", showAt(mode, 10_000))
            assertEquals("$mode, 1 minute 5 seconds saved", showAt(mode, 69_000))
        }
        assertEquals("1 minute 20 seconds behind live", showAt(Mode.Behind, 80_000))
    }

    @Test
    fun `a 5 s step updates silently - no event TalkBack would speak for a focused node`() {
        showAt(Mode.Paused, 2_000)
        sent.clear()
        for (ms in 3_000L..30_000L step 1_000) showAt(Mode.Paused, ms)

        val changes = sent.filter { it.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED }
        assertTrue("Compose sent no change events at all: the test isn't seeing them", changes.isNotEmpty())
        val spoken = AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION or
            AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT or AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION
        assertEquals(emptyList<Int>(), changes.map { it.contentChangeTypes }.filter { it and spoken != 0 })
        // What TalkBack gets when it reads the node again: the current step.
        val id = compose.onNodeWithTag("status").fetchSemanticsNode().id
        assertEquals("Paused, 30 seconds saved", root.accessibilityNodeProvider.createAccessibilityNodeInfo(id)?.text?.toString())
    }
}
