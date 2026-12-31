package com.kaushalya.interrupter.evidence

import androidx.compose.runtime.Composable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.kaushalya.interrupter.MainContent
import com.kaushalya.interrupter.QuizQuestion
import com.kaushalya.interrupter.ui.theme.InterrupterTheme

@PreviewTest
@Preview(name = "quiz-send-play-return TV question", widthDp = 960, heightDp = 540, showBackground = true)
@Composable
fun TvQuizQuestionPreview() {
    QuizPreview(
        question = QuizQuestion("Which planet is known as the Red Planet?",
            listOf("Venus", "Mars", "Jupiter", "Mercury"), "Mars")
    )
}

// The completion greeting is chosen randomly by the app, so use stable question
// screens here. Device tests capture and assert the actual completion screen.
@PreviewTest
@Preview(name = "quiz-send-play-return TV second question", widthDp = 960, heightDp = 540, showBackground = true)
@Composable
fun TvQuizSecondQuestionPreview() {
    QuizPreview(
        question = QuizQuestion("How many legs does a spider have?",
            listOf("8", "6", "10", "4"), "8")
    )
}

@Composable
private fun QuizPreview(question: QuizQuestion) {
    InterrupterTheme {
        MainContent(
            type = "MCQ", message = null, ip = "127.0.0.1", deviceName = "Synthetic TV",
            countdown = 10,
            questionsList = listOf(question),
            contentName = "Science · Test Planets", category = "Science", duration = 900,
            mobileIp = null, resultCallbackPort = 0, kidName = "Test Kid Rohan",
            revealReadLock = false, autoDictation = false, fastAnswerThresholdMs = 1500,
            textToSpeech = null,
            onWrongAnswer = {}, onExitQuiz = {}, isPaused = false, onTogglePause = {}
        )
    }
}
