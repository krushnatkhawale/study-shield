package com.kaushalya.interrupter.evidence

import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.kaushalya.interrupter.data.*
import com.kaushalya.interrupter.network.ApiService
import com.kaushalya.interrupter.network.RetrofitClient
import com.kaushalya.interrupter.ui.KidProfileViewModel
import com.kaushalya.interrupter.ui.QuizAnalyticsScreen
import com.kaushalya.interrupter.ui.StudyViewModel
import com.kaushalya.interrupter.ui.SessionResultScreen
import com.kaushalya.interrupter.ui.quiz.QuizSetupScreen
import com.kaushalya.interrupter.ui.theme.InterrupterTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Runs the existing mobile screens against synthetic data and a loopback TV. */
class MobileQuizScenario(private val compose: ComposeTestRule) {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = AppDatabase.getDatabase(app)
    private val store = ViewModelStore()
    private val session = SessionManager(app)
    private val prefs = app.getSharedPreferences("auth_session", Context.MODE_PRIVATE)
    private val previousPrefs = prefs.all.toMap()
    private val apiField = RetrofitClient::class.java.getDeclaredField("apiService").apply {
        isAccessible = true
    }
    private val previousApi = apiField.get(RetrofitClient)
    private var oldKids: List<KidProfile> = emptyList()
    private var oldResults: List<QuizResult> = emptyList()
    private var server: ServerSocket? = null
    private val commands = LinkedBlockingQueue<String>()
    var receivedCommand: String? = null
        private set
    private var showResult by mutableStateOf(false)
    private var showDetails by mutableStateOf(false)
    private val detailStore = ViewModelStore()
    private var started = false
    private lateinit var kidVm: KidProfileViewModel
    private lateinit var studyVm: StudyViewModel
    private var closed = false

