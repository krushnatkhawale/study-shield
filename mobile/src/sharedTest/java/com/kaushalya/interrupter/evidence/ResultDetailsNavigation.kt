package com.kaushalya.interrupter.evidence

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performSemanticsAction

/**
 * FEAT-1798759301001: leaves the in-place Result Details and returns to the Results list.
 *
 * Result Details is drawn inside the Results screen, so both screens have a "Back" button
 * and the two buttons overlap. A touch click lands on the outer Results button, whose
 * handler does nothing here, and the detail stays open. Invoke the click action on the
 * Back button that belongs to the detail instead. The outer button is a no-op, so trying
 * each Back button is safe; the detail is closed once "Result Details" leaves the tree.
 */
fun closeResultDetails(compose: ComposeTestRule) {
    fun detailOpen(): Boolean =
        compose.onAllNodes(hasText("Result Details")).fetchSemanticsNodes().isNotEmpty()
    val count = compose.onAllNodes(hasContentDescription("Back")).fetchSemanticsNodes().size
    for (index in 0 until count) {
        if (!detailOpen()) break
        compose.onAllNodes(hasContentDescription("Back"))[index]
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }
    compose.waitUntil(15_000) { !detailOpen() }
}
