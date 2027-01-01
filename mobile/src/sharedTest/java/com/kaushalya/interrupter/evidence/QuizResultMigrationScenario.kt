package com.kaushalya.interrupter.evidence

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.kaushalya.interrupter.data.AppDatabase
import com.kaushalya.interrupter.data.KidProfile
import com.kaushalya.interrupter.data.MissedQuestion
import com.kaushalya.interrupter.data.MissedQuestionsStorage
import com.kaushalya.interrupter.data.QuizResult
import com.kaushalya.interrupter.data.QuizResultRepository
import com.kaushalya.interrupter.data.StudyRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*

/**
 * FEAT-1798759301001: upgrading a version 15 database to 16 keeps existing results, children, and
 * other tables. Shared by the Robolectric unit test and the instrumented heavy-gate test.
 */
object QuizResultMigrationScenario {
    private const val DB = "study_shield_db"

    private fun resetSingletons() {
        for ((clazz, name) in listOf(
            AppDatabase::class.java to "INSTANCE",
            QuizResultRepository::class.java to "INSTANCE",
            StudyRepository::class.java to "INSTANCE"
        )) {
            val field = clazz.getDeclaredField(name).apply { isAccessible = true }
            (field.get(null) as? AppDatabase)?.close()
            field.set(null, null)
        }
    }

    private fun openRaw(app: Application): SQLiteDatabase =
        SQLiteDatabase.openDatabase(app.getDatabasePath(DB).path, null, SQLiteDatabase.OPEN_READWRITE)

