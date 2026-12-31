
package com.kaushalya.interrupter.evidence

import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry

/** Waits for the emulator's System UI without stopping the System UI process. */
object SystemUiReadiness {
    // Android uses "system" for its system server, separately from System UI.
    private val ANR_WINDOW = Regex(
        """Application Not Responding: (?:com\.android\.systemui|system)(?=$|[}\s,:])"""
    )
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().toString(Charsets.UTF_8) }

    fun hasSystemUiDialog(): Boolean =
        ANR_WINDOW.containsMatchIn(shell("dumpsys -t 5 window windows"))

    @Suppress("DEPRECATION")
    fun dismissSystemUiDialog(): Boolean {
        if (!hasSystemUiDialog()) return false
        Log.w("SystemUiReadiness", "Android system or System UI isn't responding; selecting Wait to dismiss the dialog.")
        val ui = instrumentation.uiAutomation
        if (Build.VERSION.SDK_INT >= 34) ui.clearCache()
        val root = ui.rootInActiveWindow ?: return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var fallback: AccessibilityNodeInfo? = null
        var clicked = false
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.viewIdResourceName == "android:id/aerr_wait") {
                clicked = click(node)
                break
            }
            if (fallback == null && (node.text?.toString()?.trim()?.equals("Wait", ignoreCase = true) == true)) {
                fallback = node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        if (!clicked && fallback != null) clicked = click(fallback)
        return clicked
    }

    private fun click(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
        }
        return false
    }

    fun awaitReady(timeoutMs: Long = 45_000) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        var reason = "System UI did not respond"
        while (SystemClock.uptimeMillis() < end) {
            val windows = shell("dumpsys -t 5 window windows")
            if (ANR_WINDOW.containsMatchIn(windows)) {
                reason = if (ANR_WINDOW.findAll(windows).any { it.value == "Application Not Responding: system" }) {
                    "Process system isn't responding dialog is showing"
                } else {
                    "System UI isn't responding dialog is showing"
                }
                dismissSystemUiDialog()
            } else if (windows.isBlank()) {
                reason = "window manager returned no windows"
            } else if (shell("pidof com.android.systemui").trim().isEmpty()) {
                reason = "System UI process is not running"
            } else {
                val probe = shell(
                    "dumpsys -t 5 activity service com.android.systemui/.SystemUIService BootCompleteCacheImpl"
                )
                if (probe.contains("com.android.systemui/") && probe.contains("Dump took ") &&
                    !probe.contains("TIMEOUT", ignoreCase = true)) {
                    if (!hasSystemUiDialog()) {
                        shell("cmd statusbar collapse")
                        return
                    }
                }
                reason = "System UI did not complete its responsiveness check"
            }
            SystemClock.sleep(500)
        }
        throw AssertionError("System UI did not become ready after " + timeoutMs + " ms: " + reason)
    }
}
