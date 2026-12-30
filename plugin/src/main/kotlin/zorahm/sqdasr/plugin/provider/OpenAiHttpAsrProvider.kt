package zorahm.sqdasr.plugin.provider

import com.google.gson.JsonParser
import zorahm.sqdasr.plugin.audio.WavEncoder
import zorahm.sqdasr.plugin.config.OpenAiHttpProviderConfig
import zorahm.sqdasr.protocol.AsrErrorCode
import zorahm.sqdasr.protocol.AsrServerMode
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

/**
 * Universal OpenAI-compatible `/v1/audio/transcriptions` REST adapter.
 * Works with `whisper.cpp` server, `faster-whisper-server`, GigaAM HTTP wrappers, OpenAI API, etc.
 */
class OpenAiHttpAsrProvider(
    private val config: OpenAiHttpProviderConfig,
    private val configuredLanguages: List<String>,
    private val maxBufferBytes: Int,
    private val workerExecutor: ExecutorService,
    private val logger: Logger,
) : AsrProvider {

    override val id: String = "openai-http"
    override val mode: AsrServerMode = AsrServerMode.UTTERANCE
    override val supportedLanguages: List<String> = configuredLanguages

    @Volatile
    override var isReady: Boolean = false
        private set

    @Volatile
    override var statusDetail: String = ""
        private set

    private lateinit var httpClient: HttpClient

    override fun start() {
        val validUrl = runCatching {
            val uri = URI.create(config.url)
            uri.scheme == "http" || uri.scheme == "https"
        }.getOrDefault(false)

        if (!validUrl) {
            isReady = false
            statusDetail = "invalid endpoint URL: ${config.url}"
            logger.warning("OpenAiHttpAsrProvider disabled: $statusDetail")
            return
        }

        httpClient = HttpClient.newBuilder()
            .executor(workerExecutor)
            .connectTimeout(Duration.ofMillis(config.timeoutMs.coerceAtMost(5_000).toLong()))
            .build()

        isReady = true
        statusDetail = "${config.url} · model=${config.model}"
    }

    override fun shutdown() {
        isReady = false
        statusDetail = "stopped"
    }

    override fun openSession(request: AsrSessionRequest, callback: AsrSessionCallback): AsrProviderSession =
        HttpBatchSession(request, callback)

    private inner class HttpBatchSession(
        private val request: AsrSessionRequest,
        private val callback: AsrSessionCallback,
    ) : AsrProviderSession {

        private val lock = Any()
        private val pcmBuffer = ByteArrayOutputStream(32_768)
        private val closed = AtomicBoolean(false)
        private val finished = AtomicBoolean(false)

        @Volatile
        private var inflight: CompletableFuture<HttpResponse<String>>? = null

        override fun pushPcm(pcmLeBytes: ByteArray) {
            if (closed.get() || finished.get() || pcmLeBytes.isEmpty()) return
            synchronized(lock) {
                if (closed.get() || finished.get()) return
                val remaining = maxBufferBytes - pcmBuffer.size()
                if (remaining <= 0) return
                val toWrite = pcmLeBytes.size.coerceAtMost(remaining)
                pcmBuffer.write(pcmLeBytes, 0, toWrite)
            }
        }

        override fun finish() {
            if (closed.get() || !finished.compareAndSet(false, true)) return
            val pcmBytes = synchronized(lock) { pcmBuffer.toByteArray() }
            if (pcmBytes.isEmpty()) {
                callback.onFinal("", isSessionComplete = true)
                return
            }

            workerExecutor.execute {
                if (closed.get()) return@execute
                sendTranscriptionRequest(pcmBytes)
            }
        }

        override fun cancel(reason: String) {
            if (!closed.compareAndSet(false, true)) return
            inflight?.cancel(true)
            synchronized(lock) {
                pcmBuffer.reset()
            }
        }

        private fun sendTranscriptionRequest(pcmBytes: ByteArray) {
            try {
                val wavBytes = WavEncoder.encodePcm16Mono(pcmBytes)
                val boundary = "----SqdAsrBoundary${UUID.randomUUID().toString().replace("-", "")}"
                val language = config.languageOverride.ifBlank { request.language }.trim()
                val prompt = if (config.sendHotwordsPrompt && request.hotwords.isNotEmpty()) {
                    request.hotwords.joinToString(", ").take(512)
                } else {
                    ""
                }

                val body = buildMultipartBody(
                    boundary = boundary,
                    wavBytes = wavBytes,
                    model = config.model,
                    language = if (language.equals("auto", ignoreCase = true)) "" else language,
                    prompt = prompt,
                )

                val reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(config.url))
                    .timeout(Duration.ofMillis(config.timeoutMs.toLong()))
                    .header("Content-Type", "multipart/form-data; boundary=$boundary")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))

                if (config.apiKey.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${config.apiKey}")
                }

                val future = httpClient.sendAsync(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                inflight = future

                future.whenComplete { response, throwable ->
                    if (closed.get()) return@whenComplete
                    if (throwable != null) {
                        callback.onError(AsrErrorCode.ASR_BACKEND_UNAVAILABLE, throwable.cause?.message ?: throwable.message ?: "HTTP request failed")
                        return@whenComplete
                    }
                    val status = response.statusCode()
                    val textBody = response.body().orEmpty().trim()
                    if (status !in 200..299) {
                        logger.warning("OpenAI-HTTP returned HTTP $status: ${textBody.take(240)}")
                        callback.onError(AsrErrorCode.ASR_BACKEND_UNAVAILABLE, "HTTP $status")
                        return@whenComplete
                    }
                    val transcript = extractTranscript(textBody)
                    callback.onFinal(transcript, isSessionComplete = true)
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    callback.onError(AsrErrorCode.ASR_BACKEND_UNAVAILABLE, e.message ?: "HTTP transcription error")
                }
            }
        }
    }

    companion object {
        internal fun buildMultipartBody(
            boundary: String,
            wavBytes: ByteArray,
            model: String,
            language: String,
            prompt: String,
        ): ByteArray {
            val out = ByteArrayOutputStream(wavBytes.size + 512)
            fun writeStr(s: String) = out.write(s.toByteArray(StandardCharsets.UTF_8))

            fun addTextPart(name: String, value: String) {
                writeStr("--$boundary\r\n")
                writeStr("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                writeStr(value)
                writeStr("\r\n")
            }

            // Audio WAV file field
            writeStr("--$boundary\r\n")
            writeStr("Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n")
            writeStr("Content-Type: audio/wav\r\n\r\n")
            out.write(wavBytes)
            writeStr("\r\n")

            if (model.isNotBlank()) addTextPart("model", model)
            addTextPart("response_format", "json")
            if (language.isNotBlank()) addTextPart("language", language)
            if (prompt.isNotBlank()) addTextPart("prompt", prompt)

            writeStr("--$boundary--\r\n")
            return out.toByteArray()
        }

        internal fun extractTranscript(responseBody: String): String {
            if (responseBody.isBlank()) return ""
            return try {
                val elem = JsonParser.parseString(responseBody)
                if (elem.isJsonObject && elem.asJsonObject.has("text")) {
                    elem.asJsonObject.get("text").asString
                } else {
                    responseBody
                }
            } catch (_: Exception) {
                responseBody
            }
        }
    }
}