    private fun rows(db: SQLiteDatabase, sql: String): List<List<String?>> {
        val out = mutableListOf<List<String?>>()
        db.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                out.add((0 until c.columnCount).map { if (c.isNull(it)) null else c.getString(it) })
            }
        }
        return out
    }

    private fun columns(db: SQLiteDatabase, table: String): List<String> =
        rows(db, "PRAGMA table_info(" + table + ")").map { it[1]!! }


    private fun downgradeToVersion15(raw: SQLiteDatabase) {
        val create = rows(raw, "SELECT sql FROM sqlite_master WHERE type='table' AND name='quiz_results'").single()[0]!!
        val v15Create = create.replace(Regex(""",\s*`?missedQuestionsJson`?\s+TEXT"""), "")
        val oldColumns = columns(raw, "quiz_results").filter { it != "missedQuestionsJson" }.joinToString(", ")
        raw.execSQL("ALTER TABLE quiz_results RENAME TO quiz_results_v16")
        raw.execSQL(v15Create)
        raw.execSQL("INSERT INTO quiz_results (" + oldColumns + ") SELECT " + oldColumns + " FROM quiz_results_v16")
        raw.execSQL("DROP TABLE quiz_results_v16")
        raw.version = 15
    }

    fun run() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        resetSingletons()
        app.deleteDatabase(DB)
        try {
            // 1. Create the current database through the production builder and fill it.
            val fresh = AppDatabase.getDatabase(app)
            val results = listOf(
                QuizResult(id = "r-rohan", childName = QuizFlowFixtures.KID, score = 1, totalQuestions = 3,
                    timeSpentSeconds = 12, contentName = QuizFlowFixtures.QUIZ, category = "Science", completedAt = 1000L),
                QuizResult(id = "r-asha", childName = QuizFlowFixtures.OTHER_KID, score = 2, totalQuestions = 2,
                    timeSpentSeconds = 5, completedAt = 2000L, syncStatus = 1, backendId = 9L, mode = "offline")
            )
            runBlocking {
                results.forEach { fresh.quizResultDao().insertResult(it) }
                fresh.kidProfileDao().insertKid(KidProfile(id = "k-rohan", name = QuizFlowFixtures.KID,
                    gender = "Boy", birthYear = 2016, grade = "Class 4", lastModified = 1L))
            }
            resetSingletons()

            // 2. Turn it back into a version 15 database without the new column.
            openRaw(app).use { raw ->
                val create = rows(raw, "SELECT sql FROM sqlite_master WHERE type='table' AND name='quiz_results'").single()[0]!!
                assertTrue(create.contains("missedQuestionsJson"))
                val v15Create = create.replace(Regex(""",\s*`?missedQuestionsJson`?\s+TEXT"""), "")
                assertFalse(v15Create.contains("missedQuestionsJson"))
                val oldColumns = columns(raw, "quiz_results").filter { it != "missedQuestionsJson" }.joinToString(", ")
                raw.execSQL("ALTER TABLE quiz_results RENAME TO quiz_results_v16")
                raw.execSQL(v15Create)
                raw.execSQL("INSERT INTO quiz_results (" + oldColumns + ") SELECT " + oldColumns + " FROM quiz_results_v16")
                raw.execSQL("DROP TABLE quiz_results_v16")
                raw.version = 15
            }
            val before: Map<String, List<List<String?>>>
            val tables: List<String>
            openRaw(app).use { raw ->
                assertEquals(15, raw.version)
                assertFalse(columns(raw, "quiz_results").contains("missedQuestionsJson"))
                tables = rows(raw, "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name").map { it[0]!! }
                before = tables.associateWith { rows(raw, "SELECT * FROM `" + it + "` ORDER BY rowid") }
            }
            assertEquals(2, before["quiz_results"]!!.size)

            // 3. Reopen through the production builder, which must run the registered migration.
            val upgraded = AppDatabase.getDatabase(app)
            val after = runBlocking { upgraded.quizResultDao().getAllResults().first() }
            assertEquals(setOf("r-rohan", "r-asha"), after.map { it.id }.toSet())
            after.forEach { assertNull(it.missedQuestionsJson) }
            val rohan = after.single { it.id == "r-rohan" }
            assertEquals(QuizFlowFixtures.KID, rohan.childName)
            assertEquals(1, rohan.score)
            assertEquals(12L, rohan.timeSpentSeconds)
            val asha = after.single { it.id == "r-asha" }
            assertEquals(9L, asha.backendId)
            assertEquals("offline", asha.mode)

            // 4. New rows store both an empty list and a missed list.
            runBlocking {
                upgraded.quizResultDao().insertResult(QuizResult(id = "r-perfect", childName = QuizFlowFixtures.KID,
                    score = 2, totalQuestions = 2, timeSpentSeconds = 0, missedQuestionsJson = "[]"))
                upgraded.quizResultDao().insertResult(QuizResult(id = "r-missed", childName = QuizFlowFixtures.KID,
                    score = 1, totalQuestions = 3, timeSpentSeconds = 0,
                    missedQuestionsJson = MissedQuestionsStorage.encodeForStorage(
                        listOf(MissedQuestion(1, "Which planet is known as the Red Planet?", "Venus", "Mars")))))
            }
            assertEquals("[]", runBlocking { upgraded.quizResultDao().getResultById("r-perfect") }!!.missedQuestionsJson)
            assertEquals(1, MissedQuestionsStorage.decodeStored(
                runBlocking { upgraded.quizResultDao().getResultById("r-missed") }!!.missedQuestionsJson)!!.size)
            resetSingletons()

            openRaw(app).use { raw ->
                assertEquals(16, raw.version)
                assertTrue(columns(raw, "quiz_results").contains("missedQuestionsJson"))
                for (table in tables) {
                    if (table == "quiz_results" || table == "room_master_table" || table == "android_metadata") continue
                    assertEquals(table, before[table], rows(raw, "SELECT * FROM `" + table + "` ORDER BY rowid"))
                }
                val oldCols = columns(raw, "quiz_results").filter { it != "missedQuestionsJson" }.joinToString(", ")
                val kept = rows(raw, "SELECT " + oldCols + " FROM quiz_results WHERE id IN ('r-rohan','r-asha') ORDER BY rowid")
                assertEquals(before["quiz_results"], kept)
                assertEquals(listOf(listOf<String?>(null), listOf<String?>(null)),
                    rows(raw, "SELECT missedQuestionsJson FROM quiz_results WHERE id IN ('r-rohan','r-asha') ORDER BY rowid"))
            }
        } finally {
            resetSingletons()
            app.deleteDatabase(DB)
        }
    }

    /**
     * Failure case: if the 15 to 16 migration is not registered, the destructive fallback recreates
     * an empty database. Shows that comparing original ids detects that loss.
     */
    fun unregisteredMigrationLosesResults() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        resetSingletons()
        app.deleteDatabase(DB)
        try {
            val fresh = AppDatabase.getDatabase(app)
            runBlocking {
                fresh.quizResultDao().insertResult(QuizResult(id = "r-keep", childName = QuizFlowFixtures.KID,
                    score = 1, totalQuestions = 2, timeSpentSeconds = 0))
            }
            resetSingletons()
            openRaw(app).use { raw ->
                downgradeToVersion15(raw)
                raw.version = 15
            }
            val withoutMigration = androidx.room.Room.databaseBuilder(app, AppDatabase::class.java, DB)
                .fallbackToDestructiveMigration()
                .build()
            val ids = runBlocking { withoutMigration.quizResultDao().getAllResults().first() }.map { it.id }
            withoutMigration.close()
            assertFalse("destructive fallback must not keep the original row", ids.contains("r-keep"))
        } finally {
            resetSingletons()
            app.deleteDatabase(DB)
        }
    }
}
