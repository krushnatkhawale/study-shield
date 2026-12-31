package com.kaushalya.interrupter.evidence

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.kaushalya.interrupter.MainContent
import com.kaushalya.interrupter.MissedQuestion
import com.kaushalya.interrupter.QuizQuestion
import com.kaushalya.interrupter.QuizResultMessage
import com.kaushalya.interrupter.ui.theme.InterrupterTheme
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** FEAT-1798759301001: QuizSession sends exactly the missed questions, and the TV never shows them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-land-television")
class TvMissedQuestionsQuizTest {
    @get:Rule val compose = createComposeRule()
    private val json = Json { ignoreUnknownKeys = true }

    private class Quiz(
        val type: String,
        val questions: List<QuizQuestion>,
        val kidName: String,
        val port: Int
    )

    private var quiz by mutableStateOf<Quiz?>(null)
    private val servers = mutableListOf<ServerSocket>()

    private fun callback(): Pair<ServerSocket, CompletableFuture<String>> {
        val server = ServerSocket(0)
        servers.add(server)
        val future = CompletableFuture<String>()
        Thread {
            try {
                server.accept().use { future.complete(it.getInputStream().bufferedReader().readLine()) }
            } catch (e: Exception) {
                future.completeExceptionally(e)
            }
        }.apply { isDaemon = true }.start()
        return server to future
    }

    private fun show(type: String, questions: List<QuizQuestion>, kid: String): CompletableFuture<String> {
        val (server, future) = callback()
        val next = Quiz(type, questions, kid, server.localPort)
        if (quiz == null) {
            quiz = next
            compose.setContent {
                InterrupterTheme {
                    val current = quiz!!
                    MainContent(
                        type = current.type,
                        message = null,
                        ip = "127.0.0.1",
                        deviceName = "Synthetic TV",
                        countdown = 10,
                        questionsList = current.questions,
                        contentName = "Synthetic quiz",
                        category = "Science",
                        duration = 900,
                        mobileIp = "127.0.0.1",
                        resultCallbackPort = current.port,
                        kidName = current.kidName,
                        revealReadLock = false,
                        autoDictation = false,
                        fastAnswerThresholdMs = 1500,
                        textToSpeech = null,
                        onWrongAnswer = {},
                        onExitQuiz = {},
                        isPaused = false,
                        onTogglePause = {}
                    )
                }
            }
        } else {
            quiz = next
        }
        return future
    }

    private fun waitForText(text: String) {
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun tap(text: String) {
        compose.onNode(hasText(text)).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun result(future: CompletableFuture<String>, scoreText: String): Pair<String, QuizResultMessage> {
        waitForText(scoreText)
        val raw = future.get(10, TimeUnit.SECONDS)
        return raw to json.decodeFromString<QuizResultMessage>(raw)
    }

    private fun assertCompletionHidesMisses(raw: String, vararg hidden: String) {
        for (text in hidden) {
            compose.onNodeWithText(text).assertDoesNotExist()
            compose.onNodeWithText(text, substring = true).assertDoesNotExist()
        }
        compose.onNodeWithText("Questions to practise", substring = true).assertDoesNotExist()
        compose.onNodeWithText("missed", substring = true, ignoreCase = true).assertDoesNotExist()
        assertTrue(raw.isNotEmpty())
    }

    private val mcqNumeric = QuizQuestion(
        "Which planet is known as the Red Planet?", listOf("Venus", "Mars", "Jupiter", "Mercury"), "1"
    )
    private val trueFalse = QuizQuestion("The sun rises in the west.", listOf("True", "False"), "False")
    private val fitb = QuizQuestion("The red planet is ____.", emptyList(), "MARS")
    private val spider = QuizQuestion("How many legs does a spider have?", listOf("8", "6", "10", "4"), "8")

    @Test
    fun wrongMultipleChoiceWithNumericIndexSendsReadableAnswers() {
        val future = show("MCQ", listOf(mcqNumeric, spider), "Rohan")
        waitForText(mcqNumeric.question)
        tap("Venus")
        waitForText(spider.question)
        tap("8")
        val (raw, message) = result(future, "1 out of 2 correct")
        assertEquals("Rohan", message.kidName)
        assertEquals(
            listOf(MissedQuestion(1, mcqNumeric.question, "Venus", "Mars")),
            message.missedQuestions
        )
        assertCompletionHidesMisses(raw, "Venus")
        servers.forEach { it.close() }
    }

    @Test
    fun wrongTrueFalseSendsChosenOption() {
        val future = show("MCQ", listOf(trueFalse), "Rohan")
        waitForText(trueFalse.question)
        tap("True")
        val (raw, message) = result(future, "0 out of 1 correct")
        assertEquals(listOf(MissedQuestion(1, trueFalse.question, "True", "False")), message.missedQuestions)
        assertCompletionHidesMisses(raw)
        servers.forEach { it.close() }
    }

    @Test
    fun wrongFillInTheBlankSendsTypedAnswer() {
        val future = show("FITB", listOf(fitb), "Rohan")
        waitForText(fitb.question)
        listOf("D", "O", "G", "S").forEach { tap(it) }
        val (raw, message) = result(future, "0 out of 1 correct")
        assertEquals(listOf(MissedQuestion(1, fitb.question, "DOGS", "MARS")), message.missedQuestions)
        assertCompletionHidesMisses(raw, "DOGS")
        servers.forEach { it.close() }
    }

    @Test
    fun mixOfWrongAndCorrectSendsOnlyMissesInOrderAndPerfectScoreSendsEmptyList() {
        val future = show("MCQ", listOf(mcqNumeric, trueFalse, spider), "Rohan")
        waitForText(mcqNumeric.question)
        tap("Mars")
        waitForText(trueFalse.question)
        tap("True")
        waitForText(spider.question)
        tap("6")
        val (raw, message) = result(future, "1 out of 3 correct")
        assertEquals(
            listOf(
                MissedQuestion(2, trueFalse.question, "True", "False"),
                MissedQuestion(3, spider.question, "6", "8")
            ),
            message.missedQuestions
        )
        assertCompletionHidesMisses(raw, "True", "6 out")
        servers.forEach { it.close() }
    }

    @Test
    fun perfectScoreSendsEmptyMissedList() {
        val future = show("MCQ", listOf(mcqNumeric, spider), "Rohan")
        waitForText(mcqNumeric.question)
        tap("Mars")
        waitForText(spider.question)
        tap("8")
        val (_, message) = result(future, "2 out of 2 correct")
        assertEquals(emptyList<MissedQuestion>(), message.missedQuestions)
        servers.forEach { it.close() }
    }

    @Test
    fun nextQuizForAnotherChildDoesNotCarryEarlierMisses() {
        val first = show("MCQ", listOf(mcqNumeric, spider), "Rohan")
        waitForText(mcqNumeric.question)
        tap("Venus")
        waitForText(spider.question)
        tap("8")
        val (_, firstMessage) = result(first, "1 out of 2 correct")
        assertEquals(1, firstMessage.missedQuestions!!.size)

        val moon = QuizQuestion("Which is the largest planet?", listOf("Earth", "Jupiter", "Mars", "Venus"), "Jupiter")
        val second = show("MCQ", listOf(moon, trueFalse), "Asha")
        waitForText(moon.question)
        tap("Jupiter")
        waitForText(trueFalse.question)
        tap("False")
        val (_, secondMessage) = result(second, "2 out of 2 correct")
        assertEquals("Asha", secondMessage.kidName)
        assertEquals(emptyList<MissedQuestion>(), secondMessage.missedQuestions)
        servers.forEach { it.close() }
    }
}
