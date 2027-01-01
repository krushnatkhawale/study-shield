package com.kaushalya.interrupter.evidence

import com.kaushalya.interrupter.data.InterruptionCommand
import com.kaushalya.interrupter.data.MissedQuestion
import com.kaushalya.interrupter.data.QuizResultMessage
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

/** FEAT-1798759301001: the optional missed-question field agrees with the TV copy. */
class MobileMissedQuestionsProtocolTest {
    private val json = Json { ignoreUnknownKeys = true }

    /** Test-only copy of the pre-change mobile QuizResultMessage, standing in for an older phone. */
    @Serializable
    private data class LegacyQuizResultMessage(
        val score: Int,
        val totalQuestions: Int,
        val contentName: String? = null,
        val category: String? = null,
        val timeSpentSeconds: Long = 0,
        val completedAt: Long = 0,
        val fastAnswerCount: Int = 0,
        val kidName: String? = null
    )

    @Test
    fun mobileAndTvProtocolSourcesAgreeIncludingKidName() {
        for (name in listOf("QuizResultMessage", "MissedQuestion")) {
            val mobile = ProtocolAgreement.properties(ProtocolAgreement.mobileSource(), name)
            val tv = ProtocolAgreement.properties(ProtocolAgreement.tvSource(), name)
            assertTrue(mobile.isNotEmpty())
            assertEquals(name, mobile, tv)
        }
        val result = ProtocolAgreement.properties(ProtocolAgreement.mobileSource(), "QuizResultMessage")
        assertEquals("kidName: String? = null", result[result.size - 2])
        assertEquals("missedQuestions: List<MissedQuestion>? = null", result.last())
    }

    @Test
    fun bothModulesDecodeMissedFixtureAndEncodeSameContent() {
        val raw = QuizFlowFixtures.read("result-missed.json")
        val decoded = json.decodeFromString<QuizResultMessage>(raw)
        assertEquals(QuizFlowFixtures.KID, decoded.kidName)
        assertEquals(2, decoded.missedQuestions!!.size)
        assertEquals("सूरज किस दिशा से उगता है?", decoded.missedQuestions!![1].question)
        val encoded = Json.parseToJsonElement(Json { encodeDefaults = true }.encodeToString(decoded)).jsonObject
        assertEquals(Json.parseToJsonElement(raw).jsonObject, encoded)
        assertEquals(decoded, json.decodeFromString<QuizResultMessage>(Json.encodeToString(decoded)))
    }

    @Test
    fun olderPhoneIgnoresMissedQuestionsAndKeepsKidName() {
        val legacy = json.decodeFromString<LegacyQuizResultMessage>(QuizFlowFixtures.read("result-missed.json"))
        assertEquals(1, legacy.score)
        assertEquals(3, legacy.totalQuestions)
        assertEquals(QuizFlowFixtures.KID, legacy.kidName)
    }

    @Test
    fun legacyResultDecodesWithNoMissedDetails() {
        val legacy = json.decodeFromString<QuizResultMessage>(QuizFlowFixtures.read("result.json"))
        assertNull(legacy.missedQuestions)
        assertEquals(QuizFlowFixtures.KID, legacy.kidName)
        val encoded = Json.parseToJsonElement(Json.encodeToString(legacy)).jsonObject
        assertFalse(encoded.containsKey("missedQuestions"))
        assertTrue(encoded is JsonObject)
    }

    @Test
    fun interruptionCommandCopiesAgreeIncludingHeldResultPort() {
        val mobile = ProtocolAgreement.properties(ProtocolAgreement.mobileSource(), "InterruptionCommand")
        val tv = ProtocolAgreement.properties(ProtocolAgreement.tvSource(), "InterruptionCommand")
        assertTrue(mobile.isNotEmpty())
        assertEquals(mobile, tv)
        assertEquals("sentAt: Long? = null", mobile[mobile.size - 2])
        assertEquals("heldResultPort: Int? = null", mobile.last())
        assertTrue(mobile.contains("kidName: String? = null"))

        // A command from an older phone has no heldResultPort.
        val legacy = json.decodeFromString<com.kaushalya.interrupter.data.InterruptionCommand>(QuizFlowFixtures.read("command.json"))
        assertNull(legacy.heldResultPort)
        assertEquals(QuizFlowFixtures.KID, legacy.kidName)
    }
}
