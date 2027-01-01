package com.kaushalya.interrupter

import kotlinx.serialization.Serializable

@Serializable
data class QuizQuestion(
    val question: String,
    val options: List<String>,
    val answer: String,
    // Read-aloud dictation for picture questions; TV renders `question` (the picture
    // card) big and speaks/shows this text smaller. Null = plain text question.
    val description: String? = null
)

@Serializable
data class InterruptionCommand(
    val type: String,
    val message: String? = null,
    val duration: Long? = null,
    val contentName: String? = null,
    val category: String? = null,
    val questions: List<QuizQuestion>? = null,
    // Keep old fields for direct manual commands from older app versions or simple triggers
    val question: String? = null,
    val options: List<String>? = null,
    val answer: String? = null,
    // Dictation for the legacy single-question path.
    val description: String? = null,
    val mobileIp: String? = null,
    val resultCallbackPort: Int? = null,
    // Per-kid quiz presentation configuration (Features 4/5 + configurable threshold).
    val revealReadLock: Boolean? = null,
    val autoDictation: Boolean? = null,
    val fastAnswerThresholdMs: Long? = null,
    // The kid this quiz is for; echoed back to the mobile with the result.
    val kidName: String? = null,
    // Parent-selected locale tag for the post-quiz greeting message + TTS (default: English).
    val greetingLanguage: String? = null,
    // Mascot avatar id for the completion screen (defaults to "hero").
    val avatarId: String? = null,
    // Wall-clock ms when the mobile (re)sent this command. Null = legacy sender, accept.
    // The TV drops block/quiz commands older than STALE_COMMAND_MAX_AGE_MS (residue guard).
    val sentAt: Long? = null,
    // FEAT-1798759301002: port on the mobile where it accepts results the TV held.
    // Null = phone cannot take held results.
    val heldResultPort: Int? = null
)

/**
 * FEAT-1798759301001: one question the child answered wrong, as the parent reads it.
 * [questionNumber] is the 1-based position in the quiz.
 */
@Serializable
data class MissedQuestion(
    val questionNumber: Int,
    val question: String,
    val childAnswer: String,
    val correctAnswer: String
)

@Serializable
data class QuizResultMessage(
    val score: Int,
    val totalQuestions: Int,
    val contentName: String? = null,
    val category: String? = null,
    val timeSpentSeconds: Long = 0,
    val completedAt: Long = System.currentTimeMillis(),
    val fastAnswerCount: Int = 0,
    // Echo back which kid the quiz was for so the mobile stores it under the right profile.
    val kidName: String? = null,
    // Missed questions only. null/absent = details unavailable (older TV); [] = none missed.
    val missedQuestions: List<MissedQuestion>? = null
)


/** Reply to a `TTS_CAP_CHECK` probe: the engine's speakable locale tags on this TV. */
@Serializable
data class TtsCapabilitiesMessage(
    val supportedLanguages: List<String> = emptyList()
)
