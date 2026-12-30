package zorahm.sqdasr.plugin.provider

import zorahm.sqdasr.plugin.config.TinyAsrProviderConfig
import zorahm.sqdasr.protocol.AsrErrorCode
import zorahm.sqdasr.protocol.AsrPacketCodec
import zorahm.sqdasr.protocol.AsrProtocol
import zorahm.sqdasr.protocol.AsrServerMode
import zorahm.sqdasr.protocol.AudioChunkPacket
import zorahm.sqdasr.protocol.AudioCodec
import zorahm.sqdasr.protocol.ClientToServerPacket
import zorahm.sqdasr.protocol.EndOfSpeechPacket
import zorahm.sqdasr.protocol.ErrorPacket
import zorahm.sqdasr.protocol.HelloPacket
import zorahm.sqdasr.protocol.ServerConfigPacket
import zorahm.sqdasr.protocol.SessionCancelPacket
import zorahm.sqdasr.protocol.SessionStartPacket
import zorahm.sqdasr.protocol.StateUpdatePacket
import zorahm.sqdasr.protocol.TranscriptKind
import zorahm.sqdasr.protocol.TranscriptUpdatePacket
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

/**
 * Primary built-in provider backed by the verified native Rust `TinyASR` streaming worker
 * (`sqdasr-worker`), supporting both live `INTERIM` streaming and full-context second-pass `FINAL`,
 * hotword context biasing (`set_context_phrases`), and optional automatic subprocess management.
 */
