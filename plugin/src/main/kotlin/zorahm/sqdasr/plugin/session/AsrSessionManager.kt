package zorahm.sqdasr.plugin.session

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import zorahm.sqdasr.plugin.audio.OpusPcmDecoder
import zorahm.sqdasr.plugin.config.MessageManager
import zorahm.sqdasr.plugin.config.PluginConfig
import zorahm.sqdasr.plugin.provider.AsrProvider
import zorahm.sqdasr.plugin.provider.AsrProviderSession
import zorahm.sqdasr.plugin.provider.AsrSessionCallback
import zorahm.sqdasr.plugin.provider.AsrSessionRequest
import zorahm.sqdasr.plugin.text.TranscriptPostProcessor
import zorahm.sqdasr.protocol.AsrErrorCode
import zorahm.sqdasr.protocol.AsrPacketCodec
import zorahm.sqdasr.protocol.AsrProtocol
import zorahm.sqdasr.protocol.AsrServerMode
import zorahm.sqdasr.protocol.AsrState
import zorahm.sqdasr.protocol.AudioChunkPacket
import zorahm.sqdasr.protocol.AudioCodec
import zorahm.sqdasr.protocol.EndOfSpeechPacket
import zorahm.sqdasr.protocol.ErrorPacket
import zorahm.sqdasr.protocol.HelloPacket
import zorahm.sqdasr.protocol.ServerConfigPacket
import zorahm.sqdasr.protocol.ServerToClientPacket
import zorahm.sqdasr.protocol.SessionCancelPacket
import zorahm.sqdasr.protocol.SessionStartPacket
import zorahm.sqdasr.protocol.StateUpdatePacket
import zorahm.sqdasr.protocol.TranscriptKind
import zorahm.sqdasr.protocol.TranscriptUpdatePacket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates all player ASR sessions strictly off the Paper main tick thread:
 * - enforces permissions, cooldowns, concurrency slots, flood rate, audio buffer & timeout guardrails
 * - decodes Opus/PCM audio frames serially per session while running different players in parallel
 * - applies server dictionary post-processing before relaying transcripts back over Plugin Messaging
 */
