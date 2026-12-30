package zorahm.sqdasr.plugin.provider

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import zorahm.sqdasr.plugin.config.WebSocketProviderConfig
import zorahm.sqdasr.protocol.AsrErrorCode
import zorahm.sqdasr.protocol.AsrProtocol
import zorahm.sqdasr.protocol.AsrServerMode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

/**
 * Universal streaming WebSocket ASR adapter supporting external real-time workers
 * (`generic-json`, `vosk`, and `sherpa` JSON message formats) over Java 21's built-in WebSocket client.
 */
class WebSocketAsrProvider(
    private val config: WebSocketProviderConfig,
    private val configuredLanguages: List<String>,
    private val workerExecutor: ExecutorService,
    private val watchdogExecutor: ScheduledExecutorService,
    private val logger: Logger,
) : AsrProvider {

    override val id: String = "websocket"
    override val mode: AsrServerMode = AsrServerMode.STREAMING
    override val supportedLanguages: List<String> = configuredLanguages

    @Volatile
    override var isReady: Boolean = false
        private set

    @Volatile
    override var statusDetail: String = ""
        private set

    private lateinit var httpClient: HttpClient

    override fun start() {
        val valid = runCatching {
            val uri = URI.create(config.url)
            uri.scheme == "ws" || uri.scheme == "wss"
        }.getOrDefault(false)

        if (!valid) {
            isReady = false
            statusDetail = "invalid WebSocket URL: ${config.url}"
            logger.warning("WebSocketAsrProvider disabled: $statusDetail")
            return
        }

        httpClient = HttpClient.newBuilder()
            .executor(workerExecutor)
            .connectTimeout(Duration.ofMillis(config.connectTimeoutMs.toLong()))
            .build()

        isReady = true
        statusDetail = "${config.url} · protocol=${config.protocol}"
    }

    override fun shutdown() {
        isReady = false
        statusDetail = "stopped"
    }

    override fun openSession(request: AsrSessionRequest, callback: AsrSessionCallback): AsrProviderSession =
        StreamingWsSession(request, callback).also { it.connect() }

    private inner class StreamingWsSession(
        private val request: AsrSessionRequest,
        private val callback: AsrSessionCallback,
    ) : AsrProviderSession, WebSocket.Listener {

        private val lock = Any()
        private val closed = AtomicBoolean(false)
        private val finished = AtomicBoolean(false)
        private val completedSent = AtomicBoolean(false)
        private val pendingChunks = ArrayDeque<ByteArray>()
        private val textAccumulator = StringBuilder()

        @Volatile
        private var webSocket: WebSocket? = null
        @Volatile
        private var finishTimeoutTask: ScheduledFuture<*>? = null
        @Volatile
        private var lastText: String = ""

        fun connect() {
            val builder = httpClient.newWebSocketBuilder()
                .connectTimeout(Duration.ofMillis(config.connectTimeoutMs.toLong()))

            if (config.apiKey.isNotBlank() && config.authHeader.isNotBlank()) {
                val value = if (config.authHeader.equals("Authorization", ignoreCase = true) &&
                    !config.apiKey.contains(' ')
                ) {
                    "Bearer ${config.apiKey}"
                } else {
                    config.apiKey
                }
                builder.header(config.authHeader, value)
            }

            builder.buildAsync(URI.create(config.url), this)
                .whenComplete { ws, err ->
                    if (err != null) {
                        if (!closed.getAndSet(true)) {
                            callback.onError(
                                AsrErrorCode.ASR_BACKEND_UNAVAILABLE,
                                err.cause?.message ?: err.message ?: "WebSocket connect failed",
                            )
                        }
                        return@whenComplete
                    }

                    synchronized(lock) {
                        if (closed.get()) {
                            runCatching { ws.sendClose(WebSocket.NORMAL_CLOSURE, "cancelled") }
                            return@whenComplete
                        }
                        webSocket = ws
                        sendStartFrame(ws)
                        while (pendingChunks.isNotEmpty()) {
                            ws.sendBinary(ByteBuffer.wrap(pendingChunks.removeFirst()), true)
                        }
                        if (finished.get()) {
                            sendEofLocked(ws)
                        }
                    }
                }
        }

        override fun pushPcm(pcmLeBytes: ByteArray) {
            if (closed.get() || finished.get() || pcmLeBytes.isEmpty()) return
            synchronized(lock) {
                if (closed.get() || finished.get()) return
                val ws = webSocket
                if (ws == null) {
                    pendingChunks.addLast(pcmLeBytes)
                } else {
                    ws.sendBinary(ByteBuffer.wrap(pcmLeBytes), true)
                }
            }
        }

        override fun finish() {
            if (closed.get() || !finished.compareAndSet(false, true)) return
            synchronized(lock) {
                val ws = webSocket
                if (ws != null) {
                    sendEofLocked(ws)
                }
            }
        }

        override fun cancel(reason: String) {
            if (!closed.compareAndSet(false, true)) return
            finishTimeoutTask?.cancel(false)
            synchronized(lock) {
                pendingChunks.clear()
                runCatching { webSocket?.sendClose(WebSocket.NORMAL_CLOSURE, reason.take(64)) }
                webSocket = null
            }
        }

        override fun onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*> {
            textAccumulator.append(data)
            if (last) {
                val msg = textAccumulator.toString()
                textAccumulator.setLength(0)
                if (!closed.get()) {
                    handleIncomingMessage(msg)
                }
            }
            ws.request(1)
            return CompletableFuture.completedFuture(null)
        }

        override fun onClose(ws: WebSocket, statusCode: Int, reason: String): CompletionStage<*> {
            finishTimeoutTask?.cancel(false)
            if (!closed.getAndSet(true) && finished.get() && completedSent.compareAndSet(false, true)) {
                callback.onFinal(lastText, isSessionComplete = true)
            }
            return CompletableFuture.completedFuture(null)
        }

        override fun onError(ws: WebSocket, error: Throwable) {
            finishTimeoutTask?.cancel(false)
            if (!closed.getAndSet(true)) {
                callback.onError(AsrErrorCode.ASR_BACKEND_UNAVAILABLE, error.message ?: "WebSocket stream error")
            }
        }

        private fun sendStartFrame(ws: WebSocket) {
            val startJson = when (config.protocol) {
                "vosk" -> JsonObject().apply {
                    add(
                        "config",
                        JsonObject().apply {
                            addProperty("sample_rate", AsrProtocol.SAMPLE_RATE_HZ)
                        },
                    )
                }.toString()

                "sherpa" -> null

                else -> JsonObject().apply {
                    addProperty("type", "start")
                    addProperty("sample_rate", AsrProtocol.SAMPLE_RATE_HZ)
                    addProperty("channels", AsrProtocol.CHANNELS)
                    addProperty("language", request.language)
                    if (request.hotwords.isNotEmpty()) {
                        val arr = JsonArray()
                        for (hw in request.hotwords) arr.add(hw)
                        add("hotwords", arr)
                    }
                }.toString()
            }
            if (startJson != null) {
                ws.sendText(startJson, true)
            }
        }

        private fun sendEofLocked(ws: WebSocket) {
            val eofText = when (config.protocol) {
                "vosk" -> "{\"eof\":1}"
                "sherpa" -> "Done"
                else -> "{\"type\":\"eof\"}"
            }
            ws.sendText(eofText, true)
            finishTimeoutTask = watchdogExecutor.schedule(
                {
                    if (!closed.getAndSet(true) && completedSent.compareAndSet(false, true)) {
                        runCatching { ws.sendClose(WebSocket.NORMAL_CLOSURE, "finish_timeout") }
                        callback.onFinal(lastText, isSessionComplete = true)
                    }
                },
                config.finishTimeoutMs.toLong(),
                TimeUnit.MILLISECONDS,
            )
        }

        private fun handleIncomingMessage(raw: String) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return
            try {
                val elem = JsonParser.parseString(trimmed)
                if (!elem.isJsonObject) return
                val obj = elem.asJsonObject

                val type = obj.get("type")?.asString?.lowercase()
                when {
                    type == "error" -> {
                        val msg = obj.get("message")?.asString ?: obj.get("reason")?.asString ?: "WebSocket ASR error"
                        closed.set(true)
                        finishTimeoutTask?.cancel(false)
                        callback.onError(AsrErrorCode.ASR_BACKEND_UNAVAILABLE, msg)
                        runCatching { webSocket?.sendClose(WebSocket.NORMAL_CLOSURE, "error") }
                    }

                    type == "interim" || type == "partial" -> {
                        val text = obj.get("text")?.asString.orEmpty()
                        lastText = text
                        callback.onInterim(text)
                    }

                    type == "final" || type == "commit" -> {
                        val text = obj.get("text")?.asString.orEmpty()
                        val complete = obj.get("complete")?.asBoolean ?: finished.get()
                        lastText = ""
                        if (complete) {
                            finishTimeoutTask?.cancel(false)
                            closed.set(true)
                            if (completedSent.compareAndSet(false, true)) {
                                callback.onFinal(text, isSessionComplete = true)
                            }
                            runCatching { webSocket?.sendClose(WebSocket.NORMAL_CLOSURE, "done") }
                        } else {
                            callback.onFinal(text, isSessionComplete = false)
                        }
                    }

                    // Vosk format: {"partial": "..."} / {"text": "..."}
                    obj.has("partial") -> {
                        val text = obj.get("partial").asString.orEmpty()
                        lastText = text
                        callback.onInterim(text)
                    }

                    obj.has("text") -> {
                        val text = obj.get("text").asString.orEmpty()
                        val isFinal = obj.get("is_final")?.asBoolean ?: (config.protocol == "vosk" || finished.get())
                        if (isFinal) {
                            val complete = finished.get()
                            lastText = ""
                            if (complete) {
                                finishTimeoutTask?.cancel(false)
                                closed.set(true)
                                if (completedSent.compareAndSet(false, true)) {
                                    callback.onFinal(text, isSessionComplete = true)
                                }
                                runCatching { webSocket?.sendClose(WebSocket.NORMAL_CLOSURE, "done") }
                            } else {
                                callback.onFinal(text, isSessionComplete = false)
                            }
                        } else {
                            lastText = text
                            callback.onInterim(text)
                        }
                    }
                }
            } catch (e: Exception) {
                logger.fine("Ignoring unparseable WebSocket ASR frame: ${e.message}")
            }
        }
    }
}
