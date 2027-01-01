package com.kaushalya.interrupter.data

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * FEAT-1798759301001: stores the missed-question details a TV returns in the local-only
 * [QuizResult.missedQuestionsJson] column. The same limits as the TV apply before storing.
 * The details are never sent to the backend.
 */
object MissedQuestionsStorage {
    const val MAX_ENTRIES = 20
    const val MAX_QUESTION_CODE_POINTS = 300
    const val MAX_ANSWER_CODE_POINTS = 150
    const val MAX_SERIALIZED_BYTES = 32 * 1024

    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(MissedQuestion.serializer())

    /** Shortens to [maxCodePoints] code points including a final ellipsis, never splitting a pair. */
    fun shorten(text: String, maxCodePoints: Int): String {
        if (text.codePointCount(0, text.length) <= maxCodePoints) return text
        val end = text.offsetByCodePoints(0, maxCodePoints - 1)
        return text.substring(0, end) + "…"
    }

    fun serializedBytes(entries: List<MissedQuestion>): Int =
        json.encodeToString(listSerializer, entries).toByteArray(Charsets.UTF_8).size

    fun limit(entries: List<MissedQuestion>): List<MissedQuestion> {
        val kept = mutableListOf<MissedQuestion>()
        for (entry in entries.take(MAX_ENTRIES)) {
            val trimmed = entry.copy(
                question = shorten(entry.question, MAX_QUESTION_CODE_POINTS),
                childAnswer = shorten(entry.childAnswer, MAX_ANSWER_CODE_POINTS),
                correctAnswer = shorten(entry.correctAnswer, MAX_ANSWER_CODE_POINTS)
            )
            if (serializedBytes(kept + trimmed) > MAX_SERIALIZED_BYTES) break
            kept.add(trimmed)
        }
        return kept
    }

    /**
     * Column value for a received list: NULL when the TV sent no details, "[]" for a perfect
     * score, otherwise the limited list as JSON.
     */
    fun encodeForStorage(entries: List<MissedQuestion>?): String? =
        entries?.let { json.encodeToString(listSerializer, limit(it)) }

    /** Stored list, or null when details are absent or the stored JSON cannot be read. */
    fun decodeStored(stored: String?): List<MissedQuestion>? {
        if (stored == null) return null
        return try {
            json.decodeFromString(listSerializer, stored)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Decodes a result line whose [QuizResultMessage] decoding failed. When the line is a JSON
     * object carrying `missedQuestions`, drops only that property and decodes the summary again,
     * so malformed optional details never lose the score. Returns null when the line is
     * otherwise invalid.
     */
    fun decodeSummaryWithoutDetails(line: String): QuizResultMessage? {
        return try {
            val obj = json.parseToJsonElement(line).jsonObject
            if (!obj.containsKey("missedQuestions")) return null
            val stripped = JsonObject(obj.filterKeys { it != "missedQuestions" })
            json.decodeFromString(QuizResultMessage.serializer(), stripped.toString())
        } catch (_: Exception) {
            null
        }
    }
}

/** What Result Details shows about missed questions. */
sealed class MissedQuestionsView {
    data class Missed(
        val missedCount: Int,
        val entries: List<MissedQuestion>,
        val partial: Boolean
    ) : MissedQuestionsView()

    data object NothingMissed : MissedQuestionsView()
    data object Unavailable : MissedQuestionsView()
}

fun missedQuestionsView(result: QuizResult): MissedQuestionsView {
    val stored = MissedQuestionsStorage.decodeStored(result.missedQuestionsJson)
        ?: return MissedQuestionsView.Unavailable
    if (stored.isEmpty()) {
        return if (result.totalQuestions > 0 && result.score == result.totalQuestions) {
            MissedQuestionsView.NothingMissed
        } else {
            MissedQuestionsView.Unavailable
        }
    }
    val missedByScore = result.totalQuestions - result.score
    val count = if (missedByScore >= stored.size) missedByScore else stored.size
    return MissedQuestionsView.Missed(count, stored, stored.size < count)
}
