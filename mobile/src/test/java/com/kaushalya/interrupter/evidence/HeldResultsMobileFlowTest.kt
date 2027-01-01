package com.kaushalya.interrupter.evidence

import androidx.compose.ui.test.junit4.createComposeRule
import com.kaushalya.interrupter.data.MissedQuestionsStorage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** FEAT-1798759301002: Robolectric replay of the mobile held-result screen-evidence flow. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class HeldResultsMobileFlowTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun heldResultArrivesAfterReopeningAndIsShownOnceForTheSameChild() {
        val scenario = HeldResultsMobileScenario(compose)
        try {
            scenario.start()
            scenario.sendQuizAndStopListening()
            assertTrue(scenario.savedResults().isEmpty())

            val port = scenario.reopenAndCollect()
            val held = QuizFlowFixtures.read("result-missed.json")
            scenario.deliverHeld(port, held)
            scenario.waitForResults(1)
            // The TV could not clear the result and delivers it again.
            scenario.deliverHeld(port, held)
            Thread.sleep(1_000)
            val saved = scenario.savedResults().single()
            assertEquals(QuizFlowFixtures.KID, saved.childName)
            assertEquals(listOf(1, 3), MissedQuestionsStorage.decodeStored(saved.missedQuestionsJson)!!.map { it.questionNumber })

            compose.setContent { scenario.ResultsContent() }
            scenario.waitForText("1 out of 3")
            scenario.openResult("1 out of 3")
            scenario.assertShown(QuizFlowFixtures.KID)
            scenario.assertShown("Which planet is known as the Red Planet?")
        } finally {
            scenario.close()
        }
    }
}
