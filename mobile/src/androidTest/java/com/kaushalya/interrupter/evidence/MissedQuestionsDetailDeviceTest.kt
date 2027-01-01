package com.kaushalya.interrupter.evidence

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** FEAT-1798759301001: instrumented Result Details checks opened from the results list. */
@RunWith(AndroidJUnit4::class)
class MissedQuestionsDetailDeviceTest {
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
