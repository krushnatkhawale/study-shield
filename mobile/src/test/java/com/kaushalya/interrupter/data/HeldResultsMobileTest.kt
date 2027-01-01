package com.kaushalya.interrupter.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.kaushalya.interrupter.evidence.QuizFlowFixtures
import com.kaushalya.interrupter.network.ApiService
import com.kaushalya.interrupter.network.RetrofitClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** FEAT-1798759301002: the phone collects results the TV held, and stores each one once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HeldResultsMobileTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = AppDatabase.getDatabase(app)
    private val session = SessionManager(app)
    private val repository = StudyRepository.getInstance(app)
    // StudyRepository is a process singleton that keeps the context it was first created with, and
    // Robolectric gives each test a new Application. Read and write session values through the
    // context the repository actually uses.
    private val repositorySession: SessionManager
        get() = SessionManager(
            StudyRepository::class.java.getDeclaredField("context").apply { isAccessible = true }.get(repository) as android.content.Context
        )
    private val apiField = RetrofitClient::class.java.getDeclaredField("apiService").apply { isAccessible = true }
    private var previousApi: Any? = null
    private val servers = mutableListOf<ServerSocket>()
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        previousApi = apiField.get(RetrofitClient)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val post = chain.request().url.encodedPath == "/api/quiz-results" && chain.request().method == "POST"
            okhttp3.Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("synthetic")
                .body((if (post) """{"resultId":"41"}""" else "[]").toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        apiField.set(RetrofitClient, Retrofit.Builder().baseUrl("https://synthetic.invalid/").client(client)
            .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
            .build().create(ApiService::class.java))
        runBlocking {
            db.quizResultDao().deleteAll()
            db.kidProfileDao().deleteAll()
            db.kidProfileDao().insertKid(KidProfile(id = "k-asha", name = QuizFlowFixtures.OTHER_KID, gender = "Girl", birthYear = 2016, grade = "Class 4"))
            db.kidProfileDao().insertKid(KidProfile(id = "k-rohan", name = QuizFlowFixtures.KID, gender = "Boy", birthYear = 2016, grade = "Class 4"))
        }
        session.selectedKidId = "k-asha"
        repositorySession.selectedKidId = "k-asha"
        repositorySession.lastTvIp = null
    }

    @After
    fun tearDown() {
        servers.forEach { it.close() }
        apiField.set(RetrofitClient, previousApi)
        repositorySession.lastTvIp = null
        runBlocking {
            db.quizResultDao().deleteAll()
            db.kidProfileDao().deleteAll()
        }
    }

    private fun results(): List<QuizResult> = runBlocking { db.quizResultDao().getAllResults().first() }

    private fun waitFor(timeoutMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    /** A TV stub on port 8888 that records the commands the phone sends. */
    private inner class TvStub {
        val commands = java.util.concurrent.CopyOnWriteArrayList<String>()
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 8888))
        }.also { servers.add(it) }
        init {
            Thread {
                try {
                    while (!socket.isClosed) {
                        socket.accept().use { c -> c.getInputStream().bufferedReader().readLine()?.let { commands.add(it) } }
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true }.start()
        }
        fun decoded() = commands.map { json.decodeFromString<InterruptionCommand>(it) }
        fun close() = socket.close()
    }

    private fun held(kid: String?, completedAt: Long, score: Int = 1, content: String? = QuizFlowFixtures.QUIZ): String =
        Json.encodeToString(
            json.decodeFromString<QuizResultMessage>(QuizFlowFixtures.read("result-missed.json"))
                .copy(kidName = kid, completedAt = completedAt, score = score, contentName = content)
        )

    /** Acts as the TV delivering held results: one connection, one JSON line per result. */
    private fun deliverHeld(port: Int, vararg lines: String) {
        Socket("127.0.0.1", port).use { socket ->
            val out = socket.getOutputStream()
            for (line in lines) out.write((line.replace("\n", "") + "\n").toByteArray())
            out.flush()
        }
    }

    @Test
    fun collectListenerSavesSeveralHeldResultsUnderEachKidNameWithMissedQuestions() {
        val port = checkNotNull(repository.heldResultPort())
        deliverHeld(port, held(QuizFlowFixtures.KID, 1760000060001L), "not json at all",
            held(QuizFlowFixtures.OTHER_KID, 1760000060002L, score = 2))
        assertTrue(waitFor { results().size == 2 })
        Thread.sleep(300)
        val saved = results()
        assertEquals(2, saved.size)
        val rohan = saved.single { it.childName == QuizFlowFixtures.KID }
        val asha = saved.single { it.childName == QuizFlowFixtures.OTHER_KID }
        assertEquals(1, rohan.score)
        assertEquals(2, asha.score)
        assertEquals(listOf(1, 3), MissedQuestionsStorage.decodeStored(rohan.missedQuestionsJson)!!.map { it.questionNumber })
        assertEquals("पश्चिम", MissedQuestionsStorage.decodeStored(asha.missedQuestionsJson)!![1].childAnswer)
    }

    @Test
    fun duplicateHeldResultIsStoredOnce() {
        val port = checkNotNull(repository.heldResultPort())
        val line = held(QuizFlowFixtures.KID, 1760000060003L)
        deliverHeld(port, line)
        assertTrue(waitFor { results().size == 1 })
        // The TV could not clear it and delivers it again, on a new connection and twice on one.
        deliverHeld(port, line)
        deliverHeld(port, line, line)
        Thread.sleep(1_000)
        assertEquals(1, results().size)

        // Same time and child but a different score is a different result.
        deliverHeld(port, held(QuizFlowFixtures.KID, 1760000060003L, score = 3))
        assertTrue(waitFor { results().size == 2 })
    }

    @Test
    fun resultAlreadyReceivedOnTheQuizCallbackIsNotStoredAgainWhenHeld() {
        val tv = TvStub()
        val command = InterruptionCommand(type = "MCQ", contentName = QuizFlowFixtures.QUIZ, category = "Science", kidName = QuizFlowFixtures.KID)
        assertTrue(runBlocking { repository.sendCommand("127.0.0.1", command) }.isSuccess)
        assertTrue(waitFor { tv.commands.size == 1 })
        val sent = tv.decoded().single()
        val line = held(QuizFlowFixtures.KID, 1760000060004L)
        Socket("127.0.0.1", checkNotNull(sent.resultCallbackPort)).use {
            it.getOutputStream().write((line + "\n").toByteArray())
        }
        assertTrue(waitFor { results().size == 1 })
        deliverHeld(checkNotNull(sent.heldResultPort), line)
        Thread.sleep(1_000)
        assertEquals(1, results().size)
    }

    @Test
    fun heldResultWithoutKidNameUsesTheSelectedChild() {
        repositorySession.selectedKidId = "k-rohan"
        val port = checkNotNull(repository.heldResultPort())
        deliverHeld(port, held(null, 1760000060005L))
        assertTrue(waitFor { results().size == 1 })
        assertEquals(QuizFlowFixtures.KID, results().single().childName)
    }

    @Test
    fun sendCommandAndProbeIncludeHeldResultPort() {
        val tv = TvStub()
        assertTrue(runBlocking { repository.sendCommand("127.0.0.1", InterruptionCommand(type = "MCQ", kidName = QuizFlowFixtures.KID)) }.isSuccess)
        assertTrue(runBlocking { repository.sendCommand("127.0.0.1", InterruptionCommand(type = "UNLOCK")) }.isSuccess)
        runBlocking { repository.probeTtsLanguages("127.0.0.1") }
        assertTrue(waitFor { tv.commands.size == 3 })
        val port = repository.heldResultPort()
        assertNotNull(port)
        for (command in tv.decoded()) assertEquals(command.type, port, command.heldResultPort)
        assertEquals(QuizFlowFixtures.KID, tv.decoded().first().kidName)
        assertNotNull(tv.decoded().first().resultCallbackPort)
    }

    @Test
    fun foregroundCollectSendsProbeWithHeldResultPortToLastTvAndDoesNothingWithoutOne() {
        val tv = TvStub()
        assertFalse(runBlocking { repository.collectHeldResults() })
        Thread.sleep(300)
        assertTrue(tv.commands.isEmpty())

        repositorySession.lastTvIp = "127.0.0.1"
        assertTrue(runBlocking { repository.collectHeldResults() })
        assertTrue(waitFor { tv.commands.size == 1 })
        val probe = tv.decoded().single()
        assertEquals("TTS_CAP_CHECK", probe.type)
        assertEquals(repository.heldResultPort(), probe.heldResultPort)
        assertNotNull(probe.mobileIp)
        assertNull(probe.resultCallbackPort)
    }

    /** Acceptance 1 and 4 replay: phone not listening, result held on the TV side, collected later, delivered twice. */
    @Test
    fun heldResultCollectedAfterReopeningIsStoredOnceForTheSameChild() {
        val tv = TvStub()
        repositorySession.lastTvIp = "127.0.0.1"
        // Parent reopens the app: one collect probe.
        assertTrue(runBlocking { repository.collectHeldResults() })
        assertTrue(waitFor { tv.commands.size == 1 })
        val port = checkNotNull(tv.decoded().single().heldResultPort)
        val line = held(QuizFlowFixtures.KID, 1760000060006L)
        deliverHeld(port, line)
        assertTrue(waitFor { results().size == 1 })
        deliverHeld(port, line)
        Thread.sleep(800)
        val saved = results().single()
        assertEquals(QuizFlowFixtures.KID, saved.childName)
        assertEquals(2, MissedQuestionsStorage.decodeStored(saved.missedQuestionsJson)!!.size)
    }
}
