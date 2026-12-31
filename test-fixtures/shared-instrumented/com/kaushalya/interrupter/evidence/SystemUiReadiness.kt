
package com.kaushalya.interrupter.evidence

import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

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
        ANR_WINDOW.containsMatchIn(shell("dumpsys -t 5 window windows")) || hasAccessibleAnrDialog()

    @Suppress("DEPRECATION")
    private fun hasAccessibleAnrDialog(): Boolean {
        // dumpsys can return incomplete output while the system process is unresponsive.
        // Accessibility still reports the dialog when interactive windows are retrieved.
        val windows = instrumentation.uiAutomation.windows
        var found = false
        for (window in windows) {
            try {
                when (normalizeTitle(window.title)) {
                    "Application Not Responding: system",
                    "Application Not Responding: com.android.systemui",
                    "Process system isn't responding",
                    "System UI isn't responding" -> found = true
                }
            } finally {
                window.recycle()
            }
        }
        return found
    }

    var app: String = ""
    var test: String = ""
    private val dismissals = mutableListOf<JSONObject>()

    @Synchronized
    fun recordedDismissals(): JSONArray =
        JSONArray(dismissals.map { JSONObject(it.toString()) }.toList())

    private fun normalizeTitle(value: CharSequence?): String =
        (value?.toString() ?: "")
            .replace(Regex("[\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]"), "")
            .replace('’', '\'')
            .trim()

    @Suppress("DEPRECATION")
    fun dismissSystemUiDialog(): Boolean {
        if (!hasSystemUiDialog()) return false
        val ui = instrumentation.uiAutomation
        if (Build.VERSION.SDK_INT >= 34) ui.clearCache()
        val root = ui.rootInActiveWindow ?: return false
        val context = instrumentation.targetContext
        val systemUiLabel = try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo("com.android.systemui", 0)).toString()
        } catch (_: Exception) {
            "System UI"
        }
        val titles = mapOf(
            "Process system isn't responding" to "system",
            "Application Not Responding: system" to "system",
            "System UI isn't responding" to "com.android.systemui",
            "$systemUiLabel isn't responding" to "com.android.systemui",
            "Application Not Responding: com.android.systemui" to "com.android.systemui"
        )

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var waitButton: AccessibilityNodeInfo? = null
        var fallback: AccessibilityNodeInfo? = null
        var visibleTitle: String? = null
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            when (node.viewIdResourceName) {
                "android:id/alertTitle" -> visibleTitle = normalizeTitle(node.text)
                "android:id/aerr_wait" -> if (waitButton == null) waitButton = node
            }
            if (fallback == null && (node.text?.toString()?.trim()?.equals("Wait", ignoreCase = true) == true)) {
                fallback = node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        // Only act on the active window itself. Another window may have replaced the ANR dialog.
        val window = root.window
        val windowTitle = try {
            normalizeTitle(window?.title)
        } finally {
            window?.recycle()
        }
        if (windowTitle.isNotEmpty() && windowTitle !in titles) return false
        if (visibleTitle != null && visibleTitle !in titles) return false
        val title = visibleTitle?.takeIf { it in titles } ?: windowTitle.takeIf { it in titles } ?: return false
        val process = titles.getValue(title)
        if (windowTitle.isNotEmpty() && titles[windowTitle] != process) return false
        val pkg = root.packageName?.toString()
        if (pkg == context.packageName) return false

        Log.w("SystemUiReadiness", "$title; selecting Wait to dismiss the dialog.")
        var clicked = waitButton?.let { click(it) } ?: false
        if (!clicked && fallback != null) clicked = click(fallback)
        if (clicked) recordDismissal(process, title)
        return clicked
    }

    @Synchronized
    private fun recordDismissal(process: String, title: String) {
        val selectedApp = InstrumentationRegistry.getArguments().getString("screenEvidenceApp") ?: app
        val event = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("app", selectedApp)
            .put("process", process)
            .put("title", title)
            .put("action", "Wait")
            .put("source", "instrumentation")
            .put("timestampMs", System.currentTimeMillis())
            .put("test", test)
        dismissals.add(event)

        // Persist immediately so the runner retains dismissals even if the test process stops.
        try {
            val context = instrumentation.targetContext
            val name = event.getString("id") + ".json"
            val bytes = (event.toString() + "\n").toByteArray(Charsets.UTF_8)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/study-shield-dismissals")
                }
                val uri = checkNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
                checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(bytes) }
            } else {
                val dir = File(context.getExternalFilesDir(null), "study-shield-dismissals")
                dir.mkdirs()
                File(dir, name).writeBytes(bytes)
            }
        } catch (e: Exception) {
            throw AssertionError("Could not record ANR dialog dismissal", e)
        }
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
            val accessibleDialog = if (ANR_WINDOW.containsMatchIn(windows)) false else hasAccessibleAnrDialog()
            if (ANR_WINDOW.containsMatchIn(windows) || accessibleDialog) {
                reason = if (ANR_WINDOW.findAll(windows).any { it.value == "Application Not Responding: system" }) {
                    "Process system isn't responding dialog is showing"
                } else if (accessibleDialog && !ANR_WINDOW.containsMatchIn(windows)) {
                    "An ANR dialog is showing"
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
