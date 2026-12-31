package com.kaushalya.interrupter.evidence

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket

/** Relays messages between two simultaneously running emulator tests through the CI runner. */
object LiveQuizBridge {
    private fun port(): Int? =
        InstrumentationRegistry.getArguments().getString("screenEvidenceBridgePort")
            ?.takeIf { it.isNotEmpty() }?.toInt()

    fun enabled(): Boolean = port() != null

    fun send(kind: String, value: String) {
        request(JSONObject().put("op", "send").put("kind", kind).put("value", value))
    }

    fun receive(kind: String): String =
        request(JSONObject().put("op", "receive").put("kind", kind)).getString("value")

    private fun request(message: JSONObject): JSONObject {
        val port = checkNotNull(port()) { "Live cross-app bridge is not configured" }
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 10_000)
            socket.soTimeout = 120_000
            val output = socket.getOutputStream()
            output.write((message.toString() + "\n").toByteArray(Charsets.UTF_8))
            output.flush()
            val line = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine()
            checkNotNull(line) { "Live cross-app bridge closed without a response; no fallback fixture was used" }
            val response = JSONObject(line)
            check(response.optBoolean("ok", false)) {
                response.optString("error", "Live cross-app exchange failed; no fallback fixture was used")
            }
            return response
        }
    }
}
