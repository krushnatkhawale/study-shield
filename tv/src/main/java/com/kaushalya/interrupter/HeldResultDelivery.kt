package com.kaushalya.interrupter

import android.content.Context
import android.util.Log
import kotlinx.serialization.json.Json
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * FEAT-1798759301002: delivers results the TV held, only when a phone connects and asks for them
 * with heldResultPort. One short connection to that command's own mobileIp:heldResultPort, oldest
 * result first, one JSON line each. No retry: if it fails, the results stay held until the next
 * connection. Nothing is written back on the incoming command socket.
 */
object HeldResultDelivery {
    const val CONNECT_TIMEOUT_MS = 3000
    private const val TAG = "TvServerService"
    private val json = Json { ignoreUnknownKeys = true }

    /** Starts one delivery thread when [commandLine] asks for held results and some are held. */
    fun onCommandReceived(context: Context, commandLine: String) {
        val command = try {
            json.decodeFromString<InterruptionCommand>(commandLine)
        } catch (e: Exception) {
            return
        }
        val port = command.heldResultPort ?: return
        val ip = command.mobileIp
        if (port <= 0 || ip.isNullOrBlank()) return
        val appContext = context.applicationContext
        val store = HeldResultStore(appContext)
        if (store.pending().isEmpty()) return
        thread(name = "held-result-delivery") { deliver(store, ip, port) }
    }

    /** Sends the held results to [ip]:[port]. Returns true when all were written. */
    fun deliver(store: HeldResultStore, ip: String, port: Int): Boolean {
        val lines = store.pending()
        if (lines.isEmpty()) return true
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = CONNECT_TIMEOUT_MS
                val out = PrintWriter(socket.getOutputStream(), true)
                for (line in lines) out.println(line)
                out.flush()
                if (out.checkError()) throw java.io.IOException("write failed")
            }
            store.removeDelivered(lines)
            Log.d(TAG, "Delivered ${lines.size} held quiz result(s) to the phone")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not deliver held quiz results; keeping them for the next connection: ${e.message}")
            false
        }
    }
}
