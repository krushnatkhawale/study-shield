package com.kaushalya.interrupter.evidence

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.kaushalya.interrupter.*
import com.kaushalya.interrupter.ui.theme.InterrupterTheme
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * FEAT-1798759301002: the TV holds a quiz result it could not deliver and sends held results only
 * when a phone connects with heldResultPort. Real local sockets, Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [TestShadowNsdManager::class], qualifiers = "w1280dp-h720dp-land-television")
class TvHeldResultsTest {
    @get:Rule val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val persistence = LockPersistenceManager(app)
    private val json = Json { ignoreUnknownKeys = true }
    private var controller: ServiceController<TvServerService>? = null
    private val servers = mutableListOf<ServerSocket>()
    private val supports = mutableListOf<TvQuizSupport>()

    private fun prefs() = app.getSharedPreferences(HeldResultStore.PREFS_NAME, 0)

    @Before
    fun clearHeld() {
        prefs().edit().clear().commit()
    }

    @After
    fun cleanUp() {
        supports.forEach { it.close() }
        servers.forEach { it.close() }
        stopService()
        persistence.clearLockCommand()
        prefs().edit().clear().commit()
    }

    private fun startService() {
        controller = Robolectric.buildService(TvServerService::class.java).create()
        controller!!.get().onStartCommand(Intent(app, TvServerService::class.java), 0, 1)
    }

    private fun stopService() {
        val c = controller ?: return
        controller = null
        c.destroy()
        val field = TvServerService::class.java.getDeclaredField("serverSocket").apply { isAccessible = true }
        (field.get(c.get()) as? ServerSocket)?.close()
    }

    private fun nextActivity(timeoutMs: Long = 5000): Intent? {
        val deadline = System.currentTimeMillis() + timeoutMs
        do {
            val intent = shadowOf(app).nextStartedActivity
            if (intent != null) return intent
            Thread.sleep(50)
        } while (System.currentTimeMillis() < deadline)
        return null
    }

    private fun waitFor(timeoutMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    private fun heldLines(): List<String> = HeldResultStore(app).pending()

    /** A phone port that accepts repeated connections and records every line it receives. */
    private inner class PhonePort {
        val server = ServerSocket(0).also { servers.add(it) }
        val lines = CopyOnWriteArrayList<String>()
        val connections = java.util.concurrent.atomic.AtomicInteger()
        init {
            Thread {
                try {
                    while (!server.isClosed) {
                        val client = server.accept()
                        connections.incrementAndGet()
                        Thread {
                            client.use {
                                val reader = it.getInputStream().bufferedReader()
                                while (true) lines.add(reader.readLine() ?: break)
                            }
                        }.apply { isDaemon = true }.start()
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true }.start()
        }
        val port get() = server.localPort
    }

    /** A port nothing listens on. */
    private fun closedPort(): Int = ServerSocket(0).use { it.localPort }

    private fun sendRaw(data: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", 8888), 1000)
                    socket.getOutputStream().write((data.replace("\n", "") + "\n").toByteArray())
                    socket.getOutputStream().flush()
                }
                return
            } catch (e: java.net.ConnectException) {
                if (System.currentTimeMillis() >= deadline) throw e
                Thread.sleep(100)
            }
        }
    }

    private fun command(type: String, heldPort: Int?, ip: String? = "127.0.0.1") = Json.encodeToString(
        InterruptionCommand(type = type, mobileIp = ip, heldResultPort = heldPort, sentAt = System.currentTimeMillis())
    )

    // ---- completion screen ----

    private class Shown(val mobileIp: String?, val port: Int)

    private var shown by mutableStateOf<Shown?>(null)
    private var exitCount = 0

    private fun showResults(mobileIp: String?, port: Int) {
        val next = Shown(mobileIp, port)
        if (shown == null) {
            shown = next
            compose.setContent {
                InterrupterTheme {
                    val current = shown!!
                    QuizResultsScreen(
                        score = 1, total = 3,
                        contentName = QuizFlowFixtures.QUIZ, category = "Science",
                        mobileIp = current.mobileIp, callbackPort = current.port,
                        kidName = QuizFlowFixtures.KID,
                        onExit = { exitCount++ },
                        missedQuestions = json.decodeFromString<QuizResultMessage>(QuizFlowFixtures.read("result-missed.json")).missedQuestions
                    )
                }
            }
        } else {
            shown = next
        }
    }

