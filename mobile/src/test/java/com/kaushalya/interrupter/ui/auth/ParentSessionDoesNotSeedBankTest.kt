
package com.kaushalya.interrupter.ui.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * FEAT-1793562293589: parent login, signup, session restore, parent selection, and the
 * guest paths must not seed the question bank (POST /api/v1/questions/load).
 *
 * AuthViewModel is an Android ViewModel, so this JVM test checks the production sources:
 * no session path calls the trial-bank seeder, and the only caller of the load endpoint
 * is the seeder itself, which nothing calls any more. The default-kid setup stays.
 */
class ParentSessionDoesNotSeedBankTest {

    private fun mainSources(): List<File> {
        val root = listOf(File("src/main/java"), File("mobile/src/main/java")).first { it.isDirectory }
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    private fun codeLines(file: File): List<String> =
        file.readLines().map { it.trim() }.filterNot { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }

    @Test
    fun authViewModel_sessionPaths_doNotCallTrialBankSeeder() {
        val auth = mainSources().single { it.name == "AuthViewModel.kt" }
        val code = codeLines(auth)
        assertFalse(code.any { it.contains("TrialContentDownloader") })
        assertFalse(code.any { it.contains("ensureTrialContent") })
        assertFalse(code.any { it.contains("syncTrialContent") })
        assertFalse(code.any { it.contains("loadQuestionBank") })
        // Default-kid setup is kept on the session paths.
        assertTrue(code.count { it.contains("ensureDefaultKid()") } >= 8)
    }

    @Test
    fun noProductionCode_callsTheQuestionBankLoadEndpoint() {
        val callers = mainSources()
            .filter { it.name != "ApiService.kt" && it.name != "TrialContentDownloader.kt" }
            .filter { f -> codeLines(f).any { it.contains("loadQuestionBank") || it.contains("ensureTrialContent") } }
            .map { it.name }
        assertEquals(emptyList<String>(), callers)

        val seederCallers = mainSources()
            .filter { it.name != "TrialContentDownloader.kt" }
            .filter { f -> codeLines(f).any { it.contains("TrialContentDownloader") } }
            .map { it.name }
        assertEquals(emptyList<String>(), seederCallers)
    }
}
