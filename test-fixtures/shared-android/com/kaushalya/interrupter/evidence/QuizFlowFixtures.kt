package com.kaushalya.interrupter.evidence

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/** Synthetic protocol data shared by the mobile and TV tests. */
object QuizFlowFixtures {
    const val KID = "Test Kid Rohan"
    const val OTHER_KID = "Test Kid Asha"
    const val QUIZ = "Science · Test Planets"
    const val FLOW = "quiz-send-play-return"
    const val UNREACHABLE_FLOW = "quiz-setup-tv-unreachable"

    fun read(name: String): String {
        val dir = System.getProperty("studyShieldFixtureDir")
        if (dir != null) return File(dir, name).readText()
        return InstrumentationRegistry.getInstrumentation().context.assets.open(name)
            .bufferedReader().use { it.readText() }
    }

    /** Message passed from the other app's device test, or the shared fixture. */
    fun transferredOrFixture(inputName: String, fixtureName: String): String {
        val path = InstrumentationRegistry.getArguments().getString(inputName)
        if (path.isNullOrEmpty()) return read(fixtureName)
        val file = File(path)
        check(file.isFile) { "Transferred test message is missing: $path" }
        return file.readText()
    }
}
