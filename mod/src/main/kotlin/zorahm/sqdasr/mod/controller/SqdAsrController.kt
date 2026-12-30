package zorahm.sqdasr.mod.controller

import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.ChatScreen
import net.minecraft.network.chat.Component
import net.minecraft.util.StringUtil
import org.apache.commons.lang3.StringUtils
import org.slf4j.LoggerFactory
import zorahm.sqdasr.mod.audio.CaptureConfig
import zorahm.sqdasr.mod.audio.MicrophoneCapture
import zorahm.sqdasr.mod.audio.MicrophoneListener
import zorahm.sqdasr.mod.audio.RmsEqualizerModel
import zorahm.sqdasr.mod.config.ConfigManager
import zorahm.sqdasr.mod.config.HotkeyMode
import zorahm.sqdasr.mod.config.MockMode
import zorahm.sqdasr.mod.config.QuickDictateAction
import zorahm.sqdasr.mod.editor.AsrApplyResult
import zorahm.sqdasr.mod.editor.ExpandedChatEditorScreen
import zorahm.sqdasr.mod.editor.MultilineTextModel
import zorahm.sqdasr.mod.mixin.EditBoxAccessor
import zorahm.sqdasr.mod.network.AsrTransport
import zorahm.sqdasr.mod.network.AsrTransportListener
import zorahm.sqdasr.mod.network.LocalTcpTransport
import zorahm.sqdasr.mod.network.MockAsrTransport
import zorahm.sqdasr.mod.network.PluginChannelTransport
import zorahm.sqdasr.mod.ui.WordPopAnimator
import zorahm.sqdasr.protocol.AsrErrorCode
import zorahm.sqdasr.protocol.AsrServerMode
import zorahm.sqdasr.protocol.AsrState
import zorahm.sqdasr.protocol.AudioCodec
import zorahm.sqdasr.protocol.ErrorPacket
import zorahm.sqdasr.protocol.ServerConfigPacket
import zorahm.sqdasr.protocol.StateUpdatePacket
import zorahm.sqdasr.protocol.TranscriptKind
import zorahm.sqdasr.protocol.TranscriptUpdatePacket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.exp

enum class DictationSurface {
    NONE,
    CHAT_SCREEN,
    EDITOR_SCREEN,
    QUICK_DICTATE,
}

interface EditorDictationHost {
    val textModel: MultilineTextModel
    fun onEditorAsrFinalApplied(result: AsrApplyResult)
}

/**
 * Central client-side state machine coordinating microphone capture, transport routing
 * (Plugin Messaging vs. Mock), ChatScreen insertion, Quick Dictate HUD, and smooth delta-time animations.
 */
