package com.kaushalya.interrupter.ui

import androidx.compose.ui.test.junit4.createComposeRule
import com.kaushalya.interrupter.evidence.MissedQuestionsDetailScenario
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** FEAT-1798759301001: Result Details shows missed questions in plain words. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class MissedQuestionsDetailTest {
    @get:Rule val compose = createComposeRule()

    private fun run(block: MissedQuestionsDetailScenario.() -> Unit) {
        val scenario = MissedQuestionsDetailScenario(compose)
        try {
            scenario.start()
            scenario.block()
        } finally {
            scenario.close()
        }
    }

    @Test fun missedListOpenedFromResultsList() = run { checkMissedList() }
    @Test fun perfectScoreSaysNothingWasMissed() = run { checkPerfect() }
    @Test fun legacyResultSaysDetailsUnavailable() = run { checkLegacyUnavailable() }
    @Test fun partialListSaysHowManyAreShown() = run { checkPartial() }
    @Test fun longHindiTextIsShown() = run { checkLongHindi() }
    @Test fun unreadableStoredJsonDoesNotCrash() = run { checkUnreadableDoesNotCrash() }
}
