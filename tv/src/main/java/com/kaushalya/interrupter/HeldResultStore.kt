package com.kaushalya.interrupter

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * FEAT-1798759301002: quiz results the TV could not deliver to the parent's phone.
 *
 * Each entry keeps the exact JSON line the TV tried to send, so a later delivery is the same
 * message with the same completedAt and kidName. At most [MAX_HELD] results are kept, and none
 * older than [MAX_AGE_MS]. Both limits are checked only when a result is held or when a phone
 * connects, so the TV needs no timer or scheduled work. The store is separate from the saved
 * lock command, so replaying a saved quiz still strips the old callback fields.
 */
class HeldResultStore(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    @Serializable
    data class HeldResult(val heldAt: Long, val line: String)

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(HeldResult.serializer())

    /** Holds [line]. Drops expired results first, then the oldest while more than [MAX_HELD] remain. */
    fun hold(line: String) = synchronized(LOCK) {
        val kept = (readLocked().filterNot { expired(it) } + HeldResult(clock(), line)).toMutableList()
        while (kept.size > MAX_HELD) kept.removeAt(0)
        writeLocked(kept)
    }

    /** Held lines, oldest first, after dropping results older than 30 days. */
    fun pending(): List<String> = synchronized(LOCK) {
        val all = readLocked()
        val kept = all.filterNot { expired(it) }
        if (kept.size != all.size) writeLocked(kept)
        kept.map { it.line }
    }

    /** Removes the lines that were delivered. Results held meanwhile stay. */
    fun removeDelivered(lines: List<String>) = synchronized(LOCK) {
        val remaining = readLocked().toMutableList()
        for (line in lines) {
            val index = remaining.indexOfFirst { it.line == line }
            if (index >= 0) remaining.removeAt(index)
        }
        writeLocked(remaining)
    }

    private fun expired(result: HeldResult): Boolean = clock() - result.heldAt > MAX_AGE_MS

    private fun readLocked(): List<HeldResult> {
        val stored = prefs.getString(KEY, null) ?: return emptyList()
        return try {
            json.decodeFromString(serializer, stored)
        } catch (e: Exception) {
            // A malformed stored list is treated as empty.
            emptyList()
        }
    }

    private fun writeLocked(results: List<HeldResult>) {
        if (results.isEmpty()) {
            prefs.edit().remove(KEY).commit()
        } else {
            prefs.edit().putString(KEY, json.encodeToString(serializer, results)).commit()
        }
    }

    companion object {
        const val PREFS_NAME = "held_results"
        const val KEY = "results"
        const val MAX_HELD = 3
        const val MAX_AGE_MS: Long = 30L * 24L * 60L * 60L * 1000L
        private val LOCK = Any()
    }
}
