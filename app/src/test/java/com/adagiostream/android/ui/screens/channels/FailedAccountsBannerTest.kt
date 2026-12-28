package com.adagiostream.android.ui.screens.channels

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** parity-2mr: the banner lists each failed account as "<name>: <error>", and Retry reloads. */
@RunWith(RobolectricTestRunner::class)
class FailedAccountsBannerTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `lists every failed account and Retry calls back`() {
        var retries = 0
        val errors = listOf("Home: Server error (HTTP 503)", "Work: Network error: The request timed out.")
        compose.setContent { FailedAccountsBanner(errors, onRetry = { retries++ }) }
        compose.onNodeWithText(errors.joinToString("\n")).assertExists()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, retries)
    }
}
