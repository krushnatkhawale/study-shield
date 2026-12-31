package com.kaushalya.interrupter.evidence

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.kaushalya.interrupter.ui.theme.InterrupterTheme

@PreviewTest
@Preview(name = "quiz-send-play-return mobile quiz review", widthDp = 411, heightDp = 891, showBackground = true)
@Composable
fun MobileQuizReviewPreview() {
    // Preview-only compatibility fix: the renderer reports a null Build.FINGERPRINT.
    remember {
        val field = android.os.Build::class.java.getDeclaredField("FINGERPRINT")
        if (field.get(null) == null) {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafe = unsafeField.get(null)
            val base = unsafeClass.getMethod("staticFieldBase", java.lang.reflect.Field::class.java)
                .invoke(unsafe, field)
            val offset = unsafeClass.getMethod("staticFieldOffset", java.lang.reflect.Field::class.java)
                .invoke(unsafe, field)
            unsafeClass.getMethod(
                "putObject", Any::class.java, java.lang.Long.TYPE, Any::class.java
            ).invoke(unsafe, base, offset, "generic")
        }
        true
    }
    InterrupterTheme(dynamicColor = false) {
        com.kaushalya.interrupter.ui.QuizPreviewDialog(
            content = com.kaushalya.interrupter.data.StudyContent(
                type = com.kaushalya.interrupter.data.ContentType.QUIZ,
                id = "1",
                name = "Science · Test Planets",
                category = "Science",
                questions = listOf(
                    com.kaushalya.interrupter.data.QuizQuestion(
                        "Which planet is known as the Red Planet?",
                        listOf("Venus", "Mars", "Jupiter", "Mercury"), "Mars"),
                    com.kaushalya.interrupter.data.QuizQuestion(
                        "How many legs does a spider have?",
                        listOf("8", "6", "10", "4"), "8")
                )
            ),
            onDismiss = {},
            onLaunchNow = {}
        )
    }
}

@PreviewTest
@Preview(name = "quiz-send-play-return mobile child", widthDp = 411, heightDp = 300, showBackground = true)
@Composable
fun MobileChildPreview() {
    InterrupterTheme(dynamicColor = false) {
        com.kaushalya.interrupter.ui.KidItem(
            kid = com.kaushalya.interrupter.data.KidProfile(
                id = "test-kid-rohan", name = "Test Kid Rohan", gender = "Boy",
                birthYear = 2016, grade = "Class 4"
            ),
            latest = com.kaushalya.interrupter.data.QuizResult(
                id = "test-result", childName = "Test Kid Rohan", score = 2,
                totalQuestions = 2, timeSpentSeconds = 0,
                contentName = "Science · Test Planets", category = "Science",
                completedAt = 1760000060000L
            ),
            onClick = {}
        )
    }
}
