package com.kaushalya.interrupter.evidence

import com.kaushalya.interrupter.data.*
import com.kaushalya.interrupter.ui.quiz.buildStudySessionCommand
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class MobileQuizProtocolTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun mobileCommandMatchesSharedFixture() {
        val fixture = json.decodeFromString<InterruptionCommand>(QuizFlowFixtures.read("command.json"))
        val kid = KidProfile(id = "test-kid-rohan", name = QuizFlowFixtures.KID,
            gender = "Boy", birthYear = 2016, grade = "Class 4")
        val command = buildStudySessionCommand(
            StudyContent(type = ContentType.QUIZ, id = "1", name = fixture.contentName!!,
                category = fixture.category, questions = fixture.questions),
            15, KidQuizConfig(), kid
        )
        QuizProtocol.assertCommandMatchesFixture(
            json.decodeFromString<InterruptionCommand>(Json.encodeToString(command))
        )
        assertEquals(QuizFlowFixtures.KID, fixture.kidName)
        assertEquals("127.0.0.1", fixture.mobileIp)
        assertEquals(9000, fixture.resultCallbackPort)
    }

    @Test
    fun mobileDecodesTvResultWithSameKidName() {
        val command = json.decodeFromString<InterruptionCommand>(QuizFlowFixtures.read("command.json"))
        val result = json.decodeFromString<QuizResultMessage>(QuizFlowFixtures.read("result.json"))
        assertEquals(2, result.score)
        assertEquals(2, result.totalQuestions)
        assertEquals(command.contentName, result.contentName)
        assertEquals(command.category, result.category)
        assertEquals(command.kidName, result.kidName)
        assertEquals(QuizFlowFixtures.KID, result.kidName)
        assertEquals(result, json.decodeFromString<QuizResultMessage>(Json.encodeToString(result)))
    }
}
