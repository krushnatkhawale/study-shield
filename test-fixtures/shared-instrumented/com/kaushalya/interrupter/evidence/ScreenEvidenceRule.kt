package com.kaushalya.interrupter.evidence

import android.content.ContentValues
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

    private val selected: Boolean
        get() = (args.getString("screenEvidenceFlows") ?: "")
            .split(",").map { it.trim() }.contains(flow)

    override fun starting(description: Description) {
        testName = description.className + "#" + description.methodName
        shots.clear()
        messages.clear()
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
            save(flow, "$stem.json", meta.toString(2).toByteArray())
        }
        for ((kind, json) in messages) {
            save(flow, "$kind.json", json.toByteArray())
        }
        shots.clear()
        messages.clear()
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
