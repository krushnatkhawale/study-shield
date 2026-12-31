package com.kaushalya.interrupter.evidence

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MobileQuizFlowEvidenceTest {
    private val compose = createComposeRule()
    private val success = ScreenEvidenceRule("mobile", QuizFlowFixtures.FLOW)
    private val failure = ScreenEvidenceRule("mobile", QuizFlowFixtures.UNREACHABLE_FLOW)

    // Evidence rules finish before the Compose activity is closed.
    @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(success).around(failure)

    @Test
    fun parentSendsQuizAndReceivesResultForSameChild() {
        SystemUiReadiness.awaitReady()
        val scenario = MobileQuizScenario(compose)
        try {
            scenario.start()
            compose.setContent { scenario.Content() }
            scenario.selectChildAndQuiz(success::capture)
            scenario.assertSent()
            SystemUiReadiness.awaitReady()
            success.message("command", scenario.receivedCommand!!)
            success.capture("quiz-sent")

            val result = if (LiveQuizBridge.enabled()) {
                LiveQuizBridge.send("command", scenario.receivedCommand!!)
                LiveQuizBridge.receive("result")
            } else {
                QuizFlowFixtures.transferredOrFixture("screenEvidenceResult", "result.json")
            }
            scenario.returnResult(result)
            success.message("result", result)
            success.capture("result-received")

            // FEAT-1798759301001: the same child's Result Details.
            scenario.openResultDetailsForSameChild(LiveQuizBridge.enabled())
            SystemUiReadiness.awaitReady()
            success.capture("result-detail-perfect")
        } finally {
            scenario.close()
        }
    }

    @Test
    fun unreachableTvShowsErrorAndSavesNoResult() {
        SystemUiReadiness.awaitReady()
        val scenario = MobileQuizScenario(compose)
        try {
            scenario.start(unreachable = true)
            compose.setContent { scenario.Content() }
            scenario.selectChildAndQuiz(failure::capture)
            scenario.assertUnreachable()
            failure.capture("unreachable-error")
        } finally {
            scenario.close()
        }
    }
}