class AsrSessionManager(
    private val plugin: Plugin,
    private val pluginVersion: String,
    @Volatile var pluginConfig: PluginConfig,
    @Volatile var messages: MessageManager,
    @Volatile var postProcessor: TranscriptPostProcessor,
    @Volatile var provider: AsrProvider,
    val languageStore: PlayerLanguageStore,
    val metrics: AsrMetrics,
    private val workerExecutor: ExecutorService,
    private val watchdogExecutor: ScheduledExecutorService,
    private val packetSender: (Player, ByteArray) -> Unit,
) {
    private data class ModdedClient(
        val uuid: UUID,
        val protocolVersion: Int,
        val supportedCodecs: List<AudioCodec>,
    )

    private val moddedClients = ConcurrentHashMap<UUID, ModdedClient>()
    private val activeSessions = ConcurrentHashMap<UUID, ManagedSession>()
    private val lastCompletedAtMs = ConcurrentHashMap<UUID, Long>()

    val activeSessionCount: Int get() = activeSessions.size
    val moddedPlayerCount: Int get() = moddedClients.size

    fun effectiveAvailableLanguages(): List<String> {
        val fromProvider = provider.supportedLanguages
        return if (fromProvider.isNotEmpty()) {
            fromProvider.map { it.lowercase() }.distinct()
        } else {
            pluginConfig.availableLanguages
        }
    }

    fun effectiveDefaultLanguage(): String {
        val langs = effectiveAvailableLanguages()
        val configured = pluginConfig.defaultLanguage
        return if (configured in langs || langs.isEmpty()) configured else langs.first()
    }

    fun onChannelRegistered(player: Player) {
        val client = moddedClients.putIfAbsent(
            player.uniqueId,
            ModdedClient(player.uniqueId, AsrProtocol.PROTOCOL_VERSION, listOf(AudioCodec.OPUS_16K_MONO)),
        )
        if (client == null) {
            sendServerConfigTo(player)
        }
    }

    fun onPlayerQuit(playerUuid: UUID) {
        moddedClients.remove(playerUuid)
        cancelSessionFor(playerUuid, reason = "player_quit")
    }

    fun handleIncomingPayload(
        player: Player,
        rawBytes: ByteArray,
        hasUsePermission: Boolean,
        bypassCooldown: Boolean,
        onlinePlayerNamesSnapshot: List<String>,
    ) {
        val playerUuid = player.uniqueId
        val playerName = player.name
        val copy = rawBytes.copyOf()

        workerExecutor.execute {
            val packet = try {
                AsrPacketCodec.decodeClientToServer(copy)
            } catch (e: Exception) {
                plugin.logger.fine("Malformed sqdasr packet from $playerName: ${e.message}")
                return@execute
            }

            when (packet) {
                is HelloPacket -> handleHello(player, packet, hasUsePermission, bypassCooldown)
                is SessionStartPacket -> handleSessionStart(
                    player = player,
                    packet = packet,
                    hasUsePermission = hasUsePermission,
                    bypassCooldown = bypassCooldown,
                    onlinePlayerNames = onlinePlayerNamesSnapshot,
                )

                is AudioChunkPacket -> handleAudioChunk(player, playerUuid, packet)
                is EndOfSpeechPacket -> handleEndOfSpeech(player, playerUuid, packet)
                is SessionCancelPacket -> handleSessionCancel(playerUuid, packet)
            }
        }
    }

    fun sendServerConfigTo(player: Player) {
        val hasUse = player.hasPermission(PERM_USE)
        val bypassCooldown = player.hasPermission(PERM_BYPASS_COOLDOWN)
        val packet = buildServerConfig(player.uniqueId, hasUse, bypassCooldown)
        sendPacketOnMain(player, packet)
    }

    /**
     * Pushes updated [ServerConfigPacket] to every online modded player (called on `/sqdasr reload`
     * and when an async provider finishes warming up).
     */
    fun broadcastServerConfig(): Int {
        var count = 0
        for (uuid in moddedClients.keys) {
            val player = Bukkit.getPlayer(uuid)
            if (player != null && player.isOnline) {
                sendServerConfigTo(player)
                count++
            } else {
                moddedClients.remove(uuid)
            }
        }
        return count
    }

    fun cancelAllSessions(reason: String) {
        val snapshot = activeSessions.values.toList()
        for (session in snapshot) {
            session.closeAndCancel(reason)
        }
    }

    private fun buildServerConfig(playerUuid: UUID, hasUsePermission: Boolean, bypassCooldown: Boolean): ServerConfigPacket {
        val cfg = pluginConfig
        val activeProvider = provider
        val langs = effectiveAvailableLanguages()
        val playerLang = if (cfg.allowPlayerLanguageOverride) {
            languageStore.get(playerUuid)?.takeIf { it in langs }
        } else {
            null
        }
        val effectiveLang = playerLang ?: effectiveDefaultLanguage()
        val enabled = cfg.enabled && hasUsePermission && activeProvider.isReady
        val mode = if (enabled) activeProvider.mode else AsrServerMode.DISABLED
        val cooldown = if (bypassCooldown) 0 else cfg.limits.cooldownMs

        return ServerConfigPacket(
            enabled = enabled,
            maxPhraseDurationMs = cfg.limits.maxDurationMs,
            cooldownMs = cooldown,
            mode = mode,
            selectedCodec = AudioCodec.OPUS_16K_MONO,
            serverVersion = "sqdasr-plugin-$pluginVersion",
            defaultLanguage = effectiveLang,
            availableLanguages = langs,
        )
    }

    private fun handleHello(
        player: Player,
        packet: HelloPacket,
        hasUsePermission: Boolean,
        bypassCooldown: Boolean,
    ) {
        if (packet.protocolVersion != AsrProtocol.PROTOCOL_VERSION) {
            sendPacketOnMain(
                player,
                ErrorPacket(
                    sessionId = 0,
                    code = AsrErrorCode.UNSUPPORTED_PROTOCOL,
                    reason = messages.plainError("unsupported-protocol", fallback = "Unsupported sqdasr protocol"),
                ),
            )
            return
        }

        moddedClients[player.uniqueId] = ModdedClient(
            uuid = player.uniqueId,
            protocolVersion = packet.protocolVersion,
            supportedCodecs = packet.supportedCodecs,
        )
        sendPacketOnMain(player, buildServerConfig(player.uniqueId, hasUsePermission, bypassCooldown))
    }

    private fun handleSessionStart(
        player: Player,
        packet: SessionStartPacket,
        hasUsePermission: Boolean,
        bypassCooldown: Boolean,
        onlinePlayerNames: List<String>,
    ) {
        val cfg = pluginConfig
        val currentProvider = provider
        val uuid = player.uniqueId

        if (!cfg.enabled) {
            sendError(player, packet.sessionId, AsrErrorCode.DISABLED_BY_SERVER, "disabled")
            return
        }
        if (!hasUsePermission) {
            sendError(player, packet.sessionId, AsrErrorCode.NO_PERMISSION, "no-permission")
            return
        }
        if (!currentProvider.isReady) {
            sendError(player, packet.sessionId, AsrErrorCode.ASR_BACKEND_UNAVAILABLE, "backend-unavailable")
            return
        }
        if (packet.sampleRateHz != AsrProtocol.SAMPLE_RATE_HZ || packet.channels != AsrProtocol.CHANNELS) {
            sendError(player, packet.sessionId, AsrErrorCode.BAD_AUDIO, "bad-audio")
            return
        }
        if (packet.codec != AudioCodec.OPUS_16K_MONO && packet.codec != AudioCodec.PCM_S16LE_16K_MONO) {
            sendError(player, packet.sessionId, AsrErrorCode.UNSUPPORTED_CODEC, "unsupported-codec")
            return
        }

        val now = System.currentTimeMillis()
        if (!bypassCooldown && cfg.limits.cooldownMs > 0) {
            val lastDone = lastCompletedAtMs[uuid] ?: 0L
            val elapsed = now - lastDone
            if (lastDone > 0L && elapsed < cfg.limits.cooldownMs) {
                val remainSec = String.format(Locale.US, "%.1f", (cfg.limits.cooldownMs - elapsed) / 1000.0)
                sendError(
                    player,
                    packet.sessionId,
                    AsrErrorCode.COOLDOWN_ACTIVE,
                    "cooldown",
                    mapOf("seconds" to remainSec),
                )
                return
            }
        }

        // Clean up any stale prior session owned by the same player before checking slot ceiling.
        activeSessions[uuid]?.closeAndCancel("superseded")

        if (activeSessions.size >= cfg.limits.maxConcurrentSessions) {
            sendError(
                player,
                packet.sessionId,
                AsrErrorCode.RATE_LIMITED,
                "busy",
                mapOf(
                    "active" to activeSessions.size.toString(),
                    "max" to cfg.limits.maxConcurrentSessions.toString(),
                ),
            )
            return
        }

        val decoder = try {
            OpusPcmDecoder(packet.codec, packet.sampleRateHz, packet.channels)
        } catch (e: Exception) {
            plugin.logger.warning("Opus decoder init failed for ${player.name}: ${e.message}")
            sendError(player, packet.sessionId, AsrErrorCode.UNSUPPORTED_CODEC, "unsupported-codec")
            return
        }

        val resolvedLang = resolveSessionLanguage(uuid, packet.languageHint)
        val hotwords = buildHotwords(cfg, onlinePlayerNames)

        val managed = ManagedSession(
            player = player,
            playerUuid = uuid,
            sessionId = packet.sessionId,
            decoder = decoder,
            startedAtMs = now,
            maxDurationMs = cfg.limits.maxDurationMs,
            maxBufferBytes = cfg.limits.maxAudioBufferBytes,
            maxPacketsPerSec = cfg.limits.maxPacketsPerSecond,
        )

        activeSessions[uuid] = managed
        metrics.recordStarted()

        val request = AsrSessionRequest(
            sessionId = packet.sessionId,
            playerUuid = uuid,
            playerName = player.name,
            language = resolvedLang,
            hotwords = hotwords,
        )

        val callback = object : AsrSessionCallback {
            override fun onInterim(text: String) {
                if (managed.isClosed) return
                val clean = postProcessor.processInterim(text)
                if (clean.isEmpty() || clean == managed.lastInterimSent) return
                managed.lastInterimSent = clean
                val seg = managed.nextSegmentId()
                sendPacketOnMain(
                    player,
                    TranscriptUpdatePacket(
                        sessionId = packet.sessionId,
                        kind = TranscriptKind.INTERIM,
                        text = clean,
                        segmentId = seg,
                        isSessionComplete = false,
                    ),
                )
            }

            override fun onFinal(text: String, isSessionComplete: Boolean) {
                if (managed.isClosed) return
                val clean = postProcessor.processFinal(text)
                val seg = managed.nextSegmentId()
                if (clean.isNotEmpty() || isSessionComplete) {
                    managed.lastInterimSent = ""
                    sendPacketOnMain(
                        player,
                        TranscriptUpdatePacket(
                            sessionId = packet.sessionId,
                            kind = TranscriptKind.FINAL,
                            text = clean,
                            segmentId = seg,
                            isSessionComplete = isSessionComplete,
                        ),
                    )
                }
                if (isSessionComplete) {
                    managed.markCompleted()
                    val latency = managed.finishLatencyMs()
                    metrics.recordCompleted(latency)
                    lastCompletedAtMs[uuid] = System.currentTimeMillis()
                    activeSessions.remove(uuid, managed)
                    sendPacketOnMain(player, StateUpdatePacket(packet.sessionId, AsrState.IDLE))
                }
            }

            override fun onError(code: AsrErrorCode, detail: String) {
                if (managed.markFailed()) {
                    metrics.recordFailed()
                    activeSessions.remove(uuid, managed)
                    val reason = mapProviderErrorReason(code, detail)
                    sendPacketOnMain(player, ErrorPacket(packet.sessionId, code, reason))
                }
            }
        }

        try {
            val providerSession = currentProvider.openSession(request, callback)
            managed.attachProviderSession(providerSession)
            managed.scheduleWatchdog(cfg.limits.sessionTimeoutSeconds)
            sendPacketOnMain(player, StateUpdatePacket(packet.sessionId, AsrState.LISTENING))
        } catch (e: Exception) {
            activeSessions.remove(uuid, managed)
            managed.closeAndCancel("open_failed")
            metrics.recordFailed()
            plugin.logger.warning("Failed to open ASR provider session for ${player.name}: ${e.message}")
            sendError(player, packet.sessionId, AsrErrorCode.ASR_BACKEND_UNAVAILABLE, "backend-unavailable")
        }
    }

    private fun handleAudioChunk(player: Player, playerUuid: UUID, packet: AudioChunkPacket) {
        val managed = activeSessions[playerUuid] ?: return
        if (managed.sessionId != packet.sessionId || managed.isClosed) return

        managed.enqueueSerial {
            if (managed.isClosed || managed.isFinishing) return@enqueueSerial
            val now = System.currentTimeMillis()

            if (!managed.checkPacketRate(now)) {
                managed.failWithError(
                    AsrErrorCode.RATE_LIMITED,
                    messages.plainError("rate-limited", fallback = "Too many audio packets"),
                )
                return@enqueueSerial
            }

            if (now - managed.startedAtMs > managed.maxDurationMs + 1_500L) {
                managed.failWithError(
                    AsrErrorCode.MAX_DURATION_EXCEEDED,
                    messages.plainError(
                        "max-duration",
                        mapOf("seconds" to (managed.maxDurationMs / 1000).toString()),
                        fallback = "Max phrase duration exceeded",
                    ),
                )
                return@enqueueSerial
            }

            val pcm = try {
                managed.decoder.decodeFramesToPcmLe(packet.frames)
            } catch (e: Exception) {
                plugin.logger.fine("Opus decode error for ${player.name}: ${e.message}")
                managed.failWithError(
                    AsrErrorCode.BAD_AUDIO,
                    messages.plainError("bad-audio", fallback = "Audio decode failed"),
                )
                return@enqueueSerial
            }

            if (pcm.isEmpty()) return@enqueueSerial
            if (!managed.trackPcmBytes(pcm.size)) {
                managed.failWithError(
                    AsrErrorCode.MAX_DURATION_EXCEEDED,
                    messages.plainError(
                        "max-duration",
                        mapOf("seconds" to (managed.maxDurationMs / 1000).toString()),
                        fallback = "Audio buffer limit reached",
                    ),
                )
                return@enqueueSerial
            }

            managed.providerSession?.pushPcm(pcm)
        }
    }

    private fun handleEndOfSpeech(player: Player, playerUuid: UUID, packet: EndOfSpeechPacket) {
        val managed = activeSessions[playerUuid] ?: return
        if (managed.sessionId != packet.sessionId || managed.isClosed) return

        managed.enqueueSerial {
            if (managed.isClosed || !managed.markFinishing()) return@enqueueSerial
            sendPacketOnMain(player, StateUpdatePacket(packet.sessionId, AsrState.PROCESSING))
            managed.providerSession?.finish()
        }
    }

    private fun handleSessionCancel(playerUuid: UUID, packet: SessionCancelPacket) {
        val managed = activeSessions[playerUuid] ?: return
        if (managed.sessionId != packet.sessionId) return
        cancelSessionFor(playerUuid, packet.reason.ifBlank { "client_cancel" })
    }

    private fun cancelSessionFor(playerUuid: UUID, reason: String) {
        val removed = activeSessions.remove(playerUuid) ?: return
        removed.closeAndCancel(reason)
    }

    private fun resolveSessionLanguage(playerUuid: UUID, clientHint: String): String {
        val langs = effectiveAvailableLanguages()
        if (pluginConfig.allowPlayerLanguageOverride) {
            val chosen = languageStore.get(playerUuid)
            if (chosen != null && (langs.isEmpty() || chosen in langs)) {
                return chosen
            }
        }
        val hint = clientHint.trim().lowercase()
        if (hint.isNotEmpty() && hint != "auto" && (langs.isEmpty() || hint in langs)) {
            return hint
        }
        return effectiveDefaultLanguage()
    }

    private fun buildHotwords(cfg: PluginConfig, onlinePlayerNames: List<String>): List<String> {
        val limit = cfg.dictionary.maxHotwords
        if (limit <= 0) return emptyList()
        val combined = LinkedHashSet<String>(limit)
        for (word in cfg.dictionary.hotwords) {
            if (combined.size >= limit) break
            combined.add(word)
        }
        if (cfg.dictionary.includeOnlinePlayers) {
            for (name in onlinePlayerNames) {
                if (combined.size >= limit) break
                if (name.isNotBlank()) combined.add(name)
            }
        }
        return combined.toList()
    }

    private fun mapProviderErrorReason(code: AsrErrorCode, detail: String): String = when (code) {
        AsrErrorCode.ASR_BACKEND_UNAVAILABLE -> messages.plainError("backend-unavailable", fallback = "ASR backend unavailable")
        AsrErrorCode.MAX_DURATION_EXCEEDED -> messages.plainError(
            "max-duration",
            mapOf("seconds" to pluginConfig.limits.maxDurationSeconds.toString()),
            fallback = "Max duration reached",
        )
        AsrErrorCode.BAD_AUDIO -> messages.plainError("bad-audio", fallback = "Bad audio")
        else -> detail.ifBlank { messages.plainError("internal", fallback = "Internal ASR error") }
    }

    private fun sendError(
        player: Player,
        sessionId: Int,
        code: AsrErrorCode,
        messageKey: String,
        placeholders: Map<String, String> = emptyMap(),
    ) {
        val reason = messages.plainError(messageKey, placeholders, fallback = code.name)
        sendPacketOnMain(player, ErrorPacket(sessionId, code, reason))
    }

    private fun sendPacketOnMain(player: Player, packet: ServerToClientPacket) {
        val encoded = try {
            AsrPacketCodec.encode(packet)
        } catch (e: Exception) {
            plugin.logger.warning("Failed to encode ${packet::class.simpleName}: ${e.message}")
            return
        }
        if (!plugin.isEnabled) return
        Bukkit.getScheduler().runTask(
            plugin,
            Runnable {
                if (player.isOnline) {
                    packetSender(player, encoded)
                }
            },
        )
    }

    /**
     * Per-player session with serialized off-thread task execution so Opus frames and `EndOfSpeech`
     * always arrive at the provider in strict FIFO order without blocking the main thread.
     */
    private inner class ManagedSession(
        val player: Player,
        val playerUuid: UUID,
        val sessionId: Int,
        val decoder: OpusPcmDecoder,
        val startedAtMs: Long,
        val maxDurationMs: Int,
        val maxBufferBytes: Int,
        val maxPacketsPerSec: Int,
    ) {
        private val queueLock = Any()
        private val serialQueue = ArrayDeque<Runnable>()
        private var draining = false

        private val closedFlag = AtomicBoolean(false)
        private val finishingFlag = AtomicBoolean(false)
        private val segmentCounter = AtomicInteger(0)

        @Volatile
        var providerSession: AsrProviderSession? = null
            private set

        @Volatile
        var lastInterimSent: String = ""

        @Volatile
        private var finishRequestedAtMs: Long = 0L

        @Volatile
        private var watchdogTask: ScheduledFuture<*>? = null

        private var bufferedPcmBytes: Int = 0
        private var rateWindowStartMs: Long = startedAtMs
        private var packetsInWindow: Int = 0

        val isClosed: Boolean get() = closedFlag.get()
        val isFinishing: Boolean get() = finishingFlag.get()

        fun attachProviderSession(session: AsrProviderSession) {
            providerSession = session
        }

        fun nextSegmentId(): Int = segmentCounter.incrementAndGet()

        fun scheduleWatchdog(timeoutSeconds: Int) {
            watchdogTask = watchdogExecutor.schedule(
                {
                    if (!closedFlag.get()) {
                        failWithError(
                            AsrErrorCode.ASR_BACKEND_UNAVAILABLE,
                            messages.plainError("session-timeout", fallback = "Recognition timed out"),
                        )
                    }
                },
                timeoutSeconds.toLong(),
                TimeUnit.SECONDS,
            )
        }

        fun enqueueSerial(task: Runnable) {
            if (closedFlag.get()) return
            var shouldKick = false
            synchronized(queueLock) {
                if (closedFlag.get()) return
                serialQueue.addLast(task)
                if (!draining) {
                    draining = true
                    shouldKick = true
                }
            }
            if (shouldKick) {
                workerExecutor.execute { drainSerialQueue() }
            }
        }

        private fun drainSerialQueue() {
            while (true) {
                val next = synchronized(queueLock) {
                    if (closedFlag.get() || serialQueue.isEmpty()) {
                        draining = false
                        return
                    }
                    serialQueue.removeFirst()
                }
                try {
                    next.run()
                } catch (e: Exception) {
                    plugin.logger.warning("Session #$sessionId worker error: ${e.message}")
                    failWithError(
                        AsrErrorCode.INTERNAL_ERROR,
                        messages.plainError("internal", fallback = "Internal ASR error"),
                    )
                    return
                }
            }
        }

        fun checkPacketRate(nowMs: Long): Boolean {
            if (nowMs - rateWindowStartMs >= 1_000L) {
                rateWindowStartMs = nowMs
                packetsInWindow = 0
            }
            packetsInWindow++
            return packetsInWindow <= maxPacketsPerSec
        }

        fun trackPcmBytes(added: Int): Boolean {
            bufferedPcmBytes += added
            return bufferedPcmBytes <= maxBufferBytes
        }

        fun markFinishing(): Boolean {
            if (!finishingFlag.compareAndSet(false, true)) return false
            finishRequestedAtMs = System.currentTimeMillis()
            return true
        }

        fun finishLatencyMs(): Long {
            val base = if (finishRequestedAtMs > 0L) finishRequestedAtMs else startedAtMs
            return (System.currentTimeMillis() - base).coerceAtLeast(0L)
        }

        fun markCompleted() {
            closedFlag.set(true)
            watchdogTask?.cancel(false)
            synchronized(queueLock) { serialQueue.clear() }
        }

        fun markFailed(): Boolean {
            if (!closedFlag.compareAndSet(false, true)) return false
            watchdogTask?.cancel(false)
            synchronized(queueLock) { serialQueue.clear() }
            return true
        }

        fun failWithError(code: AsrErrorCode, reason: String) {
            if (!markFailed()) return
            activeSessions.remove(playerUuid, this)
            metrics.recordFailed()
            runCatching { providerSession?.cancel(code.name.lowercase()) }
            sendPacketOnMain(player, ErrorPacket(sessionId, code, reason))
        }

        fun closeAndCancel(reason: String) {
            if (!closedFlag.compareAndSet(false, true)) return
            watchdogTask?.cancel(false)
            synchronized(queueLock) { serialQueue.clear() }
            runCatching { providerSession?.cancel(reason) }
        }
    }

    companion object {
        const val PERM_USE = "sqdasr.use"
        const val PERM_BYPASS_COOLDOWN = "sqdasr.bypass.cooldown"
        const val PERM_ADMIN = "sqdasr.admin"
    }
}
