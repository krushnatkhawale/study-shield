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
class TvHeldResultsEvidenceTest {
    private val compose = createEmptyComposeRule()
    private val evidence = ScreenEvidenceRule("tv", "held-results-tv")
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
                        android.util.Log.w("TvHeldResultsEvidenceTest", "Restoring the existing TV activity")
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
                    restoreTvTaskIfPresent(context, "TvHeldResultsEvidenceTest")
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

    /** FEAT-1798759301002: the child finishes while the phone is not listening; the TV holds the result and delivers it when the phone reconnects. */
    @Test
    fun childFinishesWhilePhoneIsNotListeningAndHeldResultIsDeliveredOnReconnect() {
        SystemUiReadiness.awaitReady()
        val support = TvQuizSupport(QuizFlowFixtures.transferredOrFixture("screenEvidenceCommand", "command.json"))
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
            // FEAT-1798759301002: the phone is not listening when the child finishes.
            support.close()
            support.send()
            val questions = support.command.questions!!
            assertEquals(2, questions.size)
            waitFor(questions.first().question)

            questions.forEachIndexed { index, question ->
                try {
                    waitFor(question.question)
                    // Move to the first option with the remote, then to the chosen answer.
                    waitForFocus {
                        question.options.any { option ->
                            compose.onAllNodes(isFocused() and hasText(option)).fetchSemanticsNodes().isNotEmpty()
                        }
                    }
                    val focused = question.options.indexOfFirst { option ->
                        compose.onAllNodes(isFocused() and hasText(option)).fetchSemanticsNodes().isNotEmpty()
                    }
                    when (focused) {
                        0 -> Unit
                        1 -> key(KeyEvent.KEYCODE_DPAD_LEFT)
                        2 -> key(KeyEvent.KEYCODE_DPAD_UP)
                        3 -> {
                            key(KeyEvent.KEYCODE_DPAD_UP)
                            key(KeyEvent.KEYCODE_DPAD_LEFT)
                        }
                        else -> fail("No answer is focused for question " + (index + 1))
                    }
                    waitForFocus {
                        compose.onAllNodes(isFocused() and hasText(question.options.first())).fetchSemanticsNodes().isNotEmpty()
                    }
                    val correct = question.options.indexOf(question.answer)
                    // First question: pick a wrong option with the remote. Second: the correct one.
                    val target = if (index == 0) (if (correct == 0) 1 else 0) else correct
                    when (target) {
                        0 -> Unit
                        1 -> key(KeyEvent.KEYCODE_DPAD_RIGHT)
                        2 -> key(KeyEvent.KEYCODE_DPAD_DOWN)
                        3 -> {
                            key(KeyEvent.KEYCODE_DPAD_DOWN)
                            key(KeyEvent.KEYCODE_DPAD_RIGHT)
                        }
                        else -> fail("Unexpected answer index " + target + " for question " + index)
                    }
                    waitForFocus {
                        compose.onAllNodes(isFocused() and hasText(question.options[target])).fetchSemanticsNodes().isNotEmpty()
                    }
                    if (dismissDialogIfPresent()) {
                        waitForFocus {
                            compose.onAllNodes(isFocused() and hasText(question.options[target])).fetchSemanticsNodes().isNotEmpty()
                        }
                    }
                    compose.onNode(hasText(question.options[target])).assertIsFocused()
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                } catch (e: ComposeTimeoutException) {
                    val tree = try {
                        compose.onAllNodes(isRoot()).printToString()
                    } catch (diagnostic: Throwable) {
                        "Could not read Compose semantics: $diagnostic"
                    }
                    throw AssertionError(
                        "Question " + (index + 1) + " (" + question.question + ") timed out waiting for D-pad focus.\n" + tree, e
                    )
                }
            }

            waitFor("1 out of 2 correct")
            compose.onNodeWithText("Quiz by " + QuizFlowFixtures.KID).assertIsDisplayed()
            val wrongAnswer = questions.first().options[if (questions.first().options.indexOf(questions.first().answer) == 0) 1 else 0]
            captureRendered(
                "quiz-completed-held",
                listOf("1 out of 2 correct", "Quiz by " + QuizFlowFixtures.KID),
                listOf(
                    questions.last().question, "Question 2 of 2", "Questions to practise",
                    "missed", "Missed", questions.first().question,
                    QuizFlowFixtures.KID + "'s answer", "Correct answer"
                )
            )
            // The undelivered result is held on the TV, with kidName and the missed question.
            val store = com.kaushalya.interrupter.HeldResultStore(context)
            val deadline = android.os.SystemClock.uptimeMillis() + 15_000
            while (store.pending().isEmpty() && android.os.SystemClock.uptimeMillis() < deadline) Thread.sleep(100)
            val held = store.pending().single()
            val heldMessage = org.json.JSONObject(held)
            assertEquals(QuizFlowFixtures.KID, heldMessage.getString("kidName"))
            assertEquals(1, heldMessage.getInt("score"))
            assertEquals(1, heldMessage.getJSONArray("missedQuestions").length())
            assertEquals(wrongAnswer, heldMessage.getJSONArray("missedQuestions").getJSONObject(0).getString("childAnswer"))

            // The parent reopens the app: the phone's collect probe offers heldResultPort.
            val phone = java.net.ServerSocket(0)
            val received = java.util.concurrent.CompletableFuture<String>()
            Thread {
                try {
                    phone.accept().use { received.complete(it.getInputStream().bufferedReader().readLine()) }
                } catch (e: Exception) {
                    received.completeExceptionally(e)
                }
            }.apply { isDaemon = true }.start()
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", 8888), 2000)
                val probe = "{\"type\":\"TTS_CAP_CHECK\",\"mobileIp\":\"127.0.0.1\",\"heldResultPort\":" + phone.localPort + "}"
                socket.getOutputStream().write((probe + "\n").toByteArray())
                socket.getOutputStream().flush()
            }
            val delivered = received.get(15, java.util.concurrent.TimeUnit.SECONDS)
            phone.close()
            assertEquals(held, delivered)
            evidence.message("result", delivered)
            val clearDeadline = android.os.SystemClock.uptimeMillis() + 10_000
            while (store.pending().isNotEmpty() && android.os.SystemClock.uptimeMillis() < clearDeadline) Thread.sleep(100)
            assertTrue("delivered held result was not cleared", store.pending().isEmpty())
        } finally {
            support.close()
            context.getSharedPreferences(com.kaushalya.interrupter.HeldResultStore.PREFS_NAME, 0).edit().clear().commit()
            instrumentation.runOnMainSync {
                activities().filterIsInstance<MainActivity>().forEach { it.finish() }
            }
            context.stopService(Intent(context, TvServerService::class.java))
            LockPersistenceManager(context).clearLockCommand()
        }
    }
}