class TinyAsrProvider(
    private val config: TinyAsrProviderConfig,
    private val defaultLanguage: String,
    private val dataFolder: File,
    private val workerExecutor: ExecutorService,
    private val logger: Logger,
    private val onReadyChanged: (() -> Unit)? = null,
) : AsrProvider {

    override val id: String = "tinyasr"
    override val mode: AsrServerMode = AsrServerMode.STREAMING

    @Volatile
    override var isReady: Boolean = false
        private set

    @Volatile
    override var statusDetail: String = "initializing"
        private set

    @Volatile
    override var supportedLanguages: List<String> = emptyList()
        private set

    private val shuttingDown = AtomicBoolean(false)
    @Volatile
    private var managedProcess: Process? = null

    override fun start() {
        shuttingDown.set(false)
        workerExecutor.execute {
            bootstrapAsync()
        }
    }

    override fun shutdown() {
        shuttingDown.set(true)
        isReady = false
        statusDetail = "stopped"
        stopManagedProcess()
    }

    override fun openSession(request: AsrSessionRequest, callback: AsrSessionCallback): AsrProviderSession {
        val session = TinyAsrWorkerSession(request, callback)
        session.start()
        return session
    }

    private fun bootstrapAsync() {
        // 1. Check if an external sqdasr-worker is already listening on host:port
        if (probeWorkerHandshake()) {
            logger.info("Connected to existing TinyASR worker at ${config.host}:${config.port} ($statusDetail).")
            onReadyChanged?.invoke()
            return
        }

        if (!config.autoStart) {
            isReady = false
            statusDetail = "worker offline at ${config.host}:${config.port} (auto-start disabled)"
            logger.warning("TinyASR worker not reachable at ${config.host}:${config.port} and auto-start is false.")
            onReadyChanged?.invoke()
            return
        }

        // 2. Locate worker binary and model files inside plugins/SqdASR/
        val binary = resolveWorkerBinary()
        val modelFile = resolveModelAsset(config.modelFile)
        val vadFile = resolveModelAsset(config.vadFile)

        if (binary == null) {
            isReady = false
            statusDetail = "sqdasr-worker binary not found in ${File(dataFolder, "bin").path}"
            logger.warning("TinyASR auto-start skipped: $statusDetail")
            onReadyChanged?.invoke()
            return
        }
        if (modelFile == null || vadFile == null) {
            val missing = buildList {
                if (modelFile == null) add(config.modelFile)
                if (vadFile == null) add(config.vadFile)
            }.joinToString(", ")
            isReady = false
            statusDetail = "missing model files in ${resolveModelsDir().path}: $missing"
            logger.warning("TinyASR auto-start skipped: $statusDetail")
            onReadyChanged?.invoke()
            return
        }

        // 3. Launch managed worker subprocess
        try {
            val cmd = buildList {
                add(binary.absolutePath)
                add("--bind"); add("${config.host}:${config.port}")
                add("--model"); add(modelFile.absolutePath)
                add("--vad"); add(vadFile.absolutePath)
                add("--threads"); add(config.threads.toString())
                add("--beam"); add(config.beam.toString())
                add("--lang"); add(defaultLanguage)
                if (config.debugLogging) {
                    add("--verbose")
                }
            }
            logger.info("Starting managed TinyASR worker: ${binary.name} (${modelFile.name}, threads=${config.threads}, beam=${config.beam})")
            val proc = ProcessBuilder(cmd)
                .directory(dataFolder)
                .start()
            managedProcess = proc

            // Drain worker stderr continuously and always forward real errors as warnings.
            Thread(
                {
                    BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            if (line.isNotBlank()) {
                                logger.warning("[TinyASR] $line")
                            }
                            line = reader.readLine()
                        }
                    }
                },
                "sqdasr-tinyasr-stderr",
            ).apply { isDaemon = true }.start()

            // Drain worker stdout continuously so the pipe buffer never blocks; only log when debug-logging is enabled.
            Thread(
                {
                    BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            if (config.debugLogging && line.isNotBlank()) {
                                logger.info("[TinyASR] $line")
                            }
                            line = reader.readLine()
                        }
                    }
                    if (!shuttingDown.get()) {
                        isReady = false
                        statusDetail = "worker process exited (code=${runCatching { proc.exitValue() }.getOrDefault(-1)})"
                        logger.warning("Managed TinyASR worker stopped unexpectedly: $statusDetail")
                        onReadyChanged?.invoke()
                    }
                },
                "sqdasr-tinyasr-stdout",
            ).apply { isDaemon = true }.start()

            // Wait up to 8 seconds for the worker to unpack models and bind TCP.
            val deadline = System.currentTimeMillis() + 8_000L
            while (!shuttingDown.get() && proc.isAlive && System.currentTimeMillis() < deadline) {
                if (probeWorkerHandshake()) {
                    logger.info("Managed TinyASR worker is ready at ${config.host}:${config.port} ($statusDetail).")
                    onReadyChanged?.invoke()
                    return
                }
                Thread.sleep(200)
            }

            if (!shuttingDown.get()) {
                isReady = false
                statusDetail = if (!proc.isAlive) "worker exited during startup" else "worker startup timed out"
                logger.warning("TinyASR worker failed to become ready: $statusDetail")
                onReadyChanged?.invoke()
            }
        } catch (e: Exception) {
            isReady = false
            statusDetail = "failed to start worker: ${e.message}"
            logger.warning("TinyASR worker launch error: ${e.message}")
            onReadyChanged?.invoke()
        }
    }

    private fun probeWorkerHandshake(): Boolean {
        return try {
            Socket().use { sock ->
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(config.host, config.port), config.connectTimeoutMs)
                sock.soTimeout = config.connectTimeoutMs
                val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                val input = DataInputStream(BufferedInputStream(sock.getInputStream()))

                writeFrame(
                    out,
                    AsrPacketCodec.encode(
                        HelloPacket(
                            protocolVersion = AsrProtocol.PROTOCOL_VERSION,
                            supportedCodecs = listOf(AudioCodec.PCM_S16LE_16K_MONO),
                            clientVersion = "sqdasr-plugin",
                        ),
                    ),
                )

                val replyBytes = readFrame(input) ?: return false
                val packet = AsrPacketCodec.decodeServerToClient(replyBytes)
                if (packet is ServerConfigPacket && packet.enabled) {
                    isReady = true
                    supportedLanguages = packet.availableLanguages
                    val langsInfo = if (packet.availableLanguages.isNotEmpty()) {
                        packet.availableLanguages.joinToString(",")
                    } else {
                        defaultLanguage
                    }
                    statusDetail = "${config.host}:${config.port} · ${packet.serverVersion} · [$langsInfo]"
                    true
                } else {
                    false
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun stopManagedProcess() {
        val proc = managedProcess
        managedProcess = null
        if (proc != null && proc.isAlive) {
            runCatching { proc.destroy() }
            runCatching {
                if (!proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }
    }

    private fun resolveModelsDir(): File {
        val configured = File(config.modelsDir)
        return if (configured.isAbsolute) configured else File(dataFolder, config.modelsDir)
    }

    private fun resolveModelAsset(fileName: String): File? {
        if (fileName.isBlank()) return null
        val explicit = File(fileName)
        if (explicit.isAbsolute && explicit.isFile) return explicit

        val modelsDir = resolveModelsDir()
        val candidates = buildList {
            add(File(modelsDir, fileName))
            if (fileName.endsWith(".gz")) {
                add(File(modelsDir, fileName.removeSuffix(".gz")))
            } else {
                add(File(modelsDir, "$fileName.gz"))
            }
            add(File(dataFolder, fileName))
        }
        return candidates.firstOrNull { it.isFile }
    }

    private fun resolveWorkerBinary(): File? {
        if (config.workerBinary.isNotBlank()) {
            val f = File(config.workerBinary)
            val resolved = if (f.isAbsolute) f else File(dataFolder, config.workerBinary)
            if (resolved.isFile) return resolved
        }
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val exeName = if (isWindows) "sqdasr-worker.exe" else "sqdasr-worker"
        val candidates = listOf(
            File(File(dataFolder, "bin"), exeName),
            File(dataFolder, exeName),
            File("sqdasr-worker/$exeName"),
            File("worker/target/release/$exeName"),
        )
        return candidates.firstOrNull { it.isFile }
    }

    private inner class TinyAsrWorkerSession(
        private val request: AsrSessionRequest,
        private val callback: AsrSessionCallback,
    ) : AsrProviderSession {

        private val writeLock = Any()
        private val closed = AtomicBoolean(false)
        private val finished = AtomicBoolean(false)
        private val sequenceCounter = AtomicInteger(0)
        private val pendingPcm = ArrayDeque<ByteArray>()

        @Volatile
        private var socket: Socket? = null
        @Volatile
        private var outStream: DataOutputStream? = null
        @Volatile
        private var handshakeDone: Boolean = false

        fun start() {
            workerExecutor.execute {
                runSessionLoop()
            }
        }

        override fun pushPcm(pcmLeBytes: ByteArray) {
            if (closed.get() || finished.get() || pcmLeBytes.isEmpty()) return
            synchronized(writeLock) {
                if (closed.get() || finished.get()) return
                if (!handshakeDone || outStream == null) {
                    pendingPcm.addLast(pcmLeBytes)
                    return
                }
                sendPcmChunkLocked(pcmLeBytes)
            }
        }

        override fun finish() {
            if (closed.get() || !finished.compareAndSet(false, true)) return
            synchronized(writeLock) {
                if (closed.get()) return
                if (handshakeDone && outStream != null) {
                    flushPendingLocked()
                    runCatching {
                        socket?.soTimeout = config.finishTimeoutMs
                    }
                    sendPacketLocked(EndOfSpeechPacket(request.sessionId, sequenceCounter.get()))
                }
            }
        }

        override fun cancel(reason: String) {
            if (!closed.compareAndSet(false, true)) return
            synchronized(writeLock) {
                if (handshakeDone && outStream != null) {
                    runCatching {
                        sendPacketLocked(SessionCancelPacket(request.sessionId, reason))
                    }
                }
                closeSocketLocked()
            }
        }

        private fun runSessionLoop() {
            val sock = Socket()
            try {
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(config.host, config.port), config.connectTimeoutMs)
                val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 16_384))
                val output = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 16_384))

                synchronized(writeLock) {
                    if (closed.get()) {
                        runCatching { sock.close() }
                        return
                    }
                    socket = sock
                    outStream = output
                    sendPacketLocked(
                        HelloPacket(
                            protocolVersion = AsrProtocol.PROTOCOL_VERSION,
                            supportedCodecs = listOf(AudioCodec.PCM_S16LE_16K_MONO),
                            clientVersion = "sqdasr-plugin",
                        ),
                    )
                    sendPacketLocked(
                        SessionStartPacket(
                            sessionId = request.sessionId,
                            codec = AudioCodec.PCM_S16LE_16K_MONO,
                            sampleRateHz = AsrProtocol.SAMPLE_RATE_HZ,
                            channels = AsrProtocol.CHANNELS,
                            frameDurationMs = AsrProtocol.FRAME_DURATION_MS,
                            languageHint = request.language,
                            hotwords = request.hotwords,
                        ),
                    )
                    handshakeDone = true
                    flushPendingLocked()
                    if (finished.get()) {
                        sock.soTimeout = config.finishTimeoutMs
                        sendPacketLocked(EndOfSpeechPacket(request.sessionId, sequenceCounter.get()))
                    }
                }

                var completed = false
                while (!closed.get()) {
                    val bytes = try {
                        readFrame(input) ?: break
                    } catch (_: SocketTimeoutException) {
                        if (!closed.get()) {
                            callback.onError(AsrErrorCode.ASR_BACKEND_UNAVAILABLE, "TinyASR timeout")
                        }
                        break
                    }
                    val packet = AsrPacketCodec.decodeServerToClient(bytes)
                    when (packet) {
                        is ServerConfigPacket -> Unit
                        is StateUpdatePacket -> Unit
                        is TranscriptUpdatePacket -> {
                            if (packet.sessionId == request.sessionId) {
                                when (packet.kind) {
                                    TranscriptKind.INTERIM -> callback.onInterim(packet.text)
                                    TranscriptKind.FINAL -> {
                                        if (packet.isSessionComplete) {
                                            completed = true
                                        }
                                        callback.onFinal(packet.text, packet.isSessionComplete)
                                    }
                                }
                                if (completed) break
                            }
                        }

                        is ErrorPacket -> {
                            if (packet.sessionId == 0 || packet.sessionId == request.sessionId) {
                                callback.onError(packet.code, packet.reason)
                                break
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    isReady = false
                    statusDetail = "worker error: ${e.message}"
                    callback.onError(AsrErrorCode.ASR_BACKEND_UNAVAILABLE, e.message ?: "TinyASR worker unreachable")
                }
            } finally {
                closed.set(true)
                synchronized(writeLock) {
                    closeSocketLocked()
                }
                runCatching { sock.close() }
            }
        }

        private fun flushPendingLocked() {
            while (pendingPcm.isNotEmpty()) {
                sendPcmChunkLocked(pendingPcm.removeFirst())
            }
        }

        private fun sendPcmChunkLocked(pcmLeBytes: ByteArray) {
            // Slice into <= 3200-byte frames (100 ms each) so every AudioChunkPacket stays well under protocol limits.
            val maxFrameBytes = 3_200
            val frames = ArrayList<ByteArray>()
            var offset = 0
            while (offset < pcmLeBytes.size) {
                val end = (offset + maxFrameBytes).coerceAtMost(pcmLeBytes.size)
                frames.add(pcmLeBytes.copyOfRange(offset, end))
                offset = end
                if (frames.size >= AsrProtocol.MAX_OPUS_FRAMES_PER_CHUNK) {
                    val seq = sequenceCounter.incrementAndGet()
                    sendPacketLocked(AudioChunkPacket(request.sessionId, seq, frames.toList(), true, 0.1f))
                    frames.clear()
                }
            }
            if (frames.isNotEmpty()) {
                val seq = sequenceCounter.incrementAndGet()
                sendPacketLocked(AudioChunkPacket(request.sessionId, seq, frames, true, 0.1f))
            }
        }

        private fun sendPacketLocked(packet: ClientToServerPacket) {
            val out = outStream ?: return
            writeFrame(out, AsrPacketCodec.encode(packet))
        }

        private fun closeSocketLocked() {
            pendingPcm.clear()
            runCatching { outStream?.close() }
            outStream = null
            runCatching { socket?.close() }
            socket = null
        }
    }

    companion object {
        private fun writeFrame(out: DataOutputStream, payload: ByteArray) {
            out.writeInt(payload.size)
            out.write(payload)
            out.flush()
        }

        private fun readFrame(input: DataInputStream): ByteArray? {
            val len = try {
                input.readInt()
            } catch (_: EOFException) {
                return null
            }
            if (len <= 0 || len > AsrProtocol.MAX_PLUGIN_MESSAGE_BYTES) {
                throw IllegalArgumentException("Invalid worker frame length: $len")
            }
            val payload = ByteArray(len)
            input.readFully(payload)
            return payload
        }
    }
}
