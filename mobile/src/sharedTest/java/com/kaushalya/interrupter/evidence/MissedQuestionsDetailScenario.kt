package com.kaushalya.interrupter.evidence

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.kaushalya.interrupter.data.AppDatabase
import com.kaushalya.interrupter.data.KidProfile
import com.kaushalya.interrupter.data.MissedQuestion
import com.kaushalya.interrupter.data.MissedQuestionsStorage
import com.kaushalya.interrupter.data.QuizResult
import com.kaushalya.interrupter.data.SessionManager
import com.kaushalya.interrupter.ui.KidProfileViewModel
import com.kaushalya.interrupter.ui.SessionResultScreen
import com.kaushalya.interrupter.ui.SessionResultViewModel
import com.kaushalya.interrupter.ui.theme.InterrupterTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*

/** FEAT-1798759301001: opens Result Details from the results list and checks the missed-question section. */
class MissedQuestionsDetailScenario(private val compose: ComposeContentTestRule) {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = AppDatabase.getDatabase(app)
    private val store = ViewModelStore()
    private var oldKids: List<KidProfile> = emptyList()
    private var oldResults: List<QuizResult> = emptyList()
    private var started = false

    val rohan = QuizFlowFixtures.KID
    val longHindi = "सूरज किस दिशा से उगता है और चाँद रात में क्यों चमकता है? ".repeat(4).trim()

    private fun json(entries: List<MissedQuestion>) = MissedQuestionsStorage.encodeForStorage(entries)

    val missed = QuizResult(id = "d-missed", childName = rohan, score = 1, totalQuestions = 3, timeSpentSeconds = 0,
        contentName = "Missed Quiz", completedAt = 5_000L,
        missedQuestionsJson = json(listOf(
            MissedQuestion(1, "Which planet is known as the Red Planet?", "Venus", "Mars"),
            MissedQuestion(3, "सूरज किस दिशा से उगता है?", "पश्चिम", "पूर्व")
        )))
    val perfect = QuizResult(id = "d-perfect", childName = rohan, score = 2, totalQuestions = 2, timeSpentSeconds = 0,
        contentName = "Perfect Quiz", completedAt = 4_000L, missedQuestionsJson = "[]")
    val legacy = QuizResult(id = "d-legacy", childName = rohan, score = 1, totalQuestions = 2, timeSpentSeconds = 0,
        contentName = "Legacy Quiz", completedAt = 3_000L)
    val partial = QuizResult(id = "d-partial", childName = rohan, score = 0, totalQuestions = 4, timeSpentSeconds = 0,
        contentName = "Partial Quiz", completedAt = 2_000L,
        missedQuestionsJson = json(listOf(MissedQuestion(2, "Partial question", "x", "y"))))
    val hindi = QuizResult(id = "d-hindi", childName = rohan, score = 0, totalQuestions = 1, timeSpentSeconds = 0,
        contentName = "Hindi Quiz", completedAt = 1_000L,
        missedQuestionsJson = json(listOf(MissedQuestion(1, longHindi, "पश्चिम दिशा में", "पूर्व दिशा में"))))
    val unreadable = QuizResult(id = "d-bad", childName = rohan, score = 0, totalQuestions = 1, timeSpentSeconds = 0,
        contentName = "Unreadable Quiz", completedAt = 500L, missedQuestionsJson = "{broken")

    fun start() {
        runBlocking {
            oldKids = db.kidProfileDao().getAllKidsOnce()
            oldResults = db.quizResultDao().getAllResults().first()
            db.kidProfileDao().deleteAll()
            db.quizResultDao().deleteAll()
            db.kidProfileDao().insertKid(KidProfile(id = "d-kid", name = rohan, gender = "Boy", birthYear = 2016, grade = "Class 4"))
            listOf(missed, perfect, legacy, partial, hindi, unreadable).forEach { db.quizResultDao().insertResult(it) }
        }
        started = true
        val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(app)
        val provider = ViewModelProvider(store, factory)
        val resultVm = provider[SessionResultViewModel::class.java]
        val kidVm = provider[KidProfileViewModel::class.java]
        compose.setContent {
            InterrupterTheme(dynamicColor = false) {
                SessionResultScreen(
                    viewModel = resultVm,
                    kidViewModel = kidVm,
                    sessionManager = SessionManager(app),
                    onBack = {}
                )
            }
        }
    }

    fun waitFor(text: String) {
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    fun open(contentName: String) {
        waitFor(contentName)
        compose.onNodeWithText(contentName, substring = true).performScrollTo().performClick()
        waitFor("Result Details")
    }

    fun back() {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .runOnMainSync { store.let { } }
        closeResultDetails(compose)
        // Confirm the list is back, not only that the detail title is gone.
        waitFor("out of")
    }

    fun assertDisplayed(text: String) {
        compose.onAllNodes(hasText(text, substring = true))[0].performScrollTo().assertIsDisplayed()
    }

    fun assertAbsent(text: String) {
        compose.onNodeWithText(text, substring = true).assertDoesNotExist()
    }

    fun checkMissedList() {
        open("Missed Quiz")
        assertDisplayed(rohan)
        assertDisplayed("1 / 3")
        assertDisplayed("Questions to practise.")
        assertDisplayed("$rohan missed 2 questions.")
        assertDisplayed("Question 1")
        assertDisplayed("Which planet is known as the Red Planet?")
        assertDisplayed("$rohan's answer: Venus")
        assertDisplayed("Correct answer: Mars")
        assertDisplayed("Question 3")
        assertDisplayed("सूरज किस दिशा से उगता है?")
        assertDisplayed("$rohan's answer: पश्चिम")
        assertDisplayed("Correct answer: पूर्व")
        assertAbsent("Showing")
        assertAbsent("aren't available")
        back()
    }

    fun checkPerfect() {
        open("Perfect Quiz")
        assertDisplayed("Nothing was missed. $rohan answered every question correctly.")
        assertAbsent("Questions to practise.")
        back()
    }

    fun checkLegacyUnavailable() {
        open("Legacy Quiz")
        assertDisplayed("Details of missed questions aren't available for this result.")
        back()
    }

    fun checkPartial() {
        open("Partial Quiz")
        assertDisplayed("$rohan missed 4 questions.")
        assertDisplayed("Showing 1 of 4 missed questions.")
        back()
    }

    fun checkLongHindi() {
        open("Hindi Quiz")
        assertDisplayed("$rohan missed 1 question.")
        assertDisplayed(longHindi)
        assertDisplayed("$rohan's answer: पश्चिम दिशा में")
        back()
    }

    fun checkUnreadableDoesNotCrash() {
        open("Unreadable Quiz")
        assertDisplayed("Details of missed questions aren't available for this result.")
        assertDisplayed("0 / 1")
        back()
    }

    fun close() {
        try {
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
        } finally {
            if (started) runBlocking {
                db.kidProfileDao().deleteAll()
                oldKids.forEach { db.kidProfileDao().insertKid(it) }
                db.quizResultDao().deleteAll()
                oldResults.forEach { db.quizResultDao().insertResult(it) }
            }
        }
    }
}