class SqdAsrController(
    val configManager: ConfigManager,
    val pluginTransport: PluginChannelTransport,
    val localTransport: LocalTcpTransport,
    val mockTransport: MockAsrTransport,
) : AsrTransportListener, MicrophoneListener {

    private val logger = LoggerFactory.getLogger("sqdasr")
    private val sessionCounter = AtomicInteger(1)

    val microphoneCapture = MicrophoneCapture()
    val equalizerModel = RmsEqualizerModel()
    val chatWordPopAnimator = WordPopAnimator()
    val editorWordPopAnimator = WordPopAnimator()
    val quickWordPopAnimator = WordPopAnimator()

    var activeTransport: AsrTransport? = null
        private set

    var serverConfig: ServerConfigPacket? = null
        private set

    var state: AsrState = AsrState.IDLE
        private set

    var surface: DictationSurface = DictationSurface.NONE
        private set

    var errorCode: AsrErrorCode? = null
        private set

    var errorReason: String? = null
        private set

    var errorSinceMs: Long = 0L
        private set

    var activeSessionId: Int = 0
        private set

    var sessionStartedAtMs: Long = 0L
        private set

    private var lastSessionCompletedAtMs: Long = 0L
    private var handshakeDeadlineMs: Long = 0L
    private var lastHelloAttemptMs: Long = 0L
    private var awaitingServerHandshake: Boolean = false
    private var serverConfigConfirmed: Boolean = false

    // ChatScreen attachment & live draft tracking
    var attachedChatScreen: ChatScreen? = null
        private set
    var attachedChatInput: EditBox? = null
        private set
    var suppressChatEditDetection: Boolean = false
        private set
    var chatInterimText: String = ""
        private set
    private var pendingChatCursorRestore: Pair<Int, Int>? = null

    // ExpandedChatEditorScreen attachment & targeted redictation state
    var attachedEditorHost: EditorDictationHost? = null
        private set
    var editorInterimText: String = ""
        private set
    var editorTargetStart: Int = 0
        private set
    var editorTargetEnd: Int = 0
        private set

    // Quick Dictate HUD state
    var quickCommittedText: String = ""
        private set
    var quickInterimText: String = ""
        private set
    var quickAutoSendText: String = ""
        private set
    var quickAutoSendDeadlineMs: Long = 0L
        private set
    var quickAutoSendWindowMs: Long = 0L
        private set

    // Smooth deltaTime-driven UI visibility values (0..1)
    var chatPillVisibility: Float = 0f
        private set
    var quickHudVisibility: Float = 0f
        private set
    var processingElapsedMs: Long = 0L
        private set

    private var lastAnimationNanoTime: Long = 0L
    private var wasHotkeyDown: Boolean = false

    val isUsingMockTransport: Boolean
        get() = activeTransport?.isMock == true

    val isUsingLocalWorker: Boolean
        get() = activeTransport?.isLocalWorker == true

    val isUsingServerPlugin: Boolean
        get() = activeTransport === pluginTransport && serverConfigConfirmed

    val isQuickAutoSendArmed: Boolean
        get() = quickAutoSendDeadlineMs > 0L && quickAutoSendText.isNotEmpty()

    fun nowMs(): Long = System.nanoTime() / 1_000_000L

    fun onWorldJoin(minecraft: Minecraft) {
        cancelActiveSession("world_join")
        clearError()
        serverConfig = null
        rebindTransport(minecraft)
    }

    fun onWorldDisconnect() {
        cancelActiveSession("disconnect")
        clearQuickAutoSend()
        clearError()
        awaitingServerHandshake = false
        handshakeDeadlineMs = 0L
        serverConfigConfirmed = false
        pluginTransport.setAlwaysListener(null)
        activeTransport?.disconnect()
        activeTransport = null
        serverConfig = null
    }

    fun onServerChannelRegistered(minecraft: Minecraft) {
        val mode = configManager.current.mockMode
        if (mode == MockMode.ALWAYS || mode == MockMode.LOCAL_WORKER) return
        if (minecraft.isLocalServer) return
        pluginTransport.setAlwaysListener(this)
        lastHelloAttemptMs = nowMs()
        pluginTransport.sendHello()
    }

    fun rebindTransport(minecraft: Minecraft) {
        activeTransport?.disconnect()
        serverConfig = null
        serverConfigConfirmed = false
        awaitingServerHandshake = false
        handshakeDeadlineMs = 0L
        lastHelloAttemptMs = 0L

        val cfg = configManager.current
        when (cfg.mockMode) {
            MockMode.ALWAYS -> {
                pluginTransport.setAlwaysListener(null)
                activateMockTransport()
            }

            MockMode.LOCAL_WORKER -> {
                pluginTransport.setAlwaysListener(null)
                activateLocalWorker(fallbackToMock = false)
            }

            MockMode.AUTO -> {
                if (minecraft.isLocalServer || minecraft.connection == null) {
                    pluginTransport.setAlwaysListener(null)
                    activateLocalWorker(fallbackToMock = true)
                } else {
                    activeTransport = pluginTransport
                    awaitingServerHandshake = true
                    handshakeDeadlineMs = nowMs() + HANDSHAKE_TIMEOUT_MS
                    lastHelloAttemptMs = nowMs()
                    pluginTransport.connect(this)
                }
            }

            MockMode.NEVER -> {
                activeTransport = pluginTransport
                awaitingServerHandshake = true
                handshakeDeadlineMs = nowMs() + HANDSHAKE_TIMEOUT_MS
                lastHelloAttemptMs = nowMs()
                pluginTransport.connect(this)
            }
        }
    }

    private fun activateLocalWorker(fallbackToMock: Boolean) {
        awaitingServerHandshake = false
        handshakeDeadlineMs = 0L
        pluginTransport.disconnect()
        mockTransport.disconnect()
        activeTransport = localTransport
        localTransport.connect(this) {
            if (activeTransport === localTransport && fallbackToMock) {
                activateMockTransport()
            }
        }
    }

    private fun activateMockTransport() {
        awaitingServerHandshake = false
        handshakeDeadlineMs = 0L
        pluginTransport.disconnect()
        localTransport.disconnect()
        activeTransport = mockTransport
        mockTransport.connect(this)
        logger.info("sqdasr transport active: MockAsrTransport")
    }

    // --- ChatScreen lifecycle ---

    fun onChatScreenAttached(screen: ChatScreen, input: EditBox) {
        attachedChatScreen = screen
        attachedChatInput = input
        chatInterimText = ""
        chatWordPopAnimator.clear()
        // If quick dictate was running when user opened chat, cancel cleanly.
        if (surface == DictationSurface.QUICK_DICTATE) {
            cancelActiveSession("chat_opened")
        }
        clearQuickAutoSend()

        val pendingCursor = pendingChatCursorRestore
        if (pendingCursor != null) {
            pendingChatCursorRestore = null
            val len = input.value.length
            val restoredCursor = pendingCursor.first.coerceIn(0, len)
            val restoredAnchor = pendingCursor.second.coerceIn(0, len)
            suppressChatEditDetection = true
            try {
                input.setCursorPosition(restoredCursor)
                input.setHighlightPos(restoredAnchor)
            } finally {
                suppressChatEditDetection = false
            }
        }
    }

    fun onChatScreenClosed(screen: ChatScreen) {
        if (attachedChatScreen === screen) {
            if (surface == DictationSurface.CHAT_SCREEN && (state == AsrState.LISTENING || state == AsrState.PROCESSING)) {
                cancelActiveSession("chat_closed")
            }
            attachedChatScreen = null
            attachedChatInput = null
            chatInterimText = ""
            chatWordPopAnimator.clear()
        }
    }

    fun openExpandedEditorFromChat(input: EditBox) {
        val accessor = input as EditBoxAccessor
        val currentText = input.value
        val cursorPos = accessor.sqdasr_getCursorPos().coerceIn(0, currentText.length)
        val anchorPos = accessor.sqdasr_getHighlightPos().coerceIn(0, currentText.length)
        if (surface == DictationSurface.CHAT_SCREEN && (state == AsrState.LISTENING || state == AsrState.PROCESSING)) {
            cancelActiveSession("opened_editor")
        }
        Minecraft.getInstance().setScreen(
            ExpandedChatEditorScreen(
                initialText = currentText,
                initialCursor = cursorPos,
                initialAnchor = anchorPos,
            ),
        )
    }

    fun returnFromEditorToChat(text: String, cursor: Int, anchor: Int) {
        if (surface == DictationSurface.EDITOR_SCREEN && (state == AsrState.LISTENING || state == AsrState.PROCESSING)) {
            cancelActiveSession("returned_to_chat")
        }
        pendingChatCursorRestore = cursor to anchor
        Minecraft.getInstance().setScreen(ChatScreen(text, false))
    }

    fun onEditorAttached(host: EditorDictationHost) {
        attachedEditorHost = host
        editorInterimText = ""
        editorTargetStart = host.textModel.selectionStart
        editorTargetEnd = host.textModel.selectionEnd
        editorWordPopAnimator.clear()
        if (surface == DictationSurface.QUICK_DICTATE || surface == DictationSurface.CHAT_SCREEN) {
            cancelActiveSession("editor_opened")
        }
        clearQuickAutoSend()
    }

    fun onEditorClosed(host: EditorDictationHost) {
        if (attachedEditorHost === host) {
            if (surface == DictationSurface.EDITOR_SCREEN && (state == AsrState.LISTENING || state == AsrState.PROCESSING)) {
                cancelActiveSession("editor_closed")
            }
            attachedEditorHost = null
            editorInterimText = ""
            editorWordPopAnimator.clear()
        }
    }

    fun onEditorMicButtonClicked() {
        val host = attachedEditorHost ?: return
        when (state) {
            AsrState.LISTENING -> finishListening()
            AsrState.PROCESSING -> cancelActiveSession("user_cancelled")
            AsrState.IDLE, AsrState.ERROR -> {
                editorTargetStart = host.textModel.selectionStart
                editorTargetEnd = host.textModel.selectionEnd
                startDictation(DictationSurface.EDITOR_SCREEN)
            }
        }
    }

    fun onUserManualEditorEdit() {
        if (editorInterimText.isNotEmpty()) {
            editorInterimText = ""
        }
        editorWordPopAnimator.clear()
        if (surface == DictationSurface.EDITOR_SCREEN && (state == AsrState.LISTENING || state == AsrState.PROCESSING)) {
            cancelActiveSession("user_manual_edit")
        }
    }

    fun sendChatMessageFromEditor(minecraft: Minecraft, rawText: String) {
        if (surface == DictationSurface.EDITOR_SCREEN && (state == AsrState.LISTENING || state == AsrState.PROCESSING)) {
            cancelActiveSession("editor_sent")
        }
        val normalized = StringUtil.trimChatMessage(StringUtils.normalizeSpace(rawText.trim()))
        if (normalized.isNotEmpty()) {
            sendChatOrCommand(minecraft, normalized)
        }
        minecraft.setScreen(null)
    }

    /**
     * Called when the user clicks the microphone button docked inside ChatScreen.
     */
    fun onChatMicButtonClicked() {
        when (state) {
            AsrState.LISTENING -> finishListening()
            AsrState.PROCESSING -> cancelActiveSession("user_cancelled")
            AsrState.IDLE, AsrState.ERROR -> startDictation(DictationSurface.CHAT_SCREEN)
        }
    }

    /**
     * Called when the user manually types or presses Backspace/Delete inside ChatScreen.
     * Never fights user input: immediately clears grey draft and detaches/cancels active insertion.
     */
    fun onUserManualChatEdit() {
        if (suppressChatEditDetection) return
        if (chatInterimText.isNotEmpty()) {
            chatInterimText = ""
        }
        chatWordPopAnimator.clear()
        if (surface == DictationSurface.CHAT_SCREEN && (state == AsrState.LISTENING || state == AsrState.PROCESSING)) {
            cancelActiveSession("user_manual_edit")
        }
    }

    // --- Tick, Hotkey & Escape handling ---

    fun onClientTick(minecraft: Minecraft, quickDictateKey: KeyMapping) {
        val now = nowMs()

        // 1. Handshake retry & timeout check for AUTO / NEVER modes on Paper servers
        if (awaitingServerHandshake && serverConfig == null) {
            if (now - lastHelloAttemptMs >= 400L && pluginTransport.canSendNow()) {
                lastHelloAttemptMs = now
                pluginTransport.sendHello()
            }
            if (now >= handshakeDeadlineMs) {
                awaitingServerHandshake = false
                if (configManager.current.mockMode == MockMode.AUTO) {
                    logger.info("No sqdasr server plugin response within {} ms; checking local TinyASR worker.", HANDSHAKE_TIMEOUT_MS)
                    activateLocalWorker(fallbackToMock = true)
                }
            }
        }

        // 2. Enforce server maxPhraseDurationMs
        if (state == AsrState.LISTENING && activeSessionId != 0) {
            val maxDur = serverConfig?.maxPhraseDurationMs ?: DEFAULT_MAX_PHRASE_MS
            if (maxDur > 0 && (now - sessionStartedAtMs) >= maxDur) {
                finishListening()
            }
        }

        // 3. Auto-send countdown completion for Quick Dictate
        if (isQuickAutoSendArmed && now >= quickAutoSendDeadlineMs) {
            val textToSend = quickAutoSendText
            clearQuickAutoSend()
            sendChatOrCommand(minecraft, textToSend)
        }

        // 4. Quick Dictate hotkey (only while in-game with no screen blocking WASD/look)
        val inGameFree = minecraft.player != null && minecraft.screen == null
        if (!inGameFree) {
            // Drain stray clicks while a screen is open.
            while (quickDictateKey.consumeClick()) {
                // no-op
            }
            if (wasHotkeyDown && surface == DictationSurface.QUICK_DICTATE && state == AsrState.LISTENING &&
                configManager.current.hotkeyMode == HotkeyMode.HOLD
            ) {
                finishListening()
            }
            wasHotkeyDown = false
            return
        }

        val isDown = quickDictateKey.isDown
        var clickedCount = 0
        while (quickDictateKey.consumeClick()) {
            clickedCount++
        }

        when (configManager.current.hotkeyMode) {
            HotkeyMode.HOLD -> {
                if ((isDown && !wasHotkeyDown) || (clickedCount > 0 && !isDown && !wasHotkeyDown)) {
                    clearQuickAutoSend()
                    if (state == AsrState.IDLE || state == AsrState.ERROR) {
                        startDictation(DictationSurface.QUICK_DICTATE)
                    }
                } else if (!isDown && wasHotkeyDown) {
                    if (surface == DictationSurface.QUICK_DICTATE && state == AsrState.LISTENING) {
                        finishListening()
                    }
                }
            }

            HotkeyMode.TOGGLE -> {
                if (clickedCount > 0) {
                    when {
                        isQuickAutoSendArmed -> {
                            clearQuickAutoSend()
                            startDictation(DictationSurface.QUICK_DICTATE)
                        }

                        state == AsrState.IDLE || state == AsrState.ERROR -> {
                            startDictation(DictationSurface.QUICK_DICTATE)
                        }

                        surface == DictationSurface.QUICK_DICTATE && state == AsrState.LISTENING -> {
                            finishListening()
                        }

                        surface == DictationSurface.QUICK_DICTATE && state == AsrState.PROCESSING -> {
                            cancelActiveSession("toggle_cancel")
                        }
                    }
                }
            }
        }
        wasHotkeyDown = isDown
    }

    /**
     * Intercepts `Esc` while in-game (`screen == null`) so pressing Esc cancels an active
     * Quick Dictate session or armed auto-send countdown without opening the Pause screen.
     */
    fun handleIngameEscape(): Boolean {
        if (isQuickAutoSendArmed) {
            clearQuickAutoSend()
            return true
        }
        if (surface == DictationSurface.QUICK_DICTATE && (state == AsrState.LISTENING || state == AsrState.PROCESSING)) {
            cancelActiveSession("escape_pressed")
            return true
        }
        return false
    }

    // --- Session operations ---

    fun startDictation(targetSurface: DictationSurface) {
        val minecraft = Minecraft.getInstance()
        val now = nowMs()

        // Ensure transport is bound (important when config changed or in singleplayer)
        if (activeTransport == null) {
            rebindTransport(minecraft)
        }

        val transport = activeTransport
        if (transport == null) {
            enterError(AsrErrorCode.SERVER_UNSUPPORTED, Component.translatable("sqdasr.error.server_unsupported").string)
            return
        }

        if (!transport.isMock) {
            if (transport.isLocalWorker && !localTransport.isConnected) {
                activateLocalWorker(fallbackToMock = false)
                enterError(
                    AsrErrorCode.ASR_BACKEND_UNAVAILABLE,
                    Component.translatable("sqdasr.error.local_worker_offline").string,
                )
                return
            }
            val cfg = serverConfig
            if (cfg == null) {
                val msgKey = if (transport.isLocalWorker) {
                    "sqdasr.error.local_worker_offline"
                } else {
                    "sqdasr.error.server_unsupported"
                }
                enterError(AsrErrorCode.SERVER_UNSUPPORTED, Component.translatable(msgKey).string)
                return
            }
            if (!cfg.enabled || cfg.mode == AsrServerMode.DISABLED) {
                enterError(AsrErrorCode.DISABLED_BY_SERVER, Component.translatable("sqdasr.error.disabled_by_server").string)
                return
            }
        }

        val cooldownMs = serverConfig?.cooldownMs ?: 0
        if (cooldownMs > 0 && lastSessionCompletedAtMs > 0L && (now - lastSessionCompletedAtMs) < cooldownMs) {
            val remainingSec = ((cooldownMs - (now - lastSessionCompletedAtMs)) / 100.0).coerceAtLeast(0.1) / 10.0
            enterError(
                AsrErrorCode.COOLDOWN_ACTIVE,
                "${Component.translatable("sqdasr.error.cooldown").string} (${String.format("%.1f", remainingSec)}s)",
            )
            return
        }

        clearError()
        clearQuickAutoSend()

        val sessionId = sessionCounter.incrementAndGet()
        activeSessionId = sessionId
        surface = targetSurface
        sessionStartedAtMs = now
        chatInterimText = ""
        editorInterimText = ""
        if (targetSurface == DictationSurface.QUICK_DICTATE) {
            quickCommittedText = ""
            quickInterimText = ""
            quickWordPopAnimator.clear()
        }

        val userConfig = configManager.current
        val negotiatedCodec = serverConfig?.selectedCodec
            ?: if (transport.isLocalWorker) AudioCodec.PCM_S16LE_16K_MONO else AudioCodec.OPUS_16K_MONO
        val captureCfg = CaptureConfig(
            deviceName = userConfig.microphoneName,
            vadThresholdRms = userConfig.vadThresholdRms,
            silenceHangoverMs = userConfig.silenceHangoverMs,
            opusBitrateBps = userConfig.opusBitrateBps,
            framesPerChunk = userConfig.framesPerChunk,
            codec = negotiatedCodec,
            streamSilence = transport.isLocalWorker,
        )

        val micStarted = microphoneCapture.start(sessionId, captureCfg, this)
        if (!micStarted) {
            // onCaptureError already transitioned UI cleanly into ERROR
            activeSessionId = 0
            surface = DictationSurface.NONE
            return
        }

        state = AsrState.LISTENING
        equalizerModel.reset()
        transport.startSession(sessionId, userConfig.languageHint, negotiatedCodec)
    }

    fun finishListening() {
        if (state != AsrState.LISTENING || activeSessionId == 0) return
        val sessionId = activeSessionId
        val lastSeq = microphoneCapture.lastSequenceSent
        microphoneCapture.stop()
        state = AsrState.PROCESSING
        processingElapsedMs = 0L
        activeTransport?.endOfSpeech(sessionId, lastSeq)
    }

    fun cancelActiveSession(reason: String) {
        val sessionId = activeSessionId
        activeSessionId = 0
        microphoneCapture.stop()
        if (sessionId != 0) {
            activeTransport?.cancelSession(sessionId, reason)
        }
        chatInterimText = ""
        editorInterimText = ""
        quickCommittedText = ""
        quickInterimText = ""
        quickWordPopAnimator.clear()
        if (state == AsrState.LISTENING || state == AsrState.PROCESSING) {
            state = AsrState.IDLE
        }
        surface = DictationSurface.NONE
        equalizerModel.reset()
    }

    fun clearError() {
        errorCode = null
        errorReason = null
        if (state == AsrState.ERROR) {
            state = AsrState.IDLE
        }
    }

    private fun clearQuickAutoSend() {
        quickAutoSendText = ""
        quickAutoSendDeadlineMs = 0L
        quickAutoSendWindowMs = 0L
    }

    private fun enterError(code: AsrErrorCode, message: String) {
        microphoneCapture.stop()
        activeSessionId = 0
        chatInterimText = ""
        editorInterimText = ""
        quickInterimText = ""
        state = AsrState.ERROR
        errorCode = code
        errorReason = message
        errorSinceMs = nowMs()
        equalizerModel.reset()
    }

    // --- MicrophoneListener callbacks (called from audio capture thread) ---

    override fun onAudioChunk(
        sessionId: Int,
        sequence: Int,
        opusFrames: List<ByteArray>,
        speechActive: Boolean,
        rmsLevel: Float,
    ) {
        if (sessionId != activeSessionId || state != AsrState.LISTENING) return
        val transport = activeTransport ?: return
        if (transport.isMock || transport.isLocalWorker) {
            transport.sendAudioChunk(sessionId, sequence, opusFrames, speechActive, rmsLevel)
        } else {
            Minecraft.getInstance().execute {
                if (sessionId == activeSessionId && state == AsrState.LISTENING) {
                    transport.sendAudioChunk(sessionId, sequence, opusFrames, speechActive, rmsLevel)
                }
            }
        }
    }

    override fun onCaptureError(sessionId: Int, code: AsrErrorCode, detail: String) {
        Minecraft.getInstance().execute {
            if (sessionId != activeSessionId && activeSessionId != 0) return@execute
            if (activeSessionId != 0) {
                activeTransport?.cancelSession(activeSessionId, "mic_error")
            }
            val localized = when (code) {
                AsrErrorCode.MIC_UNAVAILABLE -> Component.translatable("sqdasr.error.mic_unavailable").string
                AsrErrorCode.MIC_BUSY -> Component.translatable("sqdasr.error.mic_busy").string
                else -> Component.translatable("sqdasr.error.mic_capture").string
            }
            enterError(code, localized)
        }
    }

    // --- AsrTransportListener callbacks (always invoked on main client thread) ---

    override fun onServerConfig(packet: ServerConfigPacket) {
        // If Paper server responded (even after initial fallback or after /sqdasr reload),
        // seamlessly promote activeTransport to PluginChannelTransport when mockMode allows.
        val isFromRealServer = !packet.serverVersion.startsWith("mock") && !packet.serverVersion.startsWith("tinyasr-v")
        val mode = configManager.current.mockMode
        if (isFromRealServer && (mode == MockMode.AUTO || mode == MockMode.NEVER)) {
            if (activeTransport !== pluginTransport) {
                localTransport.disconnect()
                mockTransport.disconnect()
                activeTransport = pluginTransport
                logger.info("Promoted sqdasr transport to server PluginChannelTransport (server={}).", packet.serverVersion)
            }
            serverConfigConfirmed = true
        }

        serverConfig = packet
        awaitingServerHandshake = false
        if (!packet.enabled || packet.mode == AsrServerMode.DISABLED) {
            if (state == AsrState.LISTENING || state == AsrState.PROCESSING) {
                cancelActiveSession("disabled_by_server")
            }
        }
    }

    override fun onStateUpdate(packet: StateUpdatePacket) {
        if (packet.sessionId != 0 && packet.sessionId != activeSessionId) return
        when (packet.state) {
            AsrState.LISTENING -> {
                if (state != AsrState.ERROR) {
                    state = AsrState.LISTENING
                }
            }

            AsrState.PROCESSING -> {
                microphoneCapture.stop()
                state = AsrState.PROCESSING
                processingElapsedMs = 0L
            }

            AsrState.IDLE -> {
                completeSessionLifecycle()
            }

            AsrState.ERROR -> {
                if (state != AsrState.ERROR) {
                    enterError(AsrErrorCode.UNKNOWN, Component.translatable("sqdasr.status.error").string)
                }
            }
        }
    }

    override fun onTranscriptUpdate(packet: TranscriptUpdatePacket) {
        if (packet.sessionId != activeSessionId) return
        val text = packet.text.trim()

        when (surface) {
            DictationSurface.CHAT_SCREEN -> handleChatTranscript(packet.kind, text, packet.isSessionComplete)
            DictationSurface.EDITOR_SCREEN -> handleEditorTranscript(packet.kind, text, packet.isSessionComplete)
            DictationSurface.QUICK_DICTATE -> handleQuickTranscript(packet.kind, text, packet.isSessionComplete)
            DictationSurface.NONE -> Unit
        }

        if (packet.isSessionComplete) {
            completeSessionLifecycle()
        }
    }

    override fun onError(packet: ErrorPacket) {
        if (packet.sessionId != 0 && packet.sessionId != activeSessionId) return
        val fallback = when (packet.code) {
            AsrErrorCode.DISABLED_BY_SERVER -> Component.translatable("sqdasr.error.disabled_by_server").string
            AsrErrorCode.COOLDOWN_ACTIVE -> Component.translatable("sqdasr.error.cooldown").string
            AsrErrorCode.MAX_DURATION_EXCEEDED -> Component.translatable("sqdasr.error.max_duration").string
            else -> Component.translatable("sqdasr.status.error").string
        }
        enterError(packet.code, packet.reason.ifBlank { fallback })
    }

    // --- Transcript application ---

    private fun handleChatTranscript(kind: TranscriptKind, text: String, isComplete: Boolean) {
        val input = attachedChatInput ?: return
        when (kind) {
            TranscriptKind.INTERIM -> {
                chatInterimText = text
            }

            TranscriptKind.FINAL -> {
                chatInterimText = ""
                if (text.isNotEmpty()) {
                    insertFinalIntoChatInput(input, text)
                }
                if (isComplete) {
                    chatInterimText = ""
                }
            }
        }
    }

    private fun insertFinalIntoChatInput(input: EditBox, rawText: String) {
        val value = input.value
        val cursor = input.cursorPosition.coerceIn(0, value.length)
        val charBefore = if (cursor > 0) value[cursor - 1] else null
        val charAfter = if (cursor < value.length) value[cursor] else null

        val startsWithPunct = rawText.isNotEmpty() && rawText[0] in ",.!?:;)"
        val needsLeadingSpace = charBefore != null && !charBefore.isWhitespace() && !startsWithPunct
        val needsTrailingSpace = charAfter != null && !charAfter.isWhitespace()

        val piece = buildString {
            if (needsLeadingSpace) append(' ')
            append(rawText)
            if (needsTrailingSpace) append(' ')
        }

        val insertStart = cursor
        suppressChatEditDetection = true
        try {
            input.insertText(piece)
        } finally {
            suppressChatEditDetection = false
        }

        val insertedLen = (input.cursorPosition - insertStart).coerceAtLeast(0)
        if (insertedLen > 0) {
            val actualSlice = input.value.substring(insertStart, (insertStart + insertedLen).coerceAtMost(input.value.length))
            chatWordPopAnimator.registerInsertedWords(insertStart, actualSlice, nowMs())
        }
    }

    private fun handleEditorTranscript(kind: TranscriptKind, text: String, isComplete: Boolean) {
        val host = attachedEditorHost ?: return
        when (kind) {
            TranscriptKind.INTERIM -> {
                editorInterimText = text
            }

            TranscriptKind.FINAL -> {
                editorInterimText = ""
                if (text.isNotEmpty()) {
                    val now = nowMs()
                    val result = host.textModel.applyAsrFinal(
                        rawTranscript = text,
                        targetStart = editorTargetStart,
                        targetEnd = editorTargetEnd,
                        nowMs = now,
                    )
                    editorTargetStart = result.insertedEnd
                    editorTargetEnd = result.insertedEnd
                    if (result.insertedText.isNotEmpty()) {
                        editorWordPopAnimator.registerInsertedWords(result.insertedStart, result.insertedText, now)
                    }
                    host.onEditorAsrFinalApplied(result)
                }
                if (isComplete) {
                    editorInterimText = ""
                }
            }
        }
    }

    private fun handleQuickTranscript(kind: TranscriptKind, text: String, isComplete: Boolean) {
        when (kind) {
            TranscriptKind.INTERIM -> {
                quickInterimText = text
            }

            TranscriptKind.FINAL -> {
                quickInterimText = ""
                if (text.isNotEmpty()) {
                    val baseIndex = quickCommittedText.length
                    val needsSpace = quickCommittedText.isNotEmpty() &&
                        !quickCommittedText.last().isWhitespace() &&
                        text[0] !in ",.!?:;)"
                    val piece = if (needsSpace) " $text" else text
                    quickCommittedText += piece
                    quickWordPopAnimator.registerInsertedWords(baseIndex, piece, nowMs())
                }
                if (isComplete) {
                    finalizeQuickDictateResult(quickCommittedText.trim())
                }
            }
        }
    }

    private fun finalizeQuickDictateResult(finalText: String) {
        if (finalText.isEmpty()) return
        val minecraft = Minecraft.getInstance()
        val cfg = configManager.current
        when (cfg.quickDictateAction) {
            QuickDictateAction.OPEN_CHAT -> {
                // Mark session complete before opening ChatScreen so onChatScreenAttached does not cancel it.
                activeSessionId = 0
                surface = DictationSurface.NONE
                state = AsrState.IDLE
                quickCommittedText = ""
                quickInterimText = ""
                quickWordPopAnimator.clear()
                minecraft.setScreen(ChatScreen(finalText, false))
            }

            QuickDictateAction.OPEN_EDITOR -> {
                activeSessionId = 0
                surface = DictationSurface.NONE
                state = AsrState.IDLE
                quickCommittedText = ""
                quickInterimText = ""
                quickWordPopAnimator.clear()
                minecraft.setScreen(
                    ExpandedChatEditorScreen(
                        initialText = finalText,
                        initialCursor = finalText.length,
                        initialAnchor = finalText.length,
                    ),
                )
            }

            QuickDictateAction.AUTO_SEND -> {
                quickAutoSendText = finalText
                quickAutoSendWindowMs = cfg.quickDictateCancelWindowMs.toLong()
                quickAutoSendDeadlineMs = nowMs() + quickAutoSendWindowMs
            }
        }
    }

    private fun completeSessionLifecycle() {
        microphoneCapture.stop()
        activeSessionId = 0
        lastSessionCompletedAtMs = nowMs()
        chatInterimText = ""
        editorInterimText = ""
        if (state != AsrState.ERROR) {
            state = AsrState.IDLE
        }
        if (!isQuickAutoSendArmed) {
            quickCommittedText = ""
            quickInterimText = ""
            quickWordPopAnimator.clear()
        }
        surface = DictationSurface.NONE
        equalizerModel.reset()
    }

    private fun sendChatOrCommand(minecraft: Minecraft, rawText: String) {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return
        val player = minecraft.player ?: return
        minecraft.gui.chat.addRecentChat(trimmed)
        if (trimmed.startsWith("/")) {
            player.connection.sendCommand(trimmed.substring(1))
        } else {
            player.connection.sendChat(trimmed)
        }
    }

    // --- Frame-rate independent deltaTime animation step ---

    fun updateAnimations(chatButtonHovered: Boolean = false) {
        val nowNano = System.nanoTime()
        val dtMs = if (lastAnimationNanoTime == 0L) {
            16.0
        } else {
            ((nowNano - lastAnimationNanoTime) / 1_000_000.0).coerceIn(0.0, 100.0)
        }
        lastAnimationNanoTime = nowNano
        if (dtMs <= 0.0) return

        val now = nowNano / 1_000_000L
        equalizerModel.update(microphoneCapture.latestRms, state == AsrState.LISTENING, dtMs)

        if (state == AsrState.PROCESSING) {
            processingElapsedMs += dtMs.toLong()
        }

        val chatErrorRecently = state == AsrState.ERROR && (now - errorSinceMs) < 3_500L
        val wantChatPill = attachedChatScreen != null && (
            (surface == DictationSurface.CHAT_SCREEN && (state == AsrState.LISTENING || state == AsrState.PROCESSING)) ||
                chatErrorRecently ||
                (state == AsrState.ERROR && chatButtonHovered)
            )
        chatPillVisibility = approachExp(chatPillVisibility, if (wantChatPill) 1f else 0f, dtMs, 48.0)

        val quickErrorRecently = attachedChatScreen == null && attachedEditorHost == null && state == AsrState.ERROR && (now - errorSinceMs) < 3_000L
        val wantQuickHud = attachedChatScreen == null && attachedEditorHost == null && (
            (surface == DictationSurface.QUICK_DICTATE && (state == AsrState.LISTENING || state == AsrState.PROCESSING)) ||
                isQuickAutoSendArmed ||
                quickErrorRecently
            )
        quickHudVisibility = approachExp(quickHudVisibility, if (wantQuickHud) 1f else 0f, dtMs, 52.0)

        chatWordPopAnimator.pruneExpired(now)
        editorWordPopAnimator.pruneExpired(now)
        quickWordPopAnimator.pruneExpired(now)
    }

    fun shutdown() {
        cancelActiveSession("shutdown")
        localTransport.disconnect()
        mockTransport.shutdown()
    }

    private fun approachExp(current: Float, target: Float, dtMs: Double, tauMs: Double): Float {
        val alpha = (1.0 - exp(-dtMs / tauMs)).toFloat()
        val next = current + (target - current) * alpha
        return if (kotlin.math.abs(target - next) < 0.004f) target else next
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 2_400L
        private const val DEFAULT_MAX_PHRASE_MS = 15_000
    }
}
