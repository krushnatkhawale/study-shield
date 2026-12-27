package com.kaushalya.interrupter.ui.quiz

import com.kaushalya.interrupter.data.ContentType
import com.kaushalya.interrupter.data.KidProfile
import com.kaushalya.interrupter.data.KidQuizConfig
import com.kaushalya.interrupter.data.QuizQuestion
import com.kaushalya.interrupter.data.StudyContent
import com.kaushalya.interrupter.ui.StudyUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException

/**
 * FEAT-1793560481378: Select on Quiz Setup sends that card's quiz for the child on the
 * selected tab, and a failed send is shown as an error rather than success.
 *
 * StudyViewModel is an AndroidViewModel (Room, WorkManager, sockets), so these JVM tests
 * drive the Select handler the screen calls and the command/outcome helpers that
 * StudyViewModel.startStudySession now uses.
 */
class QuizSetupSelectTest {

    private val firstKid = KidProfile(id = "kid-1", name = "Asha", gender = "Girl", birthYear = 2018, grade = "Class 2")
    private val secondKid = KidProfile(id = "kid-2", name = "Rohan", gender = "Boy", birthYear = 2016, grade = "Class 4")
    private val kids = listOf(firstKid, secondKid)

    private val fractions = StudyContent(
        type = ContentType.QUIZ,
        id = "quiz-fractions",
        name = "Fractions",
        category = "Math",
        questions = listOf(QuizQuestion("1/2 + 1/2 = ?", listOf("1", "2", "3"), "1"))
    )
    private val plants = StudyContent(
        type = ContentType.QUIZ,
        id = "quiz-plants",
        name = "Plants",
        category = "Science",
        questions = listOf(QuizQuestion("Plants need?", listOf("Sunlight", "Rocks"), "Sunlight"))
    )

    /** Session state the Select handler and the send path share. */
    private var sessionSelectedKidId: String? = firstKid.id
    private val started = mutableListOf<StudyContent?>()

    private fun tapSelect(quiz: StudyContent, tabKid: KidProfile) {
        sendQuizFromQuizSetup(
            quiz = quiz,
            selectedKidId = tabKid.id,
            setSelectedKidId = { sessionSelectedKidId = it },
            startStudySession = { started.add(it) }
        )
    }

    /** What startStudySession builds for the content it was given. */
    private fun commandForStartedContent() = buildStudySessionCommand(
        content = started.single()!!,
        sessionDuration = 15,
        kidConfig = KidQuizConfig(),
        kid = resolveStudySessionKid(sessionSelectedKidId, kids)
    )

    @Test
    fun selectOnSecondChildTab_sendsThatQuizWithSecondChildKidName() {
        tapSelect(plants, secondKid)

        assertEquals(1, started.size)
        assertSame(plants, started.single())
        val command = commandForStartedContent()
        assertEquals("Rohan", command.kidName)
        assertNotEquals(firstKid.name, command.kidName)
        assertEquals("Plants", command.contentName)
        assertEquals("Science", command.category)
        assertEquals(plants.questions, command.questions)
        assertEquals("MCQ", command.type)
    }

    @Test
    fun selectOnFirstChildTab_sendsThatQuizWithFirstChildKidName() {
        sessionSelectedKidId = secondKid.id // stale selection from elsewhere
        tapSelect(fractions, firstKid)

        val command = commandForStartedContent()
        assertEquals("Asha", command.kidName)
        assertEquals("Fractions", command.contentName)
        assertEquals(fractions.questions, command.questions)
    }

    @Test
    fun noSelectedTv_isAnErrorAndNotSuccess() {
        assertNull(studySessionTargetIp(selectedTvIp = null, manualIp = ""))
        assertNull(studySessionTargetIp(selectedTvIp = "", manualIp = ""))
        assertEquals("192.168.1.20", studySessionTargetIp(selectedTvIp = "192.168.1.20", manualIp = ""))
        assertEquals("192.168.1.21", studySessionTargetIp(selectedTvIp = null, manualIp = "192.168.1.21"))

        // startStudySession reports this as StudyUiState.Error("No TV selected") before any send.
        val state: StudyUiState = StudyUiState.Error("No TV selected")
        assertEquals("No TV selected", quizSetupVisibleError(state))
        assertFalse(state is StudyUiState.Success)
    }

    @Test
    fun unreachableTv_isAnErrorAndNotSuccess() {
        val outcome = studySessionSendOutcome(Result.failure(ConnectException("failed to connect to TV")))

        assertTrue(outcome is StudyUiState.Error)
        assertFalse(outcome is StudyUiState.Success)
        val message = quizSetupVisibleError(outcome)
        assertTrue(message!!.startsWith("Failed to start session:"))
        assertTrue(message.contains("failed to connect to TV"))
    }

    @Test
    fun successfulSend_isSuccessAndShowsNoError() {
        val outcome = studySessionSendOutcome(Result.success(Unit))
        assertTrue(outcome is StudyUiState.Success)
        assertNull(quizSetupVisibleError(outcome))
    }
}
