package com.kaushalya.interrupter.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface QuizResultDao {
    @Query("SELECT * FROM quiz_results ORDER BY completedAt DESC")
    fun getAllResults(): Flow<List<QuizResult>>

    @Query("SELECT * FROM quiz_results ORDER BY completedAt DESC LIMIT :limit")
    fun getRecentResults(limit: Int): Flow<List<QuizResult>>

    @Query("SELECT * FROM quiz_results WHERE syncStatus != 1 ORDER BY completedAt ASC")
    suspend fun getUnsyncedResults(): List<QuizResult>

    @Query("SELECT * FROM quiz_results WHERE id = :id")
    suspend fun getResultById(id: String): QuizResult?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertResult(result: QuizResult)

    @Update
    suspend fun updateResult(result: QuizResult)

    @Delete
    suspend fun deleteResult(result: QuizResult)

    @Query("UPDATE quiz_results SET syncStatus = :status WHERE id = :id")
    suspend fun updateSyncStatus(id: String, status: Int)

    @Query("UPDATE quiz_results SET syncStatus = :status, backendId = :backendId WHERE id = :id")
    suspend fun updateSyncStatusAndBackendId(id: String, status: Int, backendId: Long)

    @Query("SELECT * FROM quiz_results WHERE backendId = :backendId LIMIT 1")
    suspend fun getByBackendId(backendId: Long): QuizResult?

    @Query("SELECT * FROM quiz_results WHERE contentName = :contentName AND childName = :childName ORDER BY completedAt DESC")
    suspend fun getResultsForContent(contentName: String, childName: String): List<QuizResult>

    @Query("SELECT * FROM quiz_results WHERE childName = :childName ORDER BY completedAt DESC")
    fun getResultsByChild(childName: String): Flow<List<QuizResult>>

    /**
     * FEAT-1798759301002: rows equal to a held result the TV delivered again. completedAt is set
     * once on the TV and kept in the stored JSON, so a resend matches.
     */
    @Query(
        "SELECT COUNT(*) FROM quiz_results WHERE completedAt = :completedAt AND childName = :childName " +
            "AND ((contentName IS NULL AND :contentName IS NULL) OR contentName = :contentName) " +
            "AND score = :score AND totalQuestions = :totalQuestions"
    )
    suspend fun countMatchingResults(
        completedAt: Long,
        childName: String,
        contentName: String?,
        score: Int,
        totalQuestions: Int
    ): Int

    @Query("DELETE FROM quiz_results")
    suspend fun deleteAll()
}
