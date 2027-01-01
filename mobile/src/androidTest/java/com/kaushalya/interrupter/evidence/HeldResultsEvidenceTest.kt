package com.kaushalya.interrupter.evidence

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kaushalya.interrupter.data.MissedQuestionsStorage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

/** FEAT-1798759301002: the recovered held result for the same child, on the device. */
@RunWith(AndroidJUnit4::class)
class HeldResultsEvidenceTest {
    private val compose = createComposeRule()
    private val evidence = ScreenEvidenceRule("mobile", "held-results-mobile")

    @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(evidence)

    @Test
    fun recoveredHeldResultIsShownOnceForTheSameChild() {
        SystemUiReadiness.awaitReady()
        val scenario = HeldResultsMobileScenario(compose)
        try {
            scenario.start()
            scenario.sendQuizAndStopListening()
            assertTrue(scenario.savedResults().isEmpty())

            val port = scenario.reopenAndCollect()
            val held = QuizFlowFixtures.read("result-missed.json")
            scenario.deliverHeld(port, held)
            scenario.waitForResults(1)
            scenario.deliverHeld(port, held)
            Thread.sleep(1_000)
            val saved = scenario.savedResults().single()
            assertEquals(QuizFlowFixtures.KID, saved.childName)
            assertEquals(listOf(1, 3), MissedQuestionsStorage.decodeStored(saved.missedQuestionsJson)!!.map { it.questionNumber })

            compose.setContent { scenario.ResultsContent() }
            scenario.waitForText("1 out of 3")
            scenario.assertShown(QuizFlowFixtures.KID)
            SystemUiReadiness.awaitReady()
            evidence.capture("held-result-recovered")

            scenario.openResult("1 out of 3")
            scenario.assertShown("Which planet is known as the Red Planet?")
            SystemUiReadiness.awaitReady()
            evidence.capture("held-result-detail")
        } finally {
            scenario.close()
        }
    }
}
