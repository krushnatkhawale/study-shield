package com.kaushalya.interrupter.data

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

class StudyRepository private constructor(private val context: Context) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val database = AppDatabase.getDatabase(context)
    private val studySessionDao = database.studySessionDao()
    
    private val _discoveredTvs = MutableStateFlow<List<NsdServiceInfo>>(emptyList())
    val discoveredTvs: StateFlow<List<NsdServiceInfo>> = _discoveredTvs

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val json = Json { ignoreUnknownKeys = true }

    private var isResolving = false
    private val resolveQueue = mutableListOf<NsdServiceInfo>()

    private val quizResultRepository = QuizResultRepository.getInstance(context)
    private var resultCallbackSocket: ServerSocket? = null

    // FEAT-1798759301002: listener for results the TV held. Accepts repeated connections while
    // the app process lives.
    private var heldResultSocket: ServerSocket? = null
    private val heldSaveLock = Any()

    fun startDiscovery() {
        Log.d("StudyRepository", "Starting NSD discovery for '_interrupter._tcp'...")
        stopDiscovery()
        
        _discoveredTvs.value = emptyList()
        
        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d("StudyRepository", "Discovery successfully started: $regType")
            }
            override fun onServiceFound(service: NsdServiceInfo) {
                Log.d("StudyRepository", "Service found: Name='${service.serviceName}', Type='${service.serviceType}'")
                
                if (service.serviceType.contains("_interrupter")) {
                    synchronized(resolveQueue) {
                        if (resolveQueue.none { it.serviceName == service.serviceName } && 
                            _discoveredTvs.value.none { it.serviceName == service.serviceName }) {
                            resolveQueue.add(service)
                            processNextInResolveQueue()
                        }
                    }
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) {
                _discoveredTvs.value = _discoveredTvs.value.filter { it.serviceName != service.serviceName }
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopDiscovery()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        
        try {
            nsdManager.discoverServices("_interrupter._tcp", NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            Log.e("StudyRepository", "Exception starting discoverServices", e)
        }
    }

    private fun processNextInResolveQueue() {
        synchronized(resolveQueue) {
            if (isResolving || resolveQueue.isEmpty()) return
            
            val nextService = resolveQueue.removeAt(0)
            isResolving = true
            
            nsdManager.resolveService(nextService, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                    isResolving = false
                    processNextInResolveQueue()
                }

                override fun onServiceResolved(si: NsdServiceInfo) {
                    val ip = si.host?.hostAddress
                    if (ip != null) {
                        val currentList = _discoveredTvs.value.toMutableList()
                        if (currentList.none { it.serviceName == si.serviceName }) {
                            currentList.add(si)
                            _discoveredTvs.value = currentList
                        }
                    }
                    isResolving = false
                    processNextInResolveQueue()
                }
            })
        }
    }

    fun stopDiscovery() {
        discoveryListener?.let { 
            try {
                nsdManager.stopServiceDiscovery(it)
            } catch (e: Exception) {}
        }
        discoveryListener = null
        synchronized(resolveQueue) {
            resolveQueue.clear()
            isResolving = false
        }
    }

    suspend fun sendCommand(ip: String, command: InterruptionCommand): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            // Fresh send timestamp on every (re)send so the TV can drop stale replays.
            // Scheduled-worker retries re-stamp here instead of carrying the enqueue time.
            val stamped = command.copy(sentAt = System.currentTimeMillis(), heldResultPort = heldResultPort())
            val isQuiz = stamped.type == "MCQ" || stamped.type == "FITB"
            val finalCommand = if (isQuiz) {
                try {
                    val callbackSocket = ServerSocket(0)
                    resultCallbackSocket = callbackSocket
                    val mobileIp = getWifiIpAddress()
                    Log.d("StudyRepository", "Quiz callback listener on $mobileIp:${callbackSocket.localPort}")
                    listenForQuizResult(callbackSocket, stamped.contentName, stamped.category)
                    stamped.copy(mobileIp = mobileIp, resultCallbackPort = callbackSocket.localPort)
                } catch (e: Exception) {
                    Log.e("StudyRepository", "Failed to start result listener", e)
                    stamped
                }
            } else {
                stamped
            }

            val socket = Socket().apply { connect(java.net.InetSocketAddress(ip, 8888), 2000) }
            val out = PrintWriter(socket.getOutputStream(), true)
            out.println(json.encodeToString(finalCommand))
            socket.close()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Asks the TV what TTS languages its engine can speak (for the parent-chosen greeting
     * language). Mirrors the quiz-result callback channel: open a listener socket, send a
     * `TTS_CAP_CHECK` command pointing at it, and read the one-line reply.
     */
    suspend fun probeTtsLanguages(ip: String): Result<List<String>> = withContext(Dispatchers.IO) {
        var server: ServerSocket? = null
        try {
            val mobileIp = getWifiIpAddress()
            // No Wi-Fi/lan → the TV isn't reachable; fail fast instead of stalling 5s. The setting
            // is already saved by the caller, so this is purely informational.
            if (mobileIp == "0.0.0.0" || mobileIp == "Unknown") {
                return@withContext Result.failure(IllegalStateException("NOT_ON_WIFI"))
            }

            server = ServerSocket(0).apply { soTimeout = 4000 }
            val port = server.localPort
            Log.d("StudyRepository", "Probing TV TTS at $ip via $mobileIp:$port")

            val probe = InterruptionCommand(
                type = "TTS_CAP_CHECK",
                mobileIp = mobileIp,
                resultCallbackPort = port,
                heldResultPort = heldResultPort()
            )
            val socket = Socket().apply { connect(java.net.InetSocketAddress(ip, 8888), 2000) }
            val out = PrintWriter(socket.getOutputStream(), true)
            out.println(json.encodeToString(probe))
            socket.close()

            val client = server.accept().apply { soTimeout = 4000 }
            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
            val data = reader.readLine()
            client.close()
            server.close()
            server = null

            if (data == null) {
                Result.failure(IllegalStateException("TV returned no TTS capability reply"))
            } else {
                val reply = json.decodeFromString<TtsCapabilitiesMessage>(data)
                Log.d("StudyRepository", "TV supports ${reply.supportedLanguages.size} TTS locales")
                Result.success(reply.supportedLanguages)
            }
        } catch (e: Exception) {
            try { server?.close() } catch (_: Exception) {}
            Log.w("StudyRepository", "TTS capability probe failed: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * FEAT-1798759301002: port of the held-result listener, started on first use. Null when the
     * listener cannot start; commands are then sent without heldResultPort, as older phones do.
     */
    fun heldResultPort(): Int? = synchronized(this) {
        heldResultSocket?.takeIf { !it.isClosed }?.let { return it.localPort }
        try {
            val server = ServerSocket(0)
            heldResultSocket = server
            Thread { acceptHeldResults(server) }.apply { isDaemon = true }.start()
            Log.d("StudyRepository", "Held-result listener on port ${server.localPort}")
            server.localPort
        } catch (e: Exception) {
            Log.e("StudyRepository", "Failed to start held-result listener", e)
            null
        }
    }

    private fun acceptHeldResults(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (e: Exception) {
                if (!server.isClosed) Log.e("StudyRepository", "Held-result listener error", e)
                return
            }
            Thread { readHeldResults(client) }.apply { isDaemon = true }.start()
        }
    }

    /** Reads one JSON line per held result until the TV closes the connection. */
    private fun readHeldResults(client: Socket) {
        try {
            client.use {
                val reader = BufferedReader(InputStreamReader(it.getInputStream()))
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    try {
                        saveHeldResult(line)
                    } catch (e: Exception) {
                        // A malformed line is skipped; later lines on the same connection are still saved.
                        Log.e("StudyRepository", "Skipping malformed held quiz result", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("StudyRepository", "Held-result connection error", e)
        }
    }

    private fun saveHeldResult(line: String) {
        val message = try {
            json.decodeFromString<QuizResultMessage>(line)
        } catch (e: Exception) {
            // Malformed optional missed-question details must not lose the score.
            MissedQuestionsStorage.decodeSummaryWithoutDetails(line) ?: throw e
        }
        val sessionManager = SessionManager(context)
        runBlocking {
            val childName = message.kidName ?: resolveChildName(sessionManager)
            synchronized(heldSaveLock) {
                runBlocking {
                    val duplicates = database.quizResultDao().countMatchingResults(
                        message.completedAt, childName, message.contentName, message.score, message.totalQuestions
                    )
                    if (duplicates > 0) {
                        Log.d("StudyRepository", "Held quiz result already stored; skipping duplicate")
                        return@runBlocking
                    }
                    quizResultRepository.saveResult(
                        QuizResult(
                            childName = childName,
                            score = message.score,
                            totalQuestions = message.totalQuestions,
                            timeSpentSeconds = message.timeSpentSeconds,
                            contentName = message.contentName,
                            category = message.category,
                            completedAt = message.completedAt,
                            fastAnswerCount = message.fastAnswerCount,
                            missedQuestionsJson = MissedQuestionsStorage.encodeForStorage(message.missedQuestions)
                        )
                    )
                }
            }
        }
        Log.d("StudyRepository", "Held quiz result saved: ${message.score}/${message.totalQuestions}")
    }

    /**
     * FEAT-1798759301002: asks the TV the family last used to deliver results it held. Sends one
     * TTS_CAP_CHECK with mobileIp and heldResultPort and no resultCallbackPort, so the TV shows
     * nothing and an older TV ignores it. Does nothing when no TV is known.
     */
    suspend fun collectHeldResults(): Boolean = withContext(Dispatchers.IO) {
        val tvIp = SessionManager(context).lastTvIp
        if (tvIp.isNullOrBlank()) return@withContext false
        val port = heldResultPort() ?: return@withContext false
        try {
            val mobileIp = getWifiIpAddress()
            if (mobileIp == "0.0.0.0" || mobileIp == "Unknown") return@withContext false
            val probe = InterruptionCommand(
                type = "TTS_CAP_CHECK",
                mobileIp = mobileIp,
                heldResultPort = port,
                sentAt = System.currentTimeMillis()
            )
            Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress(tvIp, 8888), 2000)
                val out = PrintWriter(socket.getOutputStream(), true)
                out.println(json.encodeToString(probe))
            }
            Log.d("StudyRepository", "Asked TV ${tvIp} for held quiz results on port ${port}")
            true
        } catch (e: Exception) {
            Log.w("StudyRepository", "Collecting held quiz results failed: ${e.message}")
            false
        }
    }

    private fun listenForQuizResult(serverSocket: ServerSocket, contentName: String?, category: String?) {
        Thread {
            try {
                Log.d("StudyRepository", "Waiting for quiz result on port ${serverSocket.localPort}...")
                val client = serverSocket.accept()
                val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                val data = reader.readLine()
                client.close()
                serverSocket.close()
                resultCallbackSocket = null

                if (data != null) {
                    try {
                        val message = try {
                            json.decodeFromString<QuizResultMessage>(data)
                        } catch (e: Exception) {
                            // Malformed optional missed-question details must not lose the score.
                            MissedQuestionsStorage.decodeSummaryWithoutDetails(data) ?: throw e
                        }
                        val sessionManager = SessionManager(context)
                        runBlocking {
                            val result = QuizResult(
                                childName = message.kidName ?: resolveChildName(sessionManager),
                                score = message.score,
                                totalQuestions = message.totalQuestions,
                                timeSpentSeconds = message.timeSpentSeconds,
                                contentName = message.contentName ?: contentName,
                                category = message.category ?: category,
                                completedAt = message.completedAt,
                                fastAnswerCount = message.fastAnswerCount,
                                missedQuestionsJson = MissedQuestionsStorage.encodeForStorage(message.missedQuestions)
                            )
                            quizResultRepository.saveResult(result)
                        }
                        Log.d("StudyRepository", "Quiz result saved: ${message.score}/${message.totalQuestions}")
                    } catch (e: Exception) {
                        Log.e("StudyRepository", "Failed to parse quiz result", e)
                    }
                }
            } catch (e: Exception) {
                Log.e("StudyRepository", "Result listener error", e)
                try { serverSocket.close() } catch (_: Exception) {}
                resultCallbackSocket = null
            }
        }.start()
    }

    /**
     * Resolves which kid the completed quiz belongs to: the currently selected kid,
     * else the first kid profile. Falls back to "Quiz" only when no profiles exist.
     */
    private suspend fun resolveChildName(sessionManager: SessionManager): String {
        sessionManager.selectedKidId?.let { id ->
            database.kidProfileDao().getKidById(id)?.let { return it.name }
        }
        return database.kidProfileDao().getAllKidsOnce().firstOrNull()?.name ?: "Quiz"
    }

    private fun getWifiIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (!address.isLoopbackAddress && address is Inet4Address) {
                        return address.hostAddress ?: "0.0.0.0"
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("StudyRepository", "Failed to get WiFi IP", e)
        }
        return "0.0.0.0"
    }

    fun getActiveSessions(): Flow<List<StudySession>> = studySessionDao.getAllActiveSessions()
    
    suspend fun saveSession(session: StudySession) {
        studySessionDao.insertSession(session)
    }

    suspend fun deactivateSession(sessionId: String) {
        studySessionDao.deactivateSession(sessionId)
    }

    companion object {
        @Volatile
        private var INSTANCE: StudyRepository? = null

        fun getInstance(context: Context): StudyRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: StudyRepository(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
