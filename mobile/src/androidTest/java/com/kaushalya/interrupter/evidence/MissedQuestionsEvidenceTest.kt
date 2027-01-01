package com.kaushalya.interrupter.evidence

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kaushalya.interrupter.data.MissedQuestionsStorage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

/** FEAT-1798759301001: Result Details with missed questions, and the 15 to 16 upgrade. */
@RunWith(AndroidJUnit4::class)
class MissedQuestionsEvidenceTest {
    private val compose = createComposeRule()
    private val evidence = ScreenEvidenceRule("mobile", "missed-questions-mobile")

    @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(evidence)

    @Test
    fun resultDetailsShowsMissedQuestionsAndUnavailableLegacyResult() {
        SystemUiReadiness.awaitReady()
        val scenario = MissedQuestionsEvidenceScenario(compose)
        try {
            scenario.start()
            scenario.deliver(QuizFlowFixtures.read("result-missed.json"), 1)
            val saved = scenario.savedResults().single()
            assertEquals(QuizFlowFixtures.KID, saved.childName)
            assertEquals(listOf(1, 3), MissedQuestionsStorage.decodeStored(saved.missedQuestionsJson)!!.map { it.questionNumber })

            scenario.deliver(QuizFlowFixtures.read("result.json"), 2)
            val legacy = scenario.savedResults().single { it.totalQuestions == 2 }
            assertNull(legacy.missedQuestionsJson)

            compose.setContent { scenario.ResultsContent() }
            scenario.openResult("1 out of 3")
            scenario.assertShown(QuizFlowFixtures.KID)
            scenario.assertShown("Questions to practise.")
            scenario.assertShown(QuizFlowFixtures.KID + " missed 2 questions.")
            scenario.assertShown("Which planet is known as the Red Planet?")
            scenario.assertShown(QuizFlowFixtures.KID + "'s answer: Venus")
            scenario.assertShown("Correct answer: Mars")
            scenario.assertShown("सूरज किस दिशा से उगता है?")
            scenario.assertShown(QuizFlowFixtures.KID + "'s answer: पश्चिम")
            scenario.assertShown("Correct answer: पूर्व")
            SystemUiReadiness.awaitReady()
            evidence.capture("result-detail-missed")

            scenario.backToList()
            scenario.openResult("2 out of 2")
            scenario.assertShown("Details of missed questions aren't available for this result.")
            scenario.assertNotShown("Questions to practise.")
            SystemUiReadiness.awaitReady()
            evidence.capture("result-detail-unavailable")
        } finally {
            scenario.close()
        }
    }

    @Test
    fun upgradeFromVersion15KeepsStoredResults() {
        QuizResultMigrationScenario.run()
    }
}
