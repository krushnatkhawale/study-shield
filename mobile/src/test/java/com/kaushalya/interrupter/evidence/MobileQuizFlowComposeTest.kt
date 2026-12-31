package com.kaushalya.interrupter.evidence

import androidx.compose.ui.test.junit4.createComposeRule
import com.kaushalya.interrupter.data.InterruptionCommand
import com.kaushalya.interrupter.data.QuizResultMessage
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class MobileQuizFlowComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun parentSelectsChildSendsQuizAndSeesThatChildsResult() {
        val scenario = MobileQuizScenario(compose)
        try {
            scenario.start()
            compose.setContent { scenario.Content() }
            scenario.selectChildAndQuiz()
            scenario.assertSent()
            scenario.returnResult(QuizFlowFixtures.read("result.json"))
        } finally {
            scenario.close()
        }
    }

    @Test
    fun unreachableTvDisplaysError() {
        val scenario = MobileQuizScenario(compose)
        try {
            scenario.start(unreachable = true)
            compose.setContent { scenario.Content() }
            scenario.selectChildAndQuiz()
            scenario.assertUnreachable()
        } finally {
            scenario.close()
        }
    }
}
