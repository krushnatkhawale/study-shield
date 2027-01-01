package com.kaushalya.interrupter

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * FEAT-1798759301001: builds and limits the missed-question details the TV sends back to the
 * parent's phone. Pure functions, so the limits are testable without Compose. The TV never
 * displays, speaks, logs, or stores these entries.
 */
object MissedQuestions {
    const val MAX_ENTRIES = 20
    const val MAX_QUESTION_CODE_POINTS = 300
    const val MAX_ANSWER_CODE_POINTS = 150
    const val MAX_SERIALIZED_BYTES = 32 * 1024

    private val json = Json

    /**
     * Question text the parent should read. Plain questions keep their original text. Picture
     * questions hide the bracket metadata, so send the visible picture card followed by the
     * description, or the description alone when the card is blank.
     */
    fun questionText(question: String, description: String?): String {
        if (description == null) return question
        val card = displayQuestionCard(question)
        return if (card.isBlank()) description else "$card $description"
    }

    /** The option text behind a multiple-choice answer, falling back to the raw answer. */
    fun resolvedCorrectOption(options: List<String>, correctAnswer: String): String {
        val index = correctAnswer.toIntOrNull()
            ?.takeIf { it in options.indices }
            ?: options.indexOfFirst { it.equals(correctAnswer, ignoreCase = true) }
        return options.getOrNull(index) ?: correctAnswer
    }

    fun entry(
        questionNumber: Int,
        question: QuizQuestion,
        childAnswer: String,
        correctAnswer: String
    ): MissedQuestion = MissedQuestion(
        questionNumber = questionNumber,
        question = questionText(question.question, question.description),
        childAnswer = childAnswer,
        correctAnswer = correctAnswer
    )

    /** Shortens to [maxCodePoints] code points including a final ellipsis, never splitting a pair. */
    fun shorten(text: String, maxCodePoints: Int): String {
        if (text.codePointCount(0, text.length) <= maxCodePoints) return text
        val end = text.offsetByCodePoints(0, maxCodePoints - 1)
        return text.substring(0, end) + "…"
    }

    fun serializedBytes(entries: List<MissedQuestion>): Int =
        json.encodeToString(ListSerializer(MissedQuestion.serializer()), entries)
            .toByteArray(Charsets.UTF_8).size

    /**
     * Keeps the first [MAX_ENTRIES] missed questions in quiz order, shortens long text, and stops
     * before the entry that would push the serialized array past [MAX_SERIALIZED_BYTES].
     */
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
}
