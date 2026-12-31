package com.kaushalya.interrupter.evidence

import android.app.Application
import android.content.Intent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.kaushalya.interrupter.*
import com.kaushalya.interrupter.ui.theme.InterrupterTheme
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.builtins.ListSerializer
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [TestShadowNsdManager::class], qualifiers = "w1280dp-h720dp-land-television")
class TvQuizProtocolTest {
    @get:Rule val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val persistence = LockPersistenceManager(app)
    private var controller: ServiceController<TvServerService>? = null
    private var support: TvQuizSupport? = null
    private val json = Json { ignoreUnknownKeys = true }

    @After
    fun cleanUp() {
        try {
            support?.close()
        } finally {
            stopService()
            persistence.clearLockCommand()
        }
    }

    private fun startService() {
        controller = Robolectric.buildService(TvServerService::class.java).create()
        controller!!.get().onStartCommand(Intent(app, TvServerService::class.java), 0, 1)
    }

    private fun stopService() {
        val c = controller ?: return
        controller = null
        c.destroy()
        val field = TvServerService::class.java.getDeclaredField("serverSocket").apply {
            isAccessible = true
        }
        val socket = field.get(c.get()) as? java.net.ServerSocket
        socket?.close()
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

    private fun support(): TvQuizSupport {
        persistence.clearLockCommand()
        val s = TvQuizSupport()
        support = s
        while (shadowOf(app).nextStartedActivity != null) { }
        return s
    }

    @Test
    fun tvDecodesMobileCommandAndEncodesMatchingResult() {
        val command = json.decodeFromString<InterruptionCommand>(QuizFlowFixtures.read("command.json"))
        assertEquals(QuizFlowFixtures.KID, command.kidName)
        assertEquals("MCQ", command.type)
        assertEquals(2, command.questions!!.size)
        assertEquals("127.0.0.1", command.mobileIp)
        assertEquals(9000, command.resultCallbackPort)

        val result = QuizResultMessage(
            score = 2,
            totalQuestions = command.questions.size,
            contentName = command.contentName,
            category = command.category,
            completedAt = 1760000060000L,
            kidName = command.kidName
        )
        val fixture = json.decodeFromString<QuizResultMessage>(QuizFlowFixtures.read("result.json"))
        assertEquals(fixture, result)
        assertEquals(fixture, json.decodeFromString<QuizResultMessage>(Json.encodeToString(result)))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun socketCommandPlaysWithDpadAndReturnsResultForSameChild() {
        val s = support()
        startService()
        s.send()
        val intent = checkNotNull(nextActivity()) { "TV service did not launch the quiz" }
        s.assertIntent(intent)
        assertEquals(QuizFlowFixtures.KID, persistence.getSavedLockCommand()?.kidName)

        val questions = json.decodeFromString(
            ListSerializer(QuizQuestion.serializer()), intent.getStringExtra("QUESTIONS_JSON")!!
        )
        compose.setContent {
            InterrupterTheme {
                MainContent(
                    type = intent.getStringExtra("COMMAND_TYPE"),
                    message = intent.getStringExtra("MESSAGE"),
                    ip = "127.0.0.1",
                    deviceName = "Synthetic TV",
                    countdown = 10,
                    questionsList = questions,
                    contentName = intent.getStringExtra("CONTENT_NAME"),
                    category = intent.getStringExtra("CATEGORY"),
                    duration = intent.getLongExtra("DURATION", 0),
                    mobileIp = intent.getStringExtra("MOBILE_IP"),
                    resultCallbackPort = intent.getIntExtra("RESULT_CALLBACK_PORT", 0),
                    kidName = intent.getStringExtra("KID_NAME"),
                    revealReadLock = intent.getBooleanExtra("REVEAL_READ_LOCK", false),
                    autoDictation = intent.getBooleanExtra("AUTO_DICTATION", false),
                    fastAnswerThresholdMs = intent.getLongExtra("FAST_ANSWER_THRESHOLD_MS", 1500),
                    textToSpeech = null,
                    onWrongAnswer = { fail("Correct D-pad answer was marked wrong") },
                    onExitQuiz = {},
                    isPaused = false,
                    onTogglePause = {}
                )
            }
        }

        questions.forEach { question ->
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText(question.question)).fetchSemanticsNodes().isNotEmpty()
            }
            // Robolectric starts in touch mode. Give the first answer keyboard focus
            // before sending remote-control keys.
            compose.onNode(hasText(question.options.first())).performSemanticsAction(
                androidx.compose.ui.semantics.SemanticsActions.RequestFocus
            )
            compose.waitUntil(10_000) {
                compose.onAllNodes(isFocused() and hasText(question.options.first()))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            if (question.options.indexOf(question.answer) == 1) {
                compose.onNode(isFocused()).performKeyInput { pressKey(Key.DirectionRight) }
            }
            compose.onNode(hasText(question.answer)).assertIsFocused()
            compose.onNode(isFocused()).performKeyInput { pressKey(Key.DirectionCenter) }
        }

        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("2 out of 2 correct")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Quiz by " + QuizFlowFixtures.KID).assertIsDisplayed()
        s.awaitResult()
    }

    @Test
    fun malformedAndStaleCommandsAreIgnored() {
        val s = support()
        startService()
        s.send("{not valid json")
        s.send(Json.encodeToString(s.command.copy(sentAt = System.currentTimeMillis() - 11L * 60L * 1000L)))

        // A subsequent valid command proves the service continued after both rejections.
        s.send(Json.encodeToString(s.command.copy(kidName = QuizFlowFixtures.OTHER_KID)))
        val intent = checkNotNull(nextActivity())
        assertEquals(QuizFlowFixtures.OTHER_KID, intent.getStringExtra("KID_NAME"))
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(QuizFlowFixtures.OTHER_KID, persistence.getSavedLockCommand()?.kidName)
    }

    @Test
    fun replayRemovesOldCallbackAndStaleSavedLockIsCleared() {
        val s = support()
        persistence.saveLockCommand(s.command)
        startService()
        val replay = checkNotNull(nextActivity())
        assertEquals(QuizFlowFixtures.KID, replay.getStringExtra("KID_NAME"))
        assertNull(replay.getStringExtra("MOBILE_IP"))
        assertEquals(0, replay.getIntExtra("RESULT_CALLBACK_PORT", -1))
        stopService()

        persistence.saveLockCommand(
            s.command.copy(sentAt = System.currentTimeMillis() - 11L * 60L * 1000L)
        )
        startService()
        assertNull(persistence.getSavedLockCommand())
        assertNull(shadowOf(app).nextStartedActivity)

        s.send(Json.encodeToString(InterruptionCommand(type = "UNLOCK")))
        val unlock = checkNotNull(nextActivity())
        assertEquals("UNLOCK", unlock.getStringExtra("COMMAND_TYPE"))
        assertNull(persistence.getSavedLockCommand())
    }
}

/** Robolectric does not provide local network service discovery on Android 14. */
@org.robolectric.annotation.Implements(android.net.nsd.NsdManager::class)
class TestShadowNsdManager {
    @org.robolectric.annotation.Implementation
    protected fun registerService(
        serviceInfo: android.net.nsd.NsdServiceInfo,
        protocolType: Int,
        listener: android.net.nsd.NsdManager.RegistrationListener
    ) = Unit

    @org.robolectric.annotation.Implementation
    protected fun unregisterService(listener: android.net.nsd.NsdManager.RegistrationListener) = Unit
}
