package com.kaushalya.interrupter.evidence

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import com.kaushalya.interrupter.data.InterruptionCommand
import com.kaushalya.interrupter.data.QuizResult
import com.kaushalya.interrupter.data.SessionManager
import com.kaushalya.interrupter.data.StudyRepository
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * FEAT-1798759301002: mobile-only held-result flow. The phone sends a quiz, its one-shot result
 * listener is closed (the app was killed or left the network), and later the parent reopens the
 * app: the phone asks the TV for held results and the TV delivers one, twice. Shared by the
 * Robolectric replay and the instrumented screen-evidence test.
 */
class HeldResultsMobileScenario(private val compose: ComposeContentTestRule) {
    private val base = MissedQuestionsEvidenceScenario(compose)
    private val json = Json { ignoreUnknownKeys = true }
    private var tv: ServerSocket? = null
    private val commands = java.util.concurrent.CopyOnWriteArrayList<String>()

    fun start() {
        base.start()
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 8888))
        }
        tv = socket
        Thread {
            try {
                while (!socket.isClosed) {
                    socket.accept().use { c -> c.getInputStream().bufferedReader().readLine()?.let { commands.add(it) } }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
    }

    private fun decoded() = commands.map { json.decodeFromString<InterruptionCommand>(it) }

    /** Parent sends a quiz for Rohan; the TV stub receives it. Then the phone stops listening. */
    fun sendQuizAndStopListening() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val command = InterruptionCommand(type = "MCQ", contentName = QuizFlowFixtures.QUIZ,
            category = "Science", kidName = QuizFlowFixtures.KID)
        assertTrue(kotlinx.coroutines.runBlocking { StudyRepository.getInstance(app).sendCommand("127.0.0.1", command) }.isSuccess)
        compose.waitUntil(15_000) { commands.isNotEmpty() }
        val sent = decoded().last()
        assertEquals(QuizFlowFixtures.KID, sent.kidName)
        assertTrue("quiz send did not offer heldResultPort", (sent.heldResultPort ?: 0) > 0)
        // The phone is not listening when the child finishes: close the one-shot callback listener.
        closeCallbackListener(app, checkNotNull(sent.resultCallbackPort))
        SessionManager(repositoryContext(app)).lastTvIp = "127.0.0.1"
    }

    private fun repositoryContext(app: android.app.Application): android.content.Context =
        StudyRepository::class.java.getDeclaredField("context").apply { isAccessible = true }
            .get(StudyRepository.getInstance(app)) as android.content.Context

    private fun closeCallbackListener(app: android.app.Application, port: Int) {
        val repository = StudyRepository.getInstance(app)
        val field = StudyRepository::class.java.getDeclaredField("resultCallbackSocket").apply { isAccessible = true }
        val socket = field.get(repository) as? ServerSocket
        if (socket != null && socket.localPort == port) socket.close()
    }

    /** Parent reopens the app: one collect probe carrying heldResultPort and no resultCallbackPort. */
    fun reopenAndCollect(): Int {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val before = commands.size
        assertTrue(kotlinx.coroutines.runBlocking { StudyRepository.getInstance(app).collectHeldResults() })
        compose.waitUntil(15_000) { commands.size > before }
        val probe = decoded().last()
        assertEquals("TTS_CAP_CHECK", probe.type)
        assertNull(probe.resultCallbackPort)
        return checkNotNull(probe.heldResultPort)
    }

    /** The TV delivers the held result to the port from the probe. */
    fun deliverHeld(port: Int, line: String) {
        Socket("127.0.0.1", port).use {
            it.getOutputStream().write((line.replace("\n", "") + "\n").toByteArray())
            it.getOutputStream().flush()
        }
    }

    fun waitForResults(count: Int) {
        compose.waitUntil(15_000) { base.savedResults().size >= count }
    }

    fun savedResults(): List<QuizResult> = base.savedResults()

    fun waitForText(text: String) {
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @androidx.compose.runtime.Composable
    fun ResultsContent() = base.ResultsContent()

    fun openResult(scoreSummary: String) = base.openResult(scoreSummary)

    fun assertShown(text: String) = base.assertShown(text)

    fun close() {
        tv?.close()
        tv = null
        base.close()
    }
}
