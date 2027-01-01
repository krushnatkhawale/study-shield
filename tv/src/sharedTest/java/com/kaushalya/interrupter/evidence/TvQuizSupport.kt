package com.kaushalya.interrupter.evidence

import android.content.Intent
import com.kaushalya.interrupter.InterruptionCommand
import com.kaushalya.interrupter.QuizQuestion
import com.kaushalya.interrupter.QuizResultMessage
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class TvQuizSupport(input: String = QuizFlowFixtures.read("command.json")) {
    val json = Json { ignoreUnknownKeys = true }
    private val callback = ServerSocket(0)
    val command: InterruptionCommand = json.decodeFromString<InterruptionCommand>(input).copy(
        sentAt = System.currentTimeMillis(),
        mobileIp = "127.0.0.1",
        resultCallbackPort = callback.localPort
    )
    private val result = CompletableFuture<String>()

    init {
        Thread {
            try {
                callback.accept().use { result.complete(it.getInputStream().bufferedReader().readLine()) }
            } catch (e: Exception) {
                result.completeExceptionally(e)
            }
        }.apply { isDaemon = true }.start()
    }

    fun send(data: String = Json.encodeToString(command)) {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", 8888), 1000)
                    socket.getOutputStream().write((data.replace("\n", "") + "\n").toByteArray())
                    socket.getOutputStream().flush()
                }
                return
            } catch (e: java.net.ConnectException) {
                if (System.currentTimeMillis() >= deadline) throw e
                Thread.sleep(100)
            }
        }
    }

    fun assertIntent(intent: Intent) {
        assertEquals("com.kaushalya.interrupter.MainActivity", intent.component?.className)
        assertEquals("MCQ", intent.getStringExtra("COMMAND_TYPE"))
        assertEquals(QuizFlowFixtures.KID, intent.getStringExtra("KID_NAME"))
        assertEquals(command.kidName, intent.getStringExtra("KID_NAME"))
        assertEquals(command.contentName, intent.getStringExtra("CONTENT_NAME"))
        assertEquals(command.category, intent.getStringExtra("CATEGORY"))
        assertEquals("127.0.0.1", intent.getStringExtra("MOBILE_IP"))
        assertEquals(callback.localPort, intent.getIntExtra("RESULT_CALLBACK_PORT", 0))
        val questions = json.decodeFromString(
            ListSerializer(QuizQuestion.serializer()),
            intent.getStringExtra("QUESTIONS_JSON")!!
        )
        assertEquals(command.questions, questions)
    }

    fun awaitResult(): String {
        val raw = result.get(10, TimeUnit.SECONDS)
        val message = json.decodeFromString<QuizResultMessage>(raw)
        val expected = json.decodeFromString<QuizResultMessage>(QuizFlowFixtures.read("result.json"))
        assertEquals(QuizFlowFixtures.KID, message.kidName)
        assertEquals(command.kidName, message.kidName)
        // The updated TV reports a perfect quiz as an empty missed list; result.json stays the
        // legacy fixture without that field.
        assertEquals(emptyList<com.kaushalya.interrupter.MissedQuestion>(), message.missedQuestions)
        assertEquals(
            expected.copy(completedAt = 0, fastAnswerCount = 0),
            message.copy(completedAt = 0, fastAnswerCount = 0, missedQuestions = null)
        )
        return raw
    }

    /** FEAT-1798759301001: the result after missing only the first question with [wrongAnswer]. */
    fun awaitMissedResult(wrongAnswer: String): String {
        val raw = result.get(10, TimeUnit.SECONDS)
        val message = json.decodeFromString<QuizResultMessage>(raw)
        assertEquals(1, message.score)
        assertEquals(2, message.totalQuestions)
        assertEquals(QuizFlowFixtures.KID, message.kidName)
        assertEquals(command.kidName, message.kidName)
        val missed = checkNotNull(message.missedQuestions) { "Updated TV must send missed questions" }
        assertEquals(1, missed.size)
        assertEquals(1, missed.single().questionNumber)
        assertEquals(command.questions!!.first().question, missed.single().question)
        assertEquals(wrongAnswer, missed.single().childAnswer)
        assertEquals(command.questions!!.first().answer, missed.single().correctAnswer)
        return raw
    }

    fun commandJson(): String = Json.encodeToString(command)

    fun close() {
        callback.close()
    }
}