    private fun assertHeldMatchesScreen(line: String) {
        val message = json.decodeFromString<QuizResultMessage>(line)
        assertEquals(QuizFlowFixtures.KID, message.kidName)
        assertEquals(1, message.score)
        assertEquals(3, message.totalQuestions)
        assertEquals(QuizFlowFixtures.QUIZ, message.contentName)
        assertEquals(2, message.missedQuestions!!.size)
        assertEquals("पश्चिम", message.missedQuestions!![1].childAnswer)
    }

    @Test
    fun failedSendHoldsTheExactJsonIncludingKidNameAndMissedQuestions() {
        showResults("127.0.0.1", closedPort())
        assertTrue("result was not held", waitFor { heldLines().size == 1 })
        val line = heldLines().single()
        assertHeldMatchesScreen(line)
        // Stored as the serialized message, so a resend is byte-for-byte the same line.
        val message = json.decodeFromString<QuizResultMessage>(line)
        assertEquals(Json.encodeToString(QuizResultMessage.serializer(), message), line)
        compose.onNodeWithText("1 out of 3 correct").assertIsDisplayed()
    }

    @Test
    fun missingCallbackHoldsTheResult() {
        showResults(null, 0)
        assertTrue("replayed quiz result was not held", waitFor { heldLines().size == 1 })
        assertHeldMatchesScreen(heldLines().single())
    }

    @Test
    fun successfulSendHoldsNothing() {
        val phone = PhonePort()
        showResults("127.0.0.1", phone.port)
        assertTrue(waitFor { phone.lines.size == 1 })
        assertHeldMatchesScreen(phone.lines.single())
        Thread.sleep(500)
        assertTrue(heldLines().isEmpty())
    }

    @Test
    fun unreachablePhoneTimesOutAndResultIsHeld() {
        // 192.0.2.1 is TEST-NET-1 and is not routed, so the connect waits for its timeout.
        val started = System.currentTimeMillis()
        showResults("192.0.2.1", 9)
        assertTrue("unreachable phone did not lead to a held result", waitFor(15_000) { heldLines().size == 1 })
        val elapsed = System.currentTimeMillis() - started
        assertTrue("connect gave up too early: ${elapsed} ms", elapsed >= HeldResultDelivery.CONNECT_TIMEOUT_MS - 500)
        assertTrue("connect did not time out: ${elapsed} ms", elapsed < 10_000)
        assertHeldMatchesScreen(heldLines().single())
    }

    // ---- collecting held results ----

    private fun holdSample(kid: String = QuizFlowFixtures.KID, completedAt: Long = 1760000060000L): String {
        val line = QuizFlowFixtures.read("result-missed.json").replace("\n", "").replace(" ", "")
            .replace("\"kidName\":\"TestKidRohan\"", "\"kidName\":\"${kid}\"")
            .replace("\"completedAt\":1760000060000", "\"completedAt\":${completedAt}")
        HeldResultStore(app).hold(line)
        return line
    }

    @Test
    fun collectOnEachCommandTypeSendsHeldResultsOldestFirstAndClearsThem() {
        startService()
        for (type in listOf("TTS_CAP_CHECK", "MCQ", "TIMER", "UNLOCK")) {
            val first = holdSample(completedAt = 1760000060001L)
            val second = holdSample(QuizFlowFixtures.OTHER_KID, completedAt = 1760000060002L)
            val phone = PhonePort()
            sendRaw(command(type, phone.port))
            assertTrue("${type}: held results not delivered", waitFor { phone.lines.size == 2 })
            assertEquals(listOf(first, second), phone.lines.toList())
            assertEquals(QuizFlowFixtures.KID, json.decodeFromString<QuizResultMessage>(phone.lines[0]).kidName)
            assertEquals(QuizFlowFixtures.OTHER_KID, json.decodeFromString<QuizResultMessage>(phone.lines[1]).kidName)
            assertTrue("${type}: delivered results not cleared", waitFor { heldLines().isEmpty() })
        }
    }

