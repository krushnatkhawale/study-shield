package com.kaushalya.interrupter.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kaushalya.interrupter.evidence.QuizFlowFixtures
import com.kaushalya.interrupter.network.ApiService
import com.kaushalya.interrupter.network.RetrofitClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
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

/** FEAT-1798759301001: limits, storage, receiving, sync, and account switch for missed questions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MissedQuestionsMobileTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = AppDatabase.getDatabase(app)
    private val session = SessionManager(app)
    private val apiField = RetrofitClient::class.java.getDeclaredField("apiService").apply { isAccessible = true }
    private var previousApi: Any? = null
    private var server: ServerSocket? = null
    private val postedBodies = mutableListOf<String>()
    @Volatile private var postCode = 200
    @Volatile private var postBody = """{"resultId":"41"}"""
    @Volatile private var listBody = "[]"
    private val json = Json { ignoreUnknownKeys = true }

    private val missedJson = QuizFlowFixtures.read("result-missed.json")

    @Before
    fun setUp() {
        previousApi = apiField.get(RetrofitClient)
        runBlocking {
            db.quizResultDao().deleteAll()
            db.kidProfileDao().deleteAll()
            db.kidProfileDao().insertKid(KidProfile(id = "k-asha", name = QuizFlowFixtures.OTHER_KID, gender = "Girl", birthYear = 2016, grade = "Class 4"))
            db.kidProfileDao().insertKid(KidProfile(id = "k-rohan", name = QuizFlowFixtures.KID, gender = "Boy", birthYear = 2016, grade = "Class 4"))
        }
        session.selectedKidId = "k-asha"
        session.isOfflineMode = false
        installApi()
    }

    @After
    fun tearDown() {
        server?.close()
        session.isOfflineMode = false
        apiField.set(RetrofitClient, previousApi)
        runBlocking {
            db.quizResultDao().deleteAll()
            db.kidProfileDao().deleteAll()
        }
    }

    private fun installApi() {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val (code, body) = when {
                path == "/api/quiz-results" && request.method == "POST" -> {
                    val buffer = Buffer()
                    request.body?.writeTo(buffer)
                    synchronized(postedBodies) { postedBodies.add(buffer.readUtf8()) }
                    postCode to postBody
                }
                path == "/api/quiz-results" && request.method == "GET" -> 200 to listBody
                request.method == "GET" -> 200 to "[]"
                else -> 503 to "{}"
            }
            okhttp3.Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("synthetic")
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
    }

    private fun results(): List<QuizResult> = runBlocking { db.quizResultDao().getAllResults().first() }

    private fun waitForResults(count: Int, timeoutMs: Long = 10_000): List<QuizResult> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val r = results()
            if (r.size >= count) return r
            Thread.sleep(50)
        }
        return results()
    }

    private fun waitFor(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !condition()) Thread.sleep(50)
    }

    /** Sends a quiz command so the phone opens its result listener, then delivers [line] to it. */
    private fun deliver(line: String) {
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 8888))
        }
        server = socket
        var commandLine: String? = null
        val reader = Thread {
            socket.accept().use { commandLine = it.getInputStream().bufferedReader().readLine() }
        }.apply { isDaemon = true; start() }
        val command = InterruptionCommand(type = "MCQ", contentName = QuizFlowFixtures.QUIZ, category = "Science", kidName = QuizFlowFixtures.KID)
        val sent = runBlocking { StudyRepository.getInstance(app).sendCommand("127.0.0.1", command) }
        assertTrue(sent.isSuccess)
        reader.join(5_000)
        socket.close()
        server = null
        val received = json.decodeFromString<InterruptionCommand>(checkNotNull(commandLine) { "TV stub got no command" })
        Socket("127.0.0.1", checkNotNull(received.resultCallbackPort)).use {
            it.getOutputStream().write((line.replace("\n", "") + "\n").toByteArray())
            it.getOutputStream().flush()
        }
    }

    // ---- helper limits ----

    @Test
    fun storageLimitsCountTextAndBytes() {
        val many = (1..25).map { MissedQuestion(it, "Q$it", "a", "b") }
        assertEquals((1..20).toList(), MissedQuestionsStorage.limit(many).map { it.questionNumber })

        val hindi = "क्ष".repeat(400)
        val emoji = "😀".repeat(200)
        val one = MissedQuestionsStorage.limit(listOf(MissedQuestion(1, hindi, emoji, emoji))).single()
        assertEquals(300, one.question.codePointCount(0, one.question.length))
        assertTrue(one.question.endsWith("…"))
        assertEquals(150, one.childAnswer.codePointCount(0, one.childAnswer.length))
        assertEquals(150, one.correctAnswer.codePointCount(0, one.correctAnswer.length))
        assertFalse(one.childAnswer.dropLast(1).last().isHighSurrogate())

        val big = "\u0001".repeat(290)
        val heavy = (1..20).map { MissedQuestion(it, big, big, big) }
        val limited = MissedQuestionsStorage.limit(heavy)
        assertTrue(limited.size in 1..19)
        assertTrue(MissedQuestionsStorage.serializedBytes(limited) <= MissedQuestionsStorage.MAX_SERIALIZED_BYTES)
        assertTrue(MissedQuestionsStorage.serializedBytes(heavy.take(limited.size + 1)) > MissedQuestionsStorage.MAX_SERIALIZED_BYTES)

        assertNull(MissedQuestionsStorage.encodeForStorage(null))
        assertEquals("[]", MissedQuestionsStorage.encodeForStorage(emptyList()))
        assertNull(MissedQuestionsStorage.decodeStored(null))
        assertNull(MissedQuestionsStorage.decodeStored("{not json"))
        assertEquals(emptyList<MissedQuestion>(), MissedQuestionsStorage.decodeStored("[]"))
    }

    @Test
    fun detailViewStates() {
        fun r(score: Int, total: Int, stored: String?) = QuizResult(
            childName = "Rohan", score = score, totalQuestions = total, timeSpentSeconds = 0, missedQuestionsJson = stored
        )
        val two = """[{"questionNumber":1,"question":"q","childAnswer":"a","correctAnswer":"b"}]"""
        val missed = missedQuestionsView(r(3, 4, two)) as MissedQuestionsView.Missed
        assertEquals(1, missed.missedCount)
        assertFalse(missed.partial)
        val partial = missedQuestionsView(r(0, 4, two)) as MissedQuestionsView.Missed
        assertEquals(4, partial.missedCount)
        assertTrue(partial.partial)
        assertEquals(MissedQuestionsView.NothingMissed, missedQuestionsView(r(3, 3, "[]")))
        assertEquals(MissedQuestionsView.Unavailable, missedQuestionsView(r(1, 3, "[]")))
        assertEquals(MissedQuestionsView.Unavailable, missedQuestionsView(r(1, 3, null)))
        assertEquals(MissedQuestionsView.Unavailable, missedQuestionsView(r(1, 3, "garbage")))
    }

    // ---- receiving over the real callback socket ----

    @Test
    fun receivesMissedQuestionsForTheNamedChild() {
        deliver(missedJson)
        val saved = waitForResults(1).single()
        assertEquals(QuizFlowFixtures.KID, saved.childName)
        assertEquals(1, saved.score)
        assertEquals(3, saved.totalQuestions)
        val stored = MissedQuestionsStorage.decodeStored(saved.missedQuestionsJson)!!
        assertEquals(listOf(1, 3), stored.map { it.questionNumber })
        assertEquals("पश्चिम", stored[1].childAnswer)
        assertEquals("पूर्व", stored[1].correctAnswer)
    }

    @Test
    fun perfectScoreStoresEmptyListAndLegacyOrNullStoresNothing() {
        deliver(QuizFlowFixtures.read("result.json").trim().removeSuffix("}") + ""","missedQuestions":[]}""")
        assertEquals("[]", waitForResults(1).single().missedQuestionsJson)
        runBlocking { db.quizResultDao().deleteAll() }

        deliver(QuizFlowFixtures.read("result.json"))
        val legacy = waitForResults(1).single()
        assertEquals(2, legacy.score)
        assertEquals(QuizFlowFixtures.KID, legacy.childName)
        assertNull(legacy.missedQuestionsJson)
        runBlocking { db.quizResultDao().deleteAll() }

        deliver(QuizFlowFixtures.read("result.json").trim().removeSuffix("}") + ""","missedQuestions":null}""")
        assertNull(waitForResults(1).single().missedQuestionsJson)
    }

    @Test
    fun malformedDetailsKeepTheScoreButInvalidResultSavesNothing() {
        deliver(missedJson.replace(Regex("\"missedQuestions\":\\s*\\[.*\\]", RegexOption.DOT_MATCHES_ALL), "\"missedQuestions\":\"broken\""))
        val saved = waitForResults(1).single()
        assertEquals(1, saved.score)
        assertEquals(3, saved.totalQuestions)
        assertEquals(QuizFlowFixtures.KID, saved.childName)
        assertNull(saved.missedQuestionsJson)
        runBlocking { db.quizResultDao().deleteAll() }

        deliver("""{"totalQuestions":3,"missedQuestions":[],"kidName":"Test Kid Rohan"}""")
        Thread.sleep(1_500)
        assertTrue(results().isEmpty())
        deliver("not json at all")
        Thread.sleep(1_500)
        assertTrue(results().isEmpty())
    }

    @Test
    fun oversizedDetailsAreLimitedBeforeStoring() {
        val longText = "x".repeat(500)
        val entries = (1..25).joinToString(",") {
            """{"questionNumber":$it,"question":"$longText","childAnswer":"a","correctAnswer":"b"}"""
        }
        deliver("""{"score":0,"totalQuestions":25,"kidName":"Test Kid Rohan","missedQuestions":[$entries]}""")
        val stored = MissedQuestionsStorage.decodeStored(waitForResults(1).single().missedQuestionsJson)!!
        assertEquals(20, stored.size)
        assertEquals(300, stored[0].question.codePointCount(0, stored[0].question.length))
        assertTrue(stored[0].question.endsWith("…"))
    }

    @Test
    fun switchingChildrenKeepsEachMissedListWithItsOwnChild() {
        deliver(missedJson)
        waitForResults(1)
        session.selectedKidId = "k-rohan"
        val asha = missedJson.replace("\"kidName\": \"Test Kid Rohan\"", "\"kidName\": \"Test Kid Asha\"")
            .replace("\"score\": 1", "\"score\": 2")
        deliver(asha)
        val all = waitForResults(2)
        val rohan = all.single { it.childName == QuizFlowFixtures.KID }
        val ashaRow = all.single { it.childName == QuizFlowFixtures.OTHER_KID }
        assertEquals(1, rohan.score)
        assertEquals(2, ashaRow.score)
        assertEquals(2, MissedQuestionsStorage.decodeStored(rohan.missedQuestionsJson)!!.size)
        assertEquals(2, MissedQuestionsStorage.decodeStored(ashaRow.missedQuestionsJson)!!.size)

        // A result without kidName still uses the existing fallback: the selected child.
        session.selectedKidId = "k-asha"
        deliver("""{"score":1,"totalQuestions":2,"missedQuestions":[]}""")
        val fallback = waitForResults(3).first { it.totalQuestions == 2 }
        assertEquals(QuizFlowFixtures.OTHER_KID, fallback.childName)
    }

    // ---- sync ----

    private fun offlineResult(details: String?): QuizResult = QuizResult(
        id = "offline-1", childName = QuizFlowFixtures.KID, score = 1, totalQuestions = 3,
        timeSpentSeconds = 0, contentName = QuizFlowFixtures.QUIZ, missedQuestionsJson = details,
        mode = "offline"
    )

    @Test
    fun offlineResultWithDetailsSurvivesSyncAndFetchWithoutDuplicate() {
        val repo = QuizResultRepository.getInstance(app)
        runBlocking { repo.saveResult(offlineResult(MissedQuestionsStorage.encodeForStorage(
            json.decodeFromString<QuizResultMessage>(missedJson).missedQuestions))) }
        waitFor { results().singleOrNull()?.syncStatus == 1 }
        val kept = results().single()
        assertEquals("offline", kept.mode)
        assertEquals(1, kept.syncStatus)
        assertEquals(41L, kept.backendId)
        assertNotNull(kept.missedQuestionsJson)
        assertTrue(postedBodies.isNotEmpty())
        postedBodies.forEach {
            assertFalse(it.contains("missedQuestions"))
            assertFalse(it.contains("Venus"))
        }

        listBody = """[{"id":41,"childName":"Test Kid Rohan","score":1,"totalQuestions":3,"timeSpentSeconds":0,"contentName":"Science · Test Planets"}]"""
        runBlocking { repo.syncFromBackend() }
        val after = results().single()
        assertEquals(kept.id, after.id)
        assertEquals(kept.missedQuestionsJson, after.missedQuestionsJson)

        // Details survive reopening the database, as after an app restart.
        val reopened = runBlocking { db.quizResultDao().getResultById(kept.id) }!!
        assertEquals(kept.missedQuestionsJson, reopened.missedQuestionsJson)
    }

    @Test
    fun offlineResultWithoutDetailsKeepsExistingDeleteBehavior() {
        val repo = QuizResultRepository.getInstance(app)
        runBlocking { repo.saveResult(offlineResult(null)) }
        waitFor { results().isEmpty() }
        assertTrue(results().isEmpty())
    }

    @Test
    fun offlineResultWithDetailsIsDeletedWhenResponseHasNoId() {
        session.isOfflineMode = true
        postBody = """{"message":"ok"}"""
        runBlocking { QuizResultRepository.getInstance(app).saveResult(offlineResult("[]")) }
        waitFor { results().isEmpty() }
        assertTrue(results().isEmpty())
    }

    @Test
    fun failedSyncKeepsDetailsAndRetrySucceeds() {
        postCode = 500
        val repo = QuizResultRepository.getInstance(app)
        runBlocking { repo.saveResult(offlineResult("[]")) }
        waitFor { results().singleOrNull()?.syncStatus == 2 }
        val failed = results().single()
        assertEquals(2, failed.syncStatus)
        assertEquals("[]", failed.missedQuestionsJson)

        postCode = 200
        runBlocking { repo.retrySyncFailed() }
        val retried = results().single()
        assertEquals(1, retried.syncStatus)
        assertEquals("[]", retried.missedQuestionsJson)
    }

    @Test
    fun backendFetchedResultHasNoDetails() {
        listBody = """[{"id":77,"childName":"Test Kid Rohan","score":1,"totalQuestions":3,"timeSpentSeconds":0}]"""
        runBlocking { QuizResultRepository.getInstance(app).syncFromBackend() }
        val row = results().single()
        assertEquals(77L, row.backendId)
        assertNull(row.missedQuestionsJson)
        assertEquals(MissedQuestionsView.Unavailable, missedQuestionsView(row))
    }

    @Test
    fun accountSwitchDeletesResultsAndTheirDetails() {
        runBlocking {
            db.quizResultDao().insertResult(offlineResult("[{\"questionNumber\":1,\"question\":\"q\",\"childAnswer\":\"a\",\"correctAnswer\":\"b\"}]"))
        }
        val guard = AccountDataGuard(app, session)
        runBlocking {
            guard.ensureOwner("owner-a")
            db.quizResultDao().insertResult(offlineResult("[]"))
            guard.ensureOwner("owner-b")
        }
        assertTrue(results().isEmpty())
    }
}
