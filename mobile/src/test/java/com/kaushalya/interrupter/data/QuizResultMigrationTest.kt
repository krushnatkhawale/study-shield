package com.kaushalya.interrupter.data

import com.kaushalya.interrupter.evidence.QuizResultMigrationScenario
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** FEAT-1798759301001: Room 15 to 16 keeps stored results. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QuizResultMigrationTest {
    @Test
    fun upgradeFrom15To16KeepsExistingResultsAndOtherTables() {
        QuizResultMigrationScenario.run()
    }

    @Test
    fun missingMigrationWouldLoseResultsAndIsDetected() {
        QuizResultMigrationScenario.unregisteredMigrationLosesResults()
    }
}
