package com.kaushalya.interrupter.evidence

import java.io.File

/** FEAT-1798759301001: compares the mobile and TV copies of the result protocol source. */
object ProtocolAgreement {
    private const val MOBILE = "mobile/src/main/java/com/kaushalya/interrupter/data/Models.kt"
    private const val TV = "tv/src/main/java/com/kaushalya/interrupter/InterruptionCommand.kt"

    fun repositoryRoot(): File {
        val fixtureDir = System.getProperty("studyShieldFixtureDir")
            ?: error("studyShieldFixtureDir is not set")
        return File(fixtureDir).parentFile.parentFile
    }

    /** Primary-constructor properties of [className]: name, type, and default, in order. */
    fun properties(source: String, className: String): List<String> {
        val start = source.indexOf("data class $className(")
        require(start >= 0) { "$className not found" }
        var i = source.indexOf('(', start) + 1
        var depth = 1
        val body = StringBuilder()
        while (depth > 0) {
            val c = source[i++]
            if (c == '(' || c == '<') depth++
            if (c == ')' || c == '>') depth--
            if (depth > 0) body.append(c)
        }
        val cleaned = body.toString()
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .lines().joinToString("\n") { it.substringBefore("//") }
        val parts = mutableListOf<String>()
        var level = 0
        val current = StringBuilder()
        for (c in cleaned) {
            if (c == '<' || c == '(') level++
            if (c == '>' || c == ')') level--
            if (c == ',' && level == 0) {
                parts.add(current.toString()); current.clear()
            } else current.append(c)
        }
        parts.add(current.toString())
        return parts.map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotEmpty() }
            .map { it.removePrefix("val ").removePrefix("var ") }
    }

    fun mobileSource(): String = File(repositoryRoot(), MOBILE).readText()
    fun tvSource(): String = File(repositoryRoot(), TV).readText()
}
