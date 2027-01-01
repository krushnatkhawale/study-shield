package com.kaushalya.interrupter.evidence

import com.kaushalya.interrupter.InterruptionCommand
import com.kaushalya.interrupter.QuizResultMessage
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

/** FEAT-1798759301001: the optional missed-question field agrees with the mobile copy. */
class TvMissedQuestionsProtocolTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun mobileAndTvProtocolSourcesAgreeIncludingKidName() {
        for (name in listOf("QuizResultMessage", "MissedQuestion")) {
            val mobile = ProtocolAgreement.properties(ProtocolAgreement.mobileSource(), name)
            val tv = ProtocolAgreement.properties(ProtocolAgreement.tvSource(), name)
            assertTrue(tv.isNotEmpty())
            assertEquals(name, mobile, tv)
        }
        val result = ProtocolAgreement.properties(ProtocolAgreement.tvSource(), "QuizResultMessage")
        assertEquals("kidName: String? = null", result[result.size - 2])
        assertEquals("missedQuestions: List<MissedQuestion>? = null", result.last())
    }

    @Test
    fun bothModulesDecodeMissedFixtureAndEncodeSameContent() {
        val raw = QuizFlowFixtures.read("result-missed.json")
        val decoded = json.decodeFromString<QuizResultMessage>(raw)
        assertEquals(QuizFlowFixtures.KID, decoded.kidName)
        assertEquals(2, decoded.missedQuestions!!.size)
        assertEquals("पश्चिम", decoded.missedQuestions!![1].childAnswer)
        val encoded = Json.parseToJsonElement(Json { encodeDefaults = true }.encodeToString(decoded)).jsonObject
        assertEquals(Json.parseToJsonElement(raw).jsonObject, encoded)
    }

    @Test
    fun legacyResultDecodesWithNoMissedDetails() {
        val legacy = json.decodeFromString<QuizResultMessage>(QuizFlowFixtures.read("result.json"))
        assertNull(legacy.missedQuestions)
        assertEquals(QuizFlowFixtures.KID, legacy.kidName)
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
        val legacy = json.decodeFromString<InterruptionCommand>(QuizFlowFixtures.read("command.json"))
        assertNull(legacy.heldResultPort)
        assertEquals(QuizFlowFixtures.KID, legacy.kidName)
    }
}
