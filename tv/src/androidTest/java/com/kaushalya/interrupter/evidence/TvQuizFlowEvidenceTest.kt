package com.kaushalya.interrupter.evidence

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.kaushalya.interrupter.LockPersistenceManager
import com.kaushalya.interrupter.MainActivity
import com.kaushalya.interrupter.TvServerService
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvQuizFlowEvidenceTest {
    private val compose = createEmptyComposeRule()
    private val evidence = ScreenEvidenceRule("tv", QuizFlowFixtures.FLOW)
    @get:Rule val rules: RuleChain = RuleChain.outerRule(headsUpRule()).around(compose).around(evidence)

    private fun readShell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().toString(Charsets.UTF_8).trim() }
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun headsUpRule(): org.junit.rules.TestRule =
        org.junit.rules.TestRule { base, _ ->
            object : org.junit.runners.model.Statement() {
                override fun evaluate() {
                    val setting = "heads_up_notifications_enabled"
                    val original = readShell("settings get global $setting")
                    check(original == "null" || original == "0" || original == "1") {
                        "Could not read the original heads-up notification setting: $original"
                    }
                    var failure: Throwable? = null
                    try {
                        readShell("settings put global $setting 0")
                        assertEquals("0", readShell("settings get global $setting"))
                        readShell("cmd statusbar collapse")
                        base.evaluate()
                    } catch (e: Throwable) {
                        failure = e
                        throw e
                    } finally {
                        try {
                            if (original == "null") {
                                readShell("settings delete global $setting")
                            } else {
                                readShell("settings put global $setting $original")
                            }
                            assertEquals(original, readShell("settings get global $setting"))
                        } catch (restore: Throwable) {
                            if (failure != null) failure.addSuppressed(restore) else throw restore
                        }
                    }
                }
            }
        }

    private fun captureRendered(step: String, expected: List<String>, absent: List<String> = emptyList()) {
        evidence.captureVerified(step, expected, absent) {
            try {
                compose.waitForIdle()
                val regions = expected.map { text ->
                    val node = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().singleOrNull()
                        ?: return@captureVerified null
                    val bounds = node.boundsInWindow
                    if (bounds.width <= 0f || bounds.height <= 0f ||
                        !compose.onNode(hasText(text)).isDisplayed()) {
                        return@captureVerified null
                    }
                    // Use the text bounds; clipped bounds share the window/screen offset.
                    val dx = node.positionOnScreen.x - node.positionInWindow.x
                    val dy = node.positionOnScreen.y - node.positionInWindow.y
                    ScreenEvidenceRule.TextRegion(
                        android.graphics.RectF(bounds.left, bounds.top, bounds.right, bounds.bottom),
                        bounds.left + dx,
                        bounds.top + dy
                    )
                }
                if (absent.any { compose.onAllNodes(hasText(it)).fetchSemanticsNodes().isNotEmpty() }) {
                    null
                } else {
                    regions
                }
            } catch (e: IllegalStateException) {
                if (e.message?.startsWith("No compose hierarchies found in the app") != true) throw e
                null
            }
        }
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes() }
    }

    private fun waitFor(text: String) {
        val started = android.os.SystemClock.uptimeMillis()
        var restored = false
        compose.waitUntil(15_000) {
            val present = try {
                compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
            } catch (e: IllegalStateException) {
                if (e.message?.startsWith("No compose hierarchies found in the app") != true) throw e
                SystemUiReadiness.dismissSystemUiDialog()
                // The TV service replaces or recreates MainActivity when a quiz arrives.
                // If Android leaves the launcher in front, restore the existing TV task.
                if (!restored && android.os.SystemClock.uptimeMillis() - started >= 2_000) {
                    val manager = context.getSystemService(android.content.Context.ACTIVITY_SERVICE)
                        as android.app.ActivityManager
                    val task = manager.appTasks.firstOrNull {
                        val info = it.taskInfo
                        info?.baseActivity?.className == MainActivity::class.java.name ||
                            info?.topActivity?.className == MainActivity::class.java.name
                    }
                    if (task != null) {
                        android.util.Log.w("TvQuizFlowEvidenceTest", "Restoring the existing TV activity")
                        task.moveToFront()
                        restored = true
                    }
                }
                false
            }
            present
        }
    }

    private fun dismissDialogIfPresent(): Boolean {
        if (!SystemUiReadiness.hasSystemUiDialog()) return false
        SystemUiReadiness.awaitReady()
        // Wait until Android returns window focus to the TV activity before sending keys.
        compose.waitUntil(10_000) {
            var focused = false
            instrumentation.runOnMainSync {
                focused = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>()
                    .any { it.hasWindowFocus() }
            }
            focused
        }
        return true
    }

    private fun waitForFocus(condition: () -> Boolean) {
        var recovered = dismissDialogIfPresent()
        var lastCheck = android.os.SystemClock.uptimeMillis()
        fun attempt() {
            compose.waitUntil(10_000) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastCheck >= 1_000) {
                    lastCheck = now
                    if (dismissDialogIfPresent()) recovered = true
                }
                try {
                    condition()
                } catch (e: IllegalStateException) {
                    if (e.message?.startsWith("No compose hierarchies found in the app") != true) throw e
                    SystemUiReadiness.dismissSystemUiDialog()
                    // Same recovery as waitFor: a missing hierarchy is not a failed focus check.
                    // If Android left the launcher in front, restore the existing TV task.
                    restoreTvTaskIfPresent(context, "TvQuizFlowEvidenceTest")
                    false
                }
            }
        }
        try {
            attempt()
        } catch (e: ComposeTimeoutException) {
            if (dismissDialogIfPresent()) recovered = true
            if (!recovered) throw e
            // Give the existing D-pad flow one more bounded wait after dismissing a dialog.
            attempt()
        }
    }

    private fun key(code: Int) {
        dismissDialogIfPresent()
        instrumentation.sendKeyDownUpSync(code)
        compose.waitForIdle()
    }

    private fun activities(): List<Activity> {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        return listOf(Stage.RESUMED, Stage.STARTED, Stage.PAUSED, Stage.STOPPED)
            .flatMap { monitor.getActivitiesInStage(it) }.distinct()
    }

    @Test
    fun childPlaysQuizWithDpadAndReturnsResult() {
        SystemUiReadiness.awaitReady()
        val input = if (LiveQuizBridge.enabled()) {
            LiveQuizBridge.receive("command")
        } else {
            QuizFlowFixtures.transferredOrFixture("screenEvidenceCommand", "command.json")
        }
        val support = TvQuizSupport(input)
        try {
            shell("appops set " + context.packageName + " SYSTEM_ALERT_WINDOW allow")
            if (Build.VERSION.SDK_INT >= 33) {
                shell("pm grant " + context.packageName + " android.permission.POST_NOTIFICATIONS")
            }
            LockPersistenceManager(context).clearLockCommand()
            SystemUiReadiness.awaitReady()
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitFor("Interrupter Ready! 🚀")

            SystemUiReadiness.awaitReady()
            support.send()
            val questions = support.command.questions!!
            waitFor(questions.first().question)

            var delivered: Intent? = null
            instrumentation.runOnMainSync {
                delivered = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .firstOrNull { it is MainActivity }?.intent
            }
            support.assertIntent(checkNotNull(delivered))
            val received = checkNotNull(LockPersistenceManager(context).getSavedLockCommand())
            evidence.message(
                "command",
                kotlinx.serialization.json.Json.encodeToString(
                    com.kaushalya.interrupter.InterruptionCommand.serializer(), received
                )
            )
            captureRendered(
                "before-answer",
                listOf(questions.first().question, questions.first().options.first())
            )

            questions.forEachIndexed { index, question ->
                try {
                    waitFor(question.question)
                    if (index > 0) {
                        // QuizUI requests initial focus only for the first question.
                        // Later questions retain the previous answer's position.
                        // Move back to the first option with the remote control.
                        waitForFocus {
                            question.options.any { option ->
                                compose.onAllNodes(isFocused() and hasText(option))
                                    .fetchSemanticsNodes().isNotEmpty()
                            }
                        }
                        val focused = question.options.indexOfFirst { option ->
                            compose.onAllNodes(isFocused() and hasText(option))
                                .fetchSemanticsNodes().isNotEmpty()
                        }
                        when (focused) {
                            0 -> Unit
                            1 -> key(KeyEvent.KEYCODE_DPAD_LEFT)
                            2 -> key(KeyEvent.KEYCODE_DPAD_UP)
                            3 -> {
                                key(KeyEvent.KEYCODE_DPAD_UP)
                                key(KeyEvent.KEYCODE_DPAD_LEFT)
                            }
                            else -> fail("No answer is focused for question ${index + 1}")
                        }
                    }
                    waitForFocus {
                        compose.onAllNodes(isFocused() and hasText(question.options.first())).fetchSemanticsNodes().isNotEmpty()
                    }
                    when (val correct = question.options.indexOf(question.answer)) {
                        0 -> Unit
                        1 -> key(KeyEvent.KEYCODE_DPAD_RIGHT)
                        2 -> key(KeyEvent.KEYCODE_DPAD_DOWN)
                        3 -> {
                            key(KeyEvent.KEYCODE_DPAD_DOWN)
                            key(KeyEvent.KEYCODE_DPAD_RIGHT)
                        }
                        else -> fail("Unexpected answer index $correct for question $index")
                    }
                    waitForFocus {
                        compose.onAllNodes(isFocused() and hasText(question.answer)).fetchSemanticsNodes().isNotEmpty()
                    }
                    compose.onNode(hasText(question.answer)).assertIsFocused()
                    if (dismissDialogIfPresent()) {
                        waitForFocus {
                            compose.onAllNodes(isFocused() and hasText(question.answer))
                                .fetchSemanticsNodes().isNotEmpty()
                        }
                        compose.onNode(hasText(question.answer)).assertIsFocused()
                    }
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                } catch (e: ComposeTimeoutException) {
                    val tree = try {
                        compose.onAllNodes(isRoot()).printToString()
                    } catch (diagnostic: Throwable) {
                        "Could not read Compose semantics: $diagnostic"
                    }
                    android.util.Log.e("TvQuizFlowEvidenceTest", "Question ${index + 1} timed out\n$tree", e)
                    throw AssertionError(
                        "Question " + (index + 1) + " (" + question.question + ") timed out waiting for D-pad focus." + "\n" + tree,
                        e
                    )
                }
            }

            waitFor("2 out of 2 correct")
            compose.onNodeWithText("Quiz by " + QuizFlowFixtures.KID).assertIsDisplayed()
            // The result screen closes automatically, so capture it as soon as it is rendered.
            captureRendered(
                "quiz-completed",
                listOf("2 out of 2 correct", "Quiz by " + QuizFlowFixtures.KID),
                listOf(questions.last().question, "Question 2 of 2")
            )
            val result = support.awaitResult()
            evidence.message("result", result)
            if (LiveQuizBridge.enabled()) LiveQuizBridge.send("result", result)
        } finally {
            support.close()
            instrumentation.runOnMainSync {
                activities().filterIsInstance<MainActivity>().forEach { it.finish() }
            }
            context.stopService(Intent(context, TvServerService::class.java))
            LockPersistenceManager(context).clearLockCommand()
        }
    }
}
