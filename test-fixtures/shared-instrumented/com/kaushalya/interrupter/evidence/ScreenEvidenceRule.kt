package com.kaushalya.interrupter.evidence

import android.app.Activity
import android.content.ContentValues
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Choreographer
import android.view.PixelCopy
import android.view.View
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.json.JSONArray
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Captures device screenshots only when CI or the developer selected this flow.
 * Files are held until the test finishes so a failed test is never marked as passed.
 */
class ScreenEvidenceRule(private val app: String, private val flow: String) : TestWatcher() {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private var testName = ""
    private val shots = linkedMapOf<String, ByteArray>()
    private val messages = linkedMapOf<String, String>()
    private val captures = linkedMapOf<String, JSONObject>()

    private val selected: Boolean
        get() = (args.getString("screenEvidenceFlows") ?: "")
            .split(",").map { it.trim() }.contains(flow)

    override fun starting(description: Description) {
        testName = description.className + "#" + description.methodName
        shots.clear()
        messages.clear()
        captures.clear()
        SystemUiReadiness.app = app
        SystemUiReadiness.test = testName
    }

    private fun rememberCapture(step: String, expected: List<String>? = null) {
        val meta = JSONObject()
            .put("capturedAtMs", System.currentTimeMillis())
            .put("dialogDismissals", SystemUiReadiness.recordedDismissals())
        if (expected != null) meta.put("verifiedText", JSONArray(expected))
        captures[step] = meta
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes() }
    }

    private data class ScreenText(val text: String, val packageName: String)

    @Suppress("DEPRECATION")
    private fun visibleTexts(): List<ScreenText> {
        val ui = instrumentation.uiAutomation
        if (Build.VERSION.SDK_INT >= 34) ui.clearCache()
        val result = mutableListOf<ScreenText>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        ui.rootInActiveWindow?.let { queue.add(it) }
        val windows = ui.windows
        for (window in windows) {
            window.root?.let { queue.add(it) }
            window.recycle()
        }
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val pkg = node.packageName?.toString() ?: ""
            if (node.isVisibleToUser) {
                node.text?.toString()?.let { result.add(ScreenText(it, pkg)) }
                // Heads-up notifications can expose their content as a description.
                if (pkg == "com.android.systemui") {
                    node.contentDescription?.toString()?.let { result.add(ScreenText(it, pkg)) }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return result
    }

    private fun notificationVisible(texts: List<ScreenText>): Boolean =
        texts.any {
            it.packageName == "com.android.systemui" &&
                (it.text.contains("StudyShield Block Active") ||
                    it.text.contains("Quiz in progress — StudyShield block active"))
        }

    private fun screenProblem(expected: List<String>, absent: List<String>): String? {
        val texts = visibleTexts()
        if (notificationVisible(texts)) {
            shell("cmd statusbar collapse")
            return "StudyShield notification is covering the screen"
        }
        val appTexts = texts.filter { it.packageName == instrumentation.targetContext.packageName }
            .flatMap { it.text.split("\n", ", ").plus(it.text) }.toSet()
        val missing = expected.filter { it !in appTexts }
        if (missing.isNotEmpty()) return "expected screen text is not visible: $missing"
        val old = absent.filter { it in appTexts }
        if (old.isNotEmpty()) return "previous screen text is still visible: $old"
        return null
    }

    private fun activeActivity(): Activity? {
        var activity: Activity? = null
        instrumentation.runOnMainSync {
            val resumed = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .filter { !it.isFinishing && !it.isDestroyed }
            activity = resumed.firstOrNull { it.hasWindowFocus() } ?: resumed.firstOrNull()
        }
        return activity
    }

    private fun awaitDrawnFrame(activity: Activity): Boolean {
        val committed = CountDownLatch(1)
        var observer: ViewTreeObserver? = null
        var drawListener: ViewTreeObserver.OnDrawListener? = null
        val callback = Runnable { committed.countDown() }
        try {
            instrumentation.runOnMainSync {
                val decor: View = activity.window.decorView
                val tree = decor.viewTreeObserver
                observer = tree
                if (Build.VERSION.SDK_INT >= 29 && decor.isHardwareAccelerated) {
                    tree.registerFrameCommitCallback(callback)
                } else {
                    val listener = ViewTreeObserver.OnDrawListener { committed.countDown() }
                    drawListener = listener
                    tree.addOnDrawListener(listener)
                }
                fun redraw(view: View) {
                    view.invalidate()
                    if (view is android.view.ViewGroup) {
                        for (i in 0 until view.childCount) redraw(view.getChildAt(i))
                    }
                }
                redraw(decor)
                decor.postInvalidateOnAnimation()
            }
            if (!committed.await(2, TimeUnit.SECONDS)) return false
            // Let the following display frame pass before reading the composed screen.
            val next = CountDownLatch(1)
            instrumentation.runOnMainSync {
                Choreographer.getInstance().postFrameCallback {
                    Choreographer.getInstance().postFrameCallback { next.countDown() }
                }
            }
            return next.await(2, TimeUnit.SECONDS)
        } finally {
            instrumentation.runOnMainSync {
                val tree = observer
                if (tree != null && tree.isAlive) {
                    if (Build.VERSION.SDK_INT >= 29 && drawListener == null) {
                        tree.unregisterFrameCommitCallback(callback)
                    }
                    drawListener?.let { tree.removeOnDrawListener(it) }
                }
            }
        }
    }

    private fun copyAppWindow(activity: Activity): Bitmap? {
        if (Build.VERSION.SDK_INT < 26) return null
        var bitmap: Bitmap? = null
        val done = CountDownLatch(1)
        var success = false
        instrumentation.runOnMainSync {
            val view = activity.window.decorView
            if (view.width > 0 && view.height > 0) {
                val target = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                bitmap = target
                PixelCopy.request(activity.window, target, { result ->
                    success = result == PixelCopy.SUCCESS
                    done.countDown()
                }, Handler(Looper.getMainLooper()))
            } else {
                done.countDown()
            }
        }
        if (!done.await(2, TimeUnit.SECONDS)) return null
        if (!success) {
            bitmap?.recycle()
            return null
        }
        return bitmap
    }

    /** Device positions of the expected text, in both the app window and the display. */
    data class TextRegion(val window: RectF, val screenX: Float, val screenY: Float)

    private fun pixelsMatch(screen: Bitmap, window: Bitmap, regions: List<TextRegion>): Boolean {
        if (regions.isEmpty()) return false
        for (region in regions) {
            val w = region.window
            var count = 0
            var mismatches = 0
            var minimum = 255
            var maximum = 0
            val samplesX = 48
            val samplesY = 12
            for (iy in 0 until samplesY) {
                for (ix in 0 until samplesX) {
                    val fx = (ix + 0.5f) / samplesX
                    val fy = (iy + 0.5f) / samplesY
                    val wx = (w.left + fx * w.width()).toInt()
                    val wy = (w.top + fy * w.height()).toInt()
                    val sx = (region.screenX + fx * w.width()).toInt()
                    val sy = (region.screenY + fy * w.height()).toInt()
                    if (wx !in 0 until window.width || wy !in 0 until window.height ||
                        sx !in 0 until screen.width || sy !in 0 until screen.height) continue
                    val a = window.getPixel(wx, wy)
                    val b = screen.getPixel(sx, sy)
                    val ar = android.graphics.Color.red(a)
                    val ag = android.graphics.Color.green(a)
                    val ab = android.graphics.Color.blue(a)
                    val luminance = (ar + ag + ab) / 3
                    minimum = minOf(minimum, luminance)
                    maximum = maxOf(maximum, luminance)
                    val difference = maxOf(
                        kotlin.math.abs(ar - android.graphics.Color.red(b)),
                        kotlin.math.abs(ag - android.graphics.Color.green(b)),
                        kotlin.math.abs(ab - android.graphics.Color.blue(b))
                    )
                    if (difference > 40) mismatches++
                    count++
                }
            }
            if (count == 0 || maximum - minimum < 40 || mismatches > count / 10) return false
        }
        return true
    }

    fun captureVerified(
        step: String,
        expected: List<String>,
        absent: List<String>,
        composeRegions: () -> List<TextRegion>?
    ) {
        if (!selected) return
        val ui = instrumentation.uiAutomation
        val info = ui.serviceInfo
        val originalFlags = info?.flags
        try {
            if (info != null) {
                info.flags = info.flags or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                ui.serviceInfo = info
            }
            captureVerifiedScreen(step, expected, absent, composeRegions)
        } finally {
            if (info != null && originalFlags != null) {
                info.flags = originalFlags
                ui.serviceInfo = info
            }
        }
    }

    private fun captureVerifiedScreen(
        step: String,
        expected: List<String>,
        absent: List<String>,
        composeRegions: () -> List<TextRegion>?
    ) {
        val deadline = CaptureDeadline({ SystemClock.uptimeMillis() })
        var problem = "screen was not ready"
        fun recoverDialogIfPresent() {
            if (SystemUiReadiness.hasSystemUiDialog()) {
                android.util.Log.w("ScreenEvidenceRule", "Waiting for ANR dialog before capturing $flow/$step")
                deadline.recover { timeout -> SystemUiReadiness.awaitReady(timeout) }
                shell("cmd statusbar collapse")
            }
        }
        recoverDialogIfPresent()
        shell("cmd statusbar collapse")
        while (!deadline.expired()) {
            recoverDialogIfPresent()
            val before = composeRegions()
            val activity = activeActivity()
            if (before == null || activity == null) {
                problem = "Compose has not displayed the expected screen: $expected"
            } else if (!awaitDrawnFrame(activity)) {
                problem = "the app did not draw a frame"
            } else {
                val beforeProblem = screenProblem(expected, absent)
                if (beforeProblem != null) {
                    problem = beforeProblem
                } else {
                    val window = copyAppWindow(activity)
                    if (window == null) {
                        problem = "the app window could not be read"
                    } else {
                        var screen: Bitmap? = null
                        var readable: Bitmap? = null
                        try {
                            val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) {
                                "Device did not return a screenshot for $flow/$step"
                            }
                            screen = bitmap
                            readable = if (Build.VERSION.SDK_INT >= 26 && bitmap.config == Bitmap.Config.HARDWARE) {
                                bitmap.copy(Bitmap.Config.ARGB_8888, false)
                            } else bitmap
                            val afterProblem = screenProblem(expected, absent)
                            val after = composeRegions()
                            if (afterProblem != null) {
                                problem = afterProblem
                            } else if (after == null || after != before) {
                                problem = "the expected screen changed during capture"
                            } else if (SystemUiReadiness.hasSystemUiDialog()) {
                                problem = "an ANR dialog appeared during capture"
                            } else if (!pixelsMatch(readable!!, window, before)) {
                                problem = "the screenshot did not show the rendered expected text"
                            } else {
                                val bytes = ByteArrayOutputStream()
                                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                                rememberCapture(step, expected)
                                shots[step] = bytes.toByteArray()
                                return
                            }
                        } finally {
                            if (readable !== screen) readable?.recycle()
                            screen?.recycle()
                            window.recycle()
                        }
                    }
                }
            }
            // A dialog can return during an attempt, including the attempt that reaches
            // the deadline. Dismiss it before deciding whether capture may retry.
            recoverDialogIfPresent()
            // Retry only after an unsuccessful check.
            if (!deadline.expired()) SystemClock.sleep(100)
        }
        throw AssertionError("Could not capture $flow/$step: $problem")
    }

    fun capture(step: String) {
        if (!selected) return
        if (step != "failure") SystemUiReadiness.awaitReady()
        instrumentation.waitForIdleSync()
        // Allow dialog and window animations to finish before taking the screen.
        Thread.sleep(500)
        if (step != "failure" && SystemUiReadiness.hasSystemUiDialog()) {
            SystemUiReadiness.awaitReady()
            instrumentation.waitForIdleSync()
            Thread.sleep(500)
        }
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) {
            "Device did not return a screenshot for $flow/$step"
        }
        val bytes = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        bitmap.recycle()
        rememberCapture(step)
        shots[step] = bytes.toByteArray()
    }

    fun message(kind: String, json: String) {
        if (selected) messages[kind] = json
    }

    override fun failed(e: Throwable, description: Description) {
        if (!selected) return
        if (shots.isEmpty()) {
            try { capture("failure") } catch (_: Throwable) { }
        }
        flush("failed")
    }

    override fun succeeded(description: Description) {
        if (selected) flush("passed")
    }

    private fun flush(status: String) {
        val commit = args.getString("screenEvidenceCommit") ?: "local"
        for ((step, bytes) in shots) {
            val stem = flow + "__" + app + "__" + step
            save(flow, "$stem.png", bytes)
            val meta = JSONObject()
                .put("flow", flow)
                .put("app", app)
                .put("commit", commit)
                .put("test", testName)
                .put("step", step)
                .put("source", "device")
                .put("testStatus", status)
            captures[step]?.let { capture ->
                for (key in capture.keys()) meta.put(key, capture.get(key))
            }
            save(flow, "$stem.json", meta.toString(2).toByteArray())
        }
        for ((kind, json) in messages) {
            save(flow, "$kind.json", json.toByteArray())
        }
        shots.clear()
        messages.clear()
        captures.clear()
    }

    private fun save(flow: String, name: String, bytes: ByteArray) {
        val additional = args.getString("additionalTestOutputDir")
        if (!additional.isNullOrEmpty()) {
            val dir = File(additional, "screen-evidence/$flow")
            check(dir.isDirectory || dir.mkdirs()) { "Cannot create $dir" }
            File(dir, name).writeBytes(bytes)
        }

        // Downloads survive the uninstall that Gradle performs after connected tests.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val context = instrumentation.targetContext
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE,
                    if (name.endsWith(".png")) "image/png" else "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/study-shield-evidence/$app/$flow")
            }
            val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)) {
                "Cannot store test evidence $name"
            }
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
        } else if (additional.isNullOrEmpty()) {
            val base = checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
            val dir = File(base, "screen-evidence/$flow")
            dir.mkdirs()
            File(dir, name).writeBytes(bytes)
        }
    }
}
