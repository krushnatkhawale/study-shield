package com.kaushalya.interrupter.evidence

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.kaushalya.interrupter.data.AppDatabase
import com.kaushalya.interrupter.data.InterruptionCommand
import com.kaushalya.interrupter.data.KidProfile
import com.kaushalya.interrupter.data.MissedQuestionsStorage
import com.kaushalya.interrupter.data.QuizResult
import com.kaushalya.interrupter.data.SessionManager
import com.kaushalya.interrupter.data.StudyRepository
import com.kaushalya.interrupter.network.ApiService
import com.kaushalya.interrupter.network.RetrofitClient
import com.kaushalya.interrupter.ui.KidProfileViewModel
import com.kaushalya.interrupter.ui.SessionResultScreen
import com.kaushalya.interrupter.ui.SessionResultViewModel
import com.kaushalya.interrupter.ui.theme.InterrupterTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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

/**
 * FEAT-1798759301001: shows the parent's Result Details for results delivered through the real
 * callback listener, for the screen-evidence flows.
 */
class MissedQuestionsEvidenceScenario(private val compose: ComposeContentTestRule) {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = AppDatabase.getDatabase(app)
    private val store = ViewModelStore()
    private val apiField = RetrofitClient::class.java.getDeclaredField("apiService").apply { isAccessible = true }
    private var previousApi: Any? = null
    private var oldKids: List<KidProfile> = emptyList()
    private var oldResults: List<QuizResult> = emptyList()
    private var started = false
    private val json = Json { ignoreUnknownKeys = true }

    fun start() {
        runBlocking {
            oldKids = db.kidProfileDao().getAllKidsOnce()
            oldResults = db.quizResultDao().getAllResults().first()
            db.kidProfileDao().deleteAll()
            db.quizResultDao().deleteAll()
            db.kidProfileDao().insertKid(KidProfile(id = "e-asha", name = QuizFlowFixtures.OTHER_KID,
                gender = "Girl", birthYear = 2016, grade = "Class 4", lastModified = 2000L))
            db.kidProfileDao().insertKid(KidProfile(id = "e-rohan", name = QuizFlowFixtures.KID,
                gender = "Boy", birthYear = 2016, grade = "Class 4", lastModified = 1000L))
        }
        started = true
        previousApi = apiField.get(RetrofitClient)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val post = request.url.encodedPath == "/api/quiz-results" && request.method == "POST"
            okhttp3.Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("Synthetic test response")
                .body((if (post) """{"resultId":"1"}""" else "[]").toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        apiField.set(RetrofitClient, Retrofit.Builder()
            .baseUrl("https://synthetic.invalid/")
            .client(client)
            .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(ApiService::class.java))
    }

    private fun results(): List<QuizResult> = runBlocking { db.quizResultDao().getAllResults().first() }

    /** Opens the phone's result listener with a quiz command, then delivers [line] to it. */
    fun deliver(line: String, expectedCount: Int) {
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 8888))
        }
        var commandLine: String? = null
        val reader = Thread {
            try {
                socket.accept().use { commandLine = it.getInputStream().bufferedReader().readLine() }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }
        val command = InterruptionCommand(type = "MCQ", contentName = QuizFlowFixtures.QUIZ,
            category = "Science", kidName = QuizFlowFixtures.KID)
        assertTrue(runBlocking { StudyRepository.getInstance(app).sendCommand("127.0.0.1", command) }.isSuccess)
        reader.join(10_000)
        socket.close()
        val port = checkNotNull(json.decodeFromString<InterruptionCommand>(checkNotNull(commandLine)).resultCallbackPort)
        Socket("127.0.0.1", port).use {
            it.getOutputStream().write((line.replace("\n", "") + "\n").toByteArray())
            it.getOutputStream().flush()
        }
        compose.waitUntil(15_000) { results().size >= expectedCount }
    }

    @Composable
    fun ResultsContent() {
        val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(app)
        val provider = ViewModelProvider(store, factory)
        val resultVm = provider[SessionResultViewModel::class.java]
        val kidVm = provider[KidProfileViewModel::class.java]
        InterrupterTheme(dynamicColor = false) {
            SessionResultScreen(viewModel = resultVm, kidViewModel = kidVm,
                sessionManager = SessionManager(app), onBack = {})
        }
    }

    fun waitFor(text: String) {
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    fun openResult(scoreSummary: String) {
        waitFor(scoreSummary)
        compose.onAllNodes(hasText(scoreSummary, substring = true))[0].performScrollTo().performClick()
        waitFor("Result Details")
    }

    fun backToList() {
        compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Back"))[0].performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("Result Details")).fetchSemanticsNodes().isEmpty()
        }
    }

    fun assertShown(text: String) {
        compose.onAllNodes(hasText(text, substring = true))[0].performScrollTo().assertIsDisplayed()
    }

    fun assertNotShown(text: String) {
        assertTrue(text, compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isEmpty())
    }

    fun savedResults(): List<QuizResult> = results()

    fun close() {
        try {
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
        } finally {
            if (previousApi != null || started) apiField.set(RetrofitClient, previousApi)
            if (started) runBlocking {
                db.kidProfileDao().deleteAll()
                oldKids.forEach { db.kidProfileDao().insertKid(it) }
                db.quizResultDao().deleteAll()
                oldResults.forEach { db.quizResultDao().insertResult(it) }
            }
        }
    }
}