    @Test
    fun failedCollectKeepsHeldResultsUntilTheNextConnection() {
        startService()
        val line = holdSample()
        sendRaw(command("TTS_CAP_CHECK", closedPort()))
        Thread.sleep(4_000)
        assertEquals(listOf(line), heldLines())

        val phone = PhonePort()
        sendRaw(command("TTS_CAP_CHECK", phone.port))
        assertTrue(waitFor { phone.lines.size == 1 })
        assertEquals(line, phone.lines.single())
        assertTrue(waitFor { heldLines().isEmpty() })
    }

    @Test
    fun commandWithoutHeldResultPortOrFromOlderPhoneSendsNothing() {
        startService()
        val line = holdSample()
        val phone = PhonePort()
        sendRaw(command("TTS_CAP_CHECK", null))
        sendRaw(command("UNLOCK", 0))
        sendRaw(command("TTS_CAP_CHECK", phone.port, ip = null))
        Thread.sleep(1_500)
        assertEquals(0, phone.connections.get())
        assertEquals(listOf(line), heldLines())
    }

    @Test
    fun heldResultsGoOnlyToTheConnectingCommandsAddress() {
        startService()
        holdSample()
        val stale = PhonePort()
        // A saved quiz with an old callback address must not receive held results.
        persistence.saveLockCommand(
            json.decodeFromString<InterruptionCommand>(QuizFlowFixtures.read("command.json"))
                .copy(resultCallbackPort = stale.port, sentAt = System.currentTimeMillis())
        )
        val phone = PhonePort()
        sendRaw(command("TTS_CAP_CHECK", phone.port))
        assertTrue(waitFor { phone.lines.size == 1 })
        Thread.sleep(500)
        assertEquals(0, stale.connections.get())
    }

    // ---- limits: at most 3 held, none older than 30 days ----

    private val day = 24L * 60L * 60L * 1000L

    @Test
    fun fourthHeldResultDropsTheOldest() {
        val store = HeldResultStore(app)
        (1..4).forEach { store.hold("line-${it}") }
        assertEquals(listOf("line-2", "line-3", "line-4"), store.pending())
        store.hold("line-5")
        assertEquals(listOf("line-3", "line-4", "line-5"), HeldResultStore(app).pending())
    }

    @Test
    fun resultsOlderThanThirtyDaysAreDroppedAtTheNextHoldOrConnection() {
        var now = 1_800_000_000_000L
        val store = HeldResultStore(app) { now }
        store.hold("old")
        now += 30 * day
        // Exactly 30 days old is not older than 30 days, so it is kept.
        assertEquals(listOf("old"), store.pending())
        now += 1
        // Older than 30 days: dropped when a phone connects (pending) ...
        assertTrue(store.pending().isEmpty())

        store.hold("old-again")
        now += 30 * day + 1
        // ... and when a new result is held.
        store.hold("fresh")
        assertEquals(listOf("fresh"), store.pending())
    }

    @Test
    fun corruptStoredListIsTreatedAsEmpty() {
        prefs().edit().putString(HeldResultStore.KEY, "{not a list").commit()
        assertTrue(HeldResultStore(app).pending().isEmpty())
        HeldResultStore(app).hold("line")
        assertEquals(listOf("line"), HeldResultStore(app).pending())
    }

    @Test
    fun heldResultsSurviveRecreatingTheStore() {
        HeldResultStore(app).hold("kept")
        assertEquals(listOf("kept"), HeldResultStore(app).pending())
        HeldResultStore(app).removeDelivered(listOf("kept"))
        assertTrue(HeldResultStore(app).pending().isEmpty())
    }

    @Test
    fun replayStillRemovesOldCallbackAndKeepsHeldResults() {
        val s = TvQuizSupport().also { supports.add(it) }
        persistence.clearLockCommand()
        while (shadowOf(app).nextStartedActivity != null) { }
        val held = holdSample()
        persistence.saveLockCommand(s.command.copy(heldResultPort = 9999))
        startService()
        val replay = checkNotNull(nextActivity())
        assertNull(replay.getStringExtra("MOBILE_IP"))
        assertEquals(0, replay.getIntExtra("RESULT_CALLBACK_PORT", -1))
        assertEquals(QuizFlowFixtures.KID, replay.getStringExtra("KID_NAME"))
        assertEquals(listOf(held), heldLines())
    }