    fun start(unreachable: Boolean = false) {
        runBlocking {
            oldKids = db.kidProfileDao().getAllKidsOnce()
            oldResults = db.quizResultDao().getAllResults().first()
            db.kidProfileDao().deleteAll()
            db.quizResultDao().deleteAll()
            db.kidProfileDao().insertKid(
                KidProfile(id = "test-kid-asha", name = QuizFlowFixtures.OTHER_KID,
                    gender = "Girl", birthYear = 2016, grade = "Class 4", lastModified = 2000L)
            )
            db.kidProfileDao().insertKid(
                KidProfile(id = "test-kid-rohan", name = QuizFlowFixtures.KID,
                    gender = "Boy", birthYear = 2016, grade = "Class 4", lastModified = 1000L)
            )
        }
        started = true
        session.selectedKidId = "test-kid-asha"

        // Every request ends here. No request is forwarded to any backend.
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val (code, body) = when {
                path == "/api/v1/quiz-bundles" && request.method == "POST" ->
                    200 to QuizFlowFixtures.read("bundle.json")
                path == "/api/quiz-results" && request.method == "POST" ->
                    200 to """{"resultId":"1"}"""
                request.method == "GET" -> 200 to "[]"
                else -> {
                    503 to "{}"
                }
            }
            okhttp3.Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Synthetic test response")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val api = Retrofit.Builder()
            .baseUrl("https://synthetic.invalid/")
            .client(client)
            .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(ApiService::class.java)
        apiField.set(RetrofitClient, api)

        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 8888))
        }
        if (unreachable) {
            socket.close()
        } else {
            server = socket
            Thread {
                try {
                    while (!socket.isClosed) {
                        socket.accept().use { connection ->
                            val line = connection.getInputStream().bufferedReader().readLine()
                            if (line != null) commands.put(line)
                        }
                    }
                } catch (_: Exception) {
                    // The scenario closes the loopback TV during cleanup.
                }
            }.apply { isDaemon = true }.start()
        }

        try {
            WorkManager.getInstance(app)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(app, Configuration.Builder().build())
        }
        val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(app)
        val provider = ViewModelProvider(store, factory)
        kidVm = provider[KidProfileViewModel::class.java]
        studyVm = provider[StudyViewModel::class.java]
        studyVm.selectedTvIp = "127.0.0.1"
    }

    @Composable
    fun Content() {
        InterrupterTheme(dynamicColor = false) {
            if (showDetails) {
                val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(app)
                val provider = ViewModelProvider(detailStore, factory)
                SessionResultScreen(
                    viewModel = provider[com.kaushalya.interrupter.ui.SessionResultViewModel::class.java],
                    kidViewModel = kidVm,
                    sessionManager = session,
                    onBack = {}
                )
            } else if (showResult) {
                QuizAnalyticsScreen(
                    packName = QuizFlowFixtures.QUIZ,
                    kidName = QuizFlowFixtures.KID,
                    onBack = { showResult = false }
                )
            } else {
                QuizSetupScreen(
                    onBack = {},
                    kidViewModel = kidVm,
                    sessionManager = session,
                    studyViewModel = studyVm
                )
            }
        }
    }

    fun waitFor(text: String, substring: Boolean = false) {
        compose.waitUntil(15_000) {
            compose.onAllNodes(
                hasText(text, substring = substring)
            ).fetchSemanticsNodes().isNotEmpty()
        }
    }

    fun selectChildAndQuiz(capture: (String) -> Unit = {}) {
        waitFor(QuizFlowFixtures.OTHER_KID)
        waitFor(QuizFlowFixtures.QUIZ)
        compose.onNodeWithText(QuizFlowFixtures.OTHER_KID).assertIsSelected()
        capture("before-select")
        compose.onNodeWithText(QuizFlowFixtures.KID).performClick()
        compose.waitUntil(15_000) {
            session.selectedKidId == "test-kid-rohan" &&
                compose.onAllNodes(hasText(QuizFlowFixtures.QUIZ)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(QuizFlowFixtures.KID).assertIsSelected()
        compose.onNode(
            hasText("Select") and hasParent(hasAnyDescendant(hasText(QuizFlowFixtures.QUIZ)))
        ).performClick()
    }

    fun assertSent() {
        waitFor("Session Confirmed")
        compose.onNodeWithText("Study session started on TV").assertIsDisplayed()
        val raw = commands.poll(5, TimeUnit.SECONDS)
        assertNotNull("TV did not receive a quiz command", raw)
        receivedCommand = raw
        val actual = Json.decodeFromString<InterruptionCommand>(raw!!)
        QuizProtocol.assertCommandMatchesFixture(actual)
        assertNotNull(actual.resultCallbackPort)
        assertNotNull(actual.sentAt)
        assertTrue(runBlocking { db.quizResultDao().getAllResults().first() }.isEmpty())
    }

    fun assertUnreachable() {
        waitFor("Failed to start session:", substring = true)
        compose.onNodeWithText("Error").assertIsDisplayed()
        compose.onNodeWithText("Failed to start session:", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Session Confirmed").assertDoesNotExist()
        assertTrue(runBlocking { db.quizResultDao().getAllResults().first() }.isEmpty())
    }

    fun returnResult(resultJson: String) {
        val command = Json.decodeFromString<InterruptionCommand>(receivedCommand!!)
        // Change the active child after sending: attribution must use the result's kidName.
        session.selectedKidId = "test-kid-asha"
        Socket("127.0.0.1", command.resultCallbackPort!!).use {
            val out = it.getOutputStream()
            out.write((resultJson.lineSequence().joinToString("") + "\n").toByteArray())
            out.flush()
        }
        compose.waitUntil(15_000) {
            runBlocking { db.quizResultDao().getAllResults().first() }.isNotEmpty()
        }
        val expected = Json { ignoreUnknownKeys = true }.decodeFromString<QuizResultMessage>(resultJson)
        val results = runBlocking { db.quizResultDao().getAllResults().first() }
        assertEquals(1, results.size)
        val saved = results.single()
        assertEquals(QuizFlowFixtures.KID, saved.childName)
        assertEquals(command.kidName, saved.childName)
        assertEquals(expected.kidName, saved.childName)
        assertEquals(2, saved.score)
        assertEquals(2, saved.totalQuestions)
        assertEquals(QuizFlowFixtures.QUIZ, saved.contentName)
        assertTrue(runBlocking {
            db.quizResultDao().getResultsForContent(QuizFlowFixtures.QUIZ, QuizFlowFixtures.OTHER_KID)
        }.isEmpty())

        compose.onNodeWithText("OK").performClick()
        compose.runOnUiThread { showResult = true }
        waitFor("Total Attempts: 1")
        compose.onNodeWithText("Test Planets • " + QuizFlowFixtures.KID).assertIsDisplayed()
        compose.onNodeWithText("Total Attempts: 1").assertIsDisplayed()
    }

    /** FEAT-1798759301001: opens Result Details for the result the TV returned. */
    fun openResultDetailsForSameChild(liveFromTv: Boolean) {
        val saved = runBlocking { db.quizResultDao().getAllResults().first() }.single()
        assertEquals(QuizFlowFixtures.KID, saved.childName)
        if (liveFromTv) {
            assertEquals(emptyList<com.kaushalya.interrupter.data.MissedQuestion>(),
                MissedQuestionsStorage.decodeStored(saved.missedQuestionsJson))
            assertEquals("[]", saved.missedQuestionsJson)
        }
        compose.runOnUiThread { showDetails = true }
        waitFor("Results")
        val summary = saved.score.toString() + " out of " + saved.totalQuestions
        waitFor(summary, substring = true)
        compose.onAllNodes(hasText(summary, substring = true))[0].performClick()
        waitFor("Result Details")
        compose.onNodeWithText(QuizFlowFixtures.KID).assertIsDisplayed()
        if (saved.missedQuestionsJson == "[]") {
            waitFor("Nothing was missed.", substring = true)
            compose.onNodeWithText("Nothing was missed. " + QuizFlowFixtures.KID + " answered every question correctly.")
                .assertIsDisplayed()
        } else {
            // The legacy fixture result.json carries no missed-question details.
            assertNull(saved.missedQuestionsJson)
            waitFor("aren't available", substring = true)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        try {
            server?.close()
            receivedCommand?.let {
                val port = Json.decodeFromString<InterruptionCommand>(it).resultCallbackPort
                if (port != null) {
                    // Close only this scenario's callback listener.
                    closeCallback(port)
                }
            }
        } finally {
            try {
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                    .runOnMainSync { store.clear(); detailStore.clear() }
            } finally {
                if (started) {
                    runBlocking {
                        db.kidProfileDao().deleteAll()
                        oldKids.forEach { db.kidProfileDao().insertKid(it) }
                        db.quizResultDao().deleteAll()
                        oldResults.forEach { db.quizResultDao().insertResult(it) }
                    }
                }
                apiField.set(RetrofitClient, previousApi)
                val edit = prefs.edit().clear()
                for ((key, value) in previousPrefs) {
                    when (value) {
                        is String -> edit.putString(key, value)
                        is Boolean -> edit.putBoolean(key, value)
                        is Int -> edit.putInt(key, value)
                        is Long -> edit.putLong(key, value)
                        is Float -> edit.putFloat(key, value)
                        is Set<*> -> {
                            @Suppress("UNCHECKED_CAST")
                            edit.putStringSet(key, value as Set<String>)
                        }
                    }
                }
                edit.commit()
            }
        }
    }

    private fun closeCallback(port: Int) {
        val repo = StudyRepository.getInstance(app)
        val field = StudyRepository::class.java.getDeclaredField("resultCallbackSocket")
        field.isAccessible = true
        val socket = field.get(repo) as? ServerSocket
        if (socket != null && !socket.isClosed && socket.localPort == port) socket.close()
    }
}

object QuizProtocol {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun canonical(command: InterruptionCommand): JsonObject {
        val normalized = command.copy(
            sentAt = null,
            mobileIp = null,
            resultCallbackPort = null,
            // FEAT-1798759301002: a runtime listener port, like resultCallbackPort.
            heldResultPort = null,
            options = command.options?.sorted(),
            questions = command.questions?.map { it.copy(options = it.options.sorted()) }
        )
        return JsonObject(
            json.encodeToJsonElement(InterruptionCommand.serializer(), normalized)
                .jsonObject.filterValues { it !is JsonNull }
        )
    }

    fun assertCommandMatchesFixture(actual: InterruptionCommand) {
        val expected = json.decodeFromString<InterruptionCommand>(QuizFlowFixtures.read("command.json"))
        assertEquals(QuizFlowFixtures.KID, actual.kidName)
        assertEquals(canonical(expected), canonical(actual))
    }
}
