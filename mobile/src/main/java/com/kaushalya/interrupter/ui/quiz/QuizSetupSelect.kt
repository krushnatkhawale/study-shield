package com.kaushalya.interrupter.ui.quiz

import com.kaushalya.interrupter.data.InterruptionCommand
import com.kaushalya.interrupter.data.KidProfile
import com.kaushalya.interrupter.data.KidQuizConfig
import com.kaushalya.interrupter.data.StudyContent
import com.kaushalya.interrupter.ui.StudyUiState

/**
 * FEAT-1793560481378: Select on Quiz Setup sends that card's quiz through the same
 * mobile send path Content Selection uses ([com.kaushalya.interrupter.ui.StudyViewModel.startStudySession]).
 *
 * The child on the selected tab is written to the session's selected kid first, so the
 * command that path builds carries that child's name as `kidName`.
 */
fun sendQuizFromQuizSetup(
    quiz: StudyContent,
    selectedKidId: String,
    setSelectedKidId: (String) -> Unit,
    startStudySession: (StudyContent?) -> Unit
) {
    setSelectedKidId(selectedKidId)
    startStudySession(quiz)
}

/**
 * Same kid resolution `startStudySession` uses: the session's selected kid, or the first
 * kid when that id is missing or unknown.
 */
fun resolveStudySessionKid(kidId: String?, allKids: List<KidProfile>): KidProfile? =
    allKids.firstOrNull { it.id == kidId } ?: allKids.firstOrNull()

/** Same "No TV selected" check as `startStudySession`. Returns the target IP, or null when none. */
fun studySessionTargetIp(selectedTvIp: String?, manualIp: String): String? {
    val ip = selectedTvIp ?: manualIp
    return ip.takeIf { it.isNotEmpty() }
}

/**
 * Builds the [InterruptionCommand] `startStudySession` sends. Kept identical to the
 * Content Selection path so Quiz Setup Select produces the same command, including `kidName`.
 */
fun buildStudySessionCommand(
    content: StudyContent,
    sessionDuration: Int,
    kidConfig: KidQuizConfig,
    kid: KidProfile?
): InterruptionCommand {
    val commandType = when (content.type) {
        com.kaushalya.interrupter.data.ContentType.QUIZ ->
            if (!content.questions.isNullOrEmpty()) "MCQ" else "FITB"
        else -> "STUDY_SESSION"
    }
    val firstQ = content.questions?.firstOrNull()
    return InterruptionCommand(
        type = commandType,
        duration = if (commandType == "STUDY_SESSION") sessionDuration.toLong() else sessionDuration.toLong() * 60,
        contentName = content.name,
        category = content.category,
        questions = content.questions,
        question = firstQ?.question ?: content.question,
        options = firstQ?.options ?: content.options,
        answer = firstQ?.answer ?: content.answer,
        description = firstQ?.description,
        revealReadLock = kidConfig.revealReadLock,
        autoDictation = kidConfig.autoDictation,
        fastAnswerThresholdMs = kidConfig.fastAnswerThresholdMs,
        kidName = kid?.name,
        greetingLanguage = kidConfig.greetingLanguage,
        avatarId = kid?.avatar ?: "hero"
    )
}

/** Result of the socket send, mapped the same way `performSend` maps it. */
fun studySessionSendOutcome(result: Result<Unit>): StudyUiState =
    if (result.isSuccess) {
        StudyUiState.Success("Study session started on TV")
    } else {
        StudyUiState.Error("Failed to start session: ${result.exceptionOrNull()?.message}")
    }

/** Error text the parent should see on Quiz Setup, or null when the state is not an error. */
fun quizSetupVisibleError(state: StudyUiState): String? =
    (state as? StudyUiState.Error)?.message

/**
 * The failure/send decision that [com.kaushalya.interrupter.ui.StudyViewModel.startStudySession]
 * runs (FEAT-1793560481378).
 *
 * - No selected TV (and no manual IP): returns Error("No TV selected") and never calls [send].
 * - No content: returns Error("No content selected") and never calls [send].
 * - Otherwise calls [send] once with the target IP and content, and returns whatever state
 *   that send ends in. When the TV cannot be reached, [send] reports the failure and the
 *   returned state is the Error from [studySessionSendOutcome], never Success.
 */
suspend fun runStudySessionSend(
    selectedTvIp: String?,
    manualIp: String,
    content: StudyContent?,
    send: suspend (ip: String, content: StudyContent) -> StudyUiState
): StudyUiState {
    val ip = studySessionTargetIp(selectedTvIp, manualIp)
    if (ip == null) {
        return StudyUiState.Error("No TV selected")
    }
    if (content == null) {
        return StudyUiState.Error("No content selected")
    }
    return send(ip, content)
}