    // ---- replay of the device scenario: child finishes while the phone is not listening ----

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun childFinishesWhilePhoneIsNotListeningAndHeldResultArrivesWhenPhoneReconnects() {
        persistence.clearLockCommand()
        while (shadowOf(app).nextStartedActivity != null) { }
        startService()
        // The phone sent the quiz, then stopped listening: its callback port is closed.
        val s = TvQuizSupport().also { supports.add(it) }
        s.close()
        s.send()
        val intent = checkNotNull(nextActivity()) { "TV service did not launch the quiz" }
        val questions = intent.questions()
        compose.setContent {
            InterrupterTheme {
                MainContent(
                    type = intent.getStringExtra("COMMAND_TYPE"), message = null, ip = "127.0.0.1",
                    deviceName = "Synthetic TV", countdown = 10, questionsList = questions,
                    contentName = intent.getStringExtra("CONTENT_NAME"), category = intent.getStringExtra("CATEGORY"),
                    duration = intent.getLongExtra("DURATION", 0),
                    mobileIp = intent.getStringExtra("MOBILE_IP"),
                    resultCallbackPort = intent.getIntExtra("RESULT_CALLBACK_PORT", 0),
                    kidName = intent.getStringExtra("KID_NAME"),
                    revealReadLock = false, autoDictation = false, fastAnswerThresholdMs = 1500,
                    textToSpeech = null, onWrongAnswer = {}, onExitQuiz = {}, isPaused = false, onTogglePause = {}
                )
            }
        }
        questions.forEachIndexed { index, question ->
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(question.question)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasText(question.options.first())).performSemanticsAction(
                androidx.compose.ui.semantics.SemanticsActions.RequestFocus
            )
            compose.waitUntil(10_000) {
                compose.onAllNodes(isFocused() and hasText(question.options.first())).fetchSemanticsNodes().isNotEmpty()
            }
            // First question wrong, second correct: the held result keeps the missed question.
            val target = if (index == 0) question.options.first { it != question.answer } else question.answer
            val from = question.options.first()
            moveFocus(from, target, question.options)
            compose.onNode(hasText(target)).assertIsFocused()
            compose.onNode(isFocused()).performKeyInput { pressKey(androidx.compose.ui.input.key.Key.DirectionCenter) }
        }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("1 out of 2 correct")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Quiz by " + QuizFlowFixtures.KID).assertIsDisplayed()
        assertTrue("result was not held", waitFor { heldLines().size == 1 })
        val held = heldLines().single()
        val heldMessage = json.decodeFromString<QuizResultMessage>(held)
        assertEquals(QuizFlowFixtures.KID, heldMessage.kidName)
        assertEquals(1, heldMessage.missedQuestions!!.size)

        // TV restart: the store is read again from disk and still has the result.
        assertEquals(listOf(held), HeldResultStore(app).pending())

        // The parent reopens the app; the phone sends the collect probe.
        val phone = PhonePort()
        sendRaw(command("TTS_CAP_CHECK", phone.port))
        assertTrue(waitFor { phone.lines.size == 1 })
        assertEquals(held, phone.lines.single())
        assertTrue(waitFor { heldLines().isEmpty() })
    }

    @OptIn(ExperimentalTestApi::class)
    private fun moveFocus(from: String, to: String, options: List<String>) {
        val a = options.indexOf(from)
        val b = options.indexOf(to)
        if (a == b) return
        // Options are laid out two per row: 0 1 / 2 3.
        if ((a < 2) != (b < 2)) compose.onNode(isFocused()).performKeyInput { pressKey(androidx.compose.ui.input.key.Key.DirectionDown) }
        if ((a % 2) != (b % 2)) {
            val key = if (b % 2 == 1) androidx.compose.ui.input.key.Key.DirectionRight else androidx.compose.ui.input.key.Key.DirectionLeft
            compose.onNode(isFocused()).performKeyInput { pressKey(key) }
        }
    }

    private fun Intent.questions(): List<QuizQuestion> = json.decodeFromString(
        kotlinx.serialization.builtins.ListSerializer(QuizQuestion.serializer()), getStringExtra("QUESTIONS_JSON")!!
    )
}
