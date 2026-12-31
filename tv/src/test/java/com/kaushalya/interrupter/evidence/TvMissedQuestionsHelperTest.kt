package com.kaushalya.interrupter.evidence

import com.kaushalya.interrupter.MissedQuestion
import com.kaushalya.interrupter.MissedQuestions
import com.kaushalya.interrupter.QuizQuestion
import org.junit.Assert.*
import org.junit.Test

/** FEAT-1798759301001: TV helper for missed-question text and size limits. */
class TvMissedQuestionsHelperTest {
    private fun entry(n: Int, question: String = "Q$n", child: String = "A", correct: String = "B") =
        MissedQuestion(n, question, child, correct)

    @Test
    fun keepsOrderAndPerfectScoreIsEmpty() {
        val entries = listOf(entry(1), entry(3), entry(4))
        assertEquals(listOf(1, 3, 4), MissedQuestions.limit(entries).map { it.questionNumber })
        assertEquals(emptyList<MissedQuestion>(), MissedQuestions.limit(emptyList()))
    }

    @Test
    fun pictureQuestionTextHidesBracketMetadata() {
        val picture = "🖼️ [🐶 picture: कुत्ता]"
        assertEquals("🐶 कुत्ता कौन है?", MissedQuestions.questionText(picture, "कुत्ता कौन है?"))
        assertEquals("Plain question?", MissedQuestions.questionText("Plain question?", null))
        assertEquals("Only description", MissedQuestions.questionText("[picture: hidden]", "Only description"))
        val q = QuizQuestion(picture, listOf("a", "b"), "a", description = "कुत्ता कौन है?")
        assertFalse(MissedQuestions.entry(2, q, "b", "a").question.contains("picture:"))
    }

    @Test
    fun numericIndexAnswerResolvesToOptionText() {
        val options = listOf("Venus", "Mars", "Jupiter", "Mercury")
        assertEquals("Jupiter", MissedQuestions.resolvedCorrectOption(options, "2"))
        assertEquals("Mars", MissedQuestions.resolvedCorrectOption(options, "mars"))
        assertEquals("Pluto", MissedQuestions.resolvedCorrectOption(options, "Pluto"))
        assertEquals("9", MissedQuestions.resolvedCorrectOption(options, "9"))
    }

    @Test
    fun keepsAtMostFirstTwentyEntries() {
        val entries = (1..25).map { entry(it) }
        val limited = MissedQuestions.limit(entries)
        assertEquals(20, limited.size)
        assertEquals((1..20).toList(), limited.map { it.questionNumber })
    }

    @Test
    fun shortensLongTextByCodePointsWithHindiAndEmoji() {
        val hindi = "क्ष".repeat(400) // each cluster is several code points
        val shortHindi = MissedQuestions.shorten(hindi, 300)
        assertEquals(300, shortHindi.codePointCount(0, shortHindi.length))
        assertTrue(shortHindi.endsWith("…"))
        val emoji = "😀".repeat(200)
        val shortEmoji = MissedQuestions.shorten(emoji, 150)
        assertEquals(150, shortEmoji.codePointCount(0, shortEmoji.length))
        assertTrue(shortEmoji.endsWith("…"))
        assertFalse(shortEmoji.dropLast(1).last().isHighSurrogate())
        assertEquals("short", MissedQuestions.shorten("short", 150))

        val limited = MissedQuestions.limit(listOf(entry(1, hindi, emoji, emoji))).single()
        assertEquals(300, limited.question.codePointCount(0, limited.question.length))
        assertEquals(150, limited.childAnswer.codePointCount(0, limited.childAnswer.length))
        assertEquals(150, limited.correctAnswer.codePointCount(0, limited.correctAnswer.length))
    }

    @Test
    fun stopsBeforeSerializedArrayExceeds32KiB() {
        // Escaped characters expand in JSON, so the byte limit can bite before the text limits.
        val big = "\u0001".repeat(290)
        val entries = (1..20).map { entry(it, big, big, big) }
        val limited = MissedQuestions.limit(entries)
        assertTrue("expected a prefix, got " + limited.size, limited.size in 1..19)
        assertTrue(MissedQuestions.serializedBytes(limited) <= MissedQuestions.MAX_SERIALIZED_BYTES)
        assertTrue(MissedQuestions.serializedBytes(entries.take(limited.size + 1)) > MissedQuestions.MAX_SERIALIZED_BYTES)
        assertEquals((1..limited.size).toList(), limited.map { it.questionNumber })
    }
}
