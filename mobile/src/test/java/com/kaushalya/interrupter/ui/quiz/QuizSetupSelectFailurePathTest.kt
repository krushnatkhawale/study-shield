
package com.kaushalya.interrupter.ui.quiz

import com.kaushalya.interrupter.data.ContentType
import com.kaushalya.interrupter.data.KidProfile
import com.kaushalya.interrupter.data.KidQuizConfig
import com.kaushalya.interrupter.data.StudyContent
import com.kaushalya.interrupter.ui.StudyUiState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException

/**
 * FEAT-1793560481378: failure path of Select on Quiz Setup.
 *
 * These tests call [runStudySessionSend], the decision that
 * StudyViewModel.startStudySession runs, with a fake sender that records every send.
 * The error state comes from that decision, not from an object built by the test.
 */
class QuizSetupSelectFailurePathTest {

    private val secondKid = KidProfile(id = "kid-2", name = "Rohan", gender = "Boy", birthYear = 2016, grade = "Class 4")
    private val plants = StudyContent(type = ContentType.QUIZ, id = "quiz-plants", name = "Plants", category = "Science")

    /** Records each send the decision makes, and what reached the TV. */
    private class FakeSender(private val reachable: Boolean) {
        val attempts = mutableListOf<Pair<String, StudyContent>>()
        val delivered = mutableListOf<StudyContent>()

        /** Stands in for the ViewModel's send: builds the command and maps the socket result. */
        suspend fun send(ip: String, content: StudyContent): StudyUiState {
            attempts.add(ip to content)
            buildStudySessionCommand(content, 15, KidQuizConfig(), null)
            val result: Result<Unit> =
                if (reachable) Result.success(Unit)
                else Result.failure(ConnectException("failed to connect to TV"))
            if (result.isSuccess) delivered.add(content)
            return studySessionSendOutcome(result)
        }
    }

    /** Quiz Setup Select: sets the tab's child, then starts the session with that quiz. */
    private fun selectOnQuizSetup(
        selectedTvIp: String?,
        manualIp: String,
        sender: FakeSender
    ): StudyUiState = runBlocking {
        var state: StudyUiState = StudyUiState.Idle
        var selectedKidId: String? = null
        var startedQuiz: StudyContent? = null
        var startCalled = false
        sendQuizFromQuizSetup(
            quiz = plants,
            selectedKidId = secondKid.id,
            setSelectedKidId = { selectedKidId = it },
            startStudySession = { quiz ->
                startCalled = true
                startedQuiz = quiz
            }
        )
        assertTrue(startCalled)
        // startStudySession runs this decision with the quiz Select passed.
        state = runStudySessionSend(selectedTvIp, manualIp, startedQuiz) { ip, content -> sender.send(ip, content) }
        assertEquals(secondKid.id, selectedKidId)
        state
    }

    @Test
    fun noSelectedTv_productionPathShowsErrorAndSenderIsNotCalled() {
        val sender = FakeSender(reachable = true)

        val state = selectOnQuizSetup(selectedTvIp = null, manualIp = "", sender = sender)

        assertTrue(state is StudyUiState.Error)
        assertEquals("No TV selected", (state as StudyUiState.Error).message)
        assertFalse(state is StudyUiState.Success)
        // What Quiz Setup shows the parent.
        assertEquals("No TV selected", quizSetupVisibleError(state))
        // No command was sent.
        assertTrue(sender.attempts.isEmpty())
        assertTrue(sender.delivered.isEmpty())
    }

    @Test
    fun unreachableTv_productionPathShowsErrorAndNoCommandIsDelivered() {
        val sender = FakeSender(reachable = false)

        val state = selectOnQuizSetup(selectedTvIp = "192.168.1.20", manualIp = "", sender = sender)

        assertTrue(state is StudyUiState.Error)
        val message = (state as StudyUiState.Error).message
        assertTrue(message.startsWith("Failed to start session:"))
        assertTrue(message.contains("failed to connect to TV"))
        assertFalse(state is StudyUiState.Success)
        assertEquals(message, quizSetupVisibleError(state))
        // The send was tried once against the selected TV, but nothing reached it.
        assertEquals(1, sender.attempts.size)
        assertEquals("192.168.1.20", sender.attempts.single().first)
        assertTrue(sender.delivered.isEmpty())
    }

    @Test
    fun reachableTv_productionPathSendsTheQuizAndReportsSuccess() {
        val sender = FakeSender(reachable = true)

        val state = selectOnQuizSetup(selectedTvIp = "192.168.1.20", manualIp = "", sender = sender)

        assertTrue(state is StudyUiState.Success)
        assertNull(quizSetupVisibleError(state))
        assertEquals(listOf(plants), sender.delivered)
    }
}
