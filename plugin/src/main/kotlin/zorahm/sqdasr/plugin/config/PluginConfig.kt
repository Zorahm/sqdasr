package zorahm.sqdasr.plugin.config

import org.bukkit.configuration.file.FileConfiguration

data class ReplacementRule(
    val pattern: String,
    val replacement: String,
    val isRegex: Boolean = false,
)

data class TinyAsrProviderConfig(
    val host: String,
    val port: Int,
    val autoStart: Boolean,
    val workerBinary: String,
    val modelsDir: String,
    val modelFile: String,
    val vadFile: String,
    val threads: Int,
    val beam: Int,
    val connectTimeoutMs: Int,
    val finishTimeoutMs: Int,
    val debugLogging: Boolean = false,
)

data class OpenAiHttpProviderConfig(
    val url: String,
    val apiKey: String,
    val model: String,
    val languageOverride: String,
    val timeoutMs: Int,
    val sendHotwordsPrompt: Boolean,
)

data class WebSocketProviderConfig(
    val url: String,
    val protocol: String,
    val apiKey: String,
    val authHeader: String,
    val connectTimeoutMs: Int,
    val finishTimeoutMs: Int,
    val debugLogging: Boolean = false,
)

data class DictionaryConfig(
    val includeOnlinePlayers: Boolean,
    val maxHotwords: Int,
    val hotwords: List<String>,
    val replacements: List<ReplacementRule>,
)

data class LimitsConfig(
    val maxDurationSeconds: Int,
    val cooldownMs: Int,
    val maxConcurrentSessions: Int,
    val sessionTimeoutSeconds: Int,
    val maxAudioBufferBytes: Int,
    val maxPacketsPerSecond: Int,
) {
    val maxDurationMs: Int get() = maxDurationSeconds * 1_000
}

class PluginConfig(private var raw: FileConfiguration) {

    var enabled: Boolean = true
        private set
    var providerId: String = "tinyasr"
        private set
    var defaultLanguage: String = "ru"
        private set
    var allowPlayerLanguageOverride: Boolean = true
        private set
    var availableLanguages: List<String> = listOf("ru", "en", "uk")
        private set
    var accentColor: String = "#F5B041"
        private set

    lateinit var tinyAsr: TinyAsrProviderConfig
        private set
    lateinit var openAiHttp: OpenAiHttpProviderConfig
        private set
    lateinit var webSocket: WebSocketProviderConfig
        private set
    lateinit var dictionary: DictionaryConfig
        private set
    lateinit var limits: LimitsConfig
        private set

    init {
        reload(raw)
    }

    fun reload(config: FileConfiguration) {
        this.raw = config

        enabled = config.getBoolean("enabled", true)
        providerId = (config.getString("provider", "tinyasr") ?: "tinyasr").trim().lowercase()

        defaultLanguage = (config.getString("language.default", "ru") ?: "ru").trim().lowercase().ifEmpty { "ru" }
        allowPlayerLanguageOverride = config.getBoolean("language.allow-player-override", true)
        availableLanguages = config.getStringList("language.available")
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { listOf(defaultLanguage) }

        val rawAccent = (config.getString("style.accent-color", "#F5B041") ?: "#F5B041").trim()
        accentColor = if (rawAccent.startsWith("#") && rawAccent.length == 7) rawAccent else "#F5B041"

        tinyAsr = TinyAsrProviderConfig(
            host = (config.getString("providers.tinyasr.host", "127.0.0.1") ?: "127.0.0.1").trim(),
            port = config.getInt("providers.tinyasr.port", 25599).coerceIn(1, 65_535),
            autoStart = config.getBoolean("providers.tinyasr.auto-start", true),
            workerBinary = (config.getString("providers.tinyasr.worker-binary", "") ?: "").trim(),
            modelsDir = (config.getString("providers.tinyasr.models-dir", "models") ?: "models").trim(),
            modelFile = (config.getString("providers.tinyasr.model-file", "en-ru-uk.tzf.gz") ?: "en-ru-uk.tzf.gz").trim(),
            vadFile = (config.getString("providers.tinyasr.vad-file", "silero_vad.onnx.gz") ?: "silero_vad.onnx.gz").trim(),
            threads = config.getInt("providers.tinyasr.threads", 4).coerceIn(1, 32),
            beam = config.getInt("providers.tinyasr.beam", 4).coerceIn(1, 8),
            connectTimeoutMs = config.getInt("providers.tinyasr.connect-timeout-ms", 1_500).coerceIn(200, 15_000),
            finishTimeoutMs = config.getInt("providers.tinyasr.finish-timeout-ms", 8_000).coerceIn(1_000, 60_000),
            debugLogging = config.getBoolean("providers.tinyasr.debug-logging", false),
        )

        openAiHttp = OpenAiHttpProviderConfig(
            url = (config.getString("providers.openai-http.url", "http://127.0.0.1:8080/v1/audio/transcriptions") ?: "").trim(),
            apiKey = (config.getString("providers.openai-http.api-key", "") ?: "").trim(),
            model = (config.getString("providers.openai-http.model", "whisper-1") ?: "whisper-1").trim(),
            languageOverride = (config.getString("providers.openai-http.language", "") ?: "").trim(),
            timeoutMs = config.getInt("providers.openai-http.timeout-ms", 15_000).coerceIn(1_000, 120_000),
            sendHotwordsPrompt = config.getBoolean("providers.openai-http.send-hotwords-prompt", true),
        )

        webSocket = WebSocketProviderConfig(
            url = (config.getString("providers.websocket.url", "ws://127.0.0.1:2700") ?: "").trim(),
            protocol = (config.getString("providers.websocket.protocol", "generic-json") ?: "generic-json").trim().lowercase(),
            apiKey = (config.getString("providers.websocket.api-key", "") ?: "").trim(),
            authHeader = (config.getString("providers.websocket.auth-header", "Authorization") ?: "Authorization").trim(),
            connectTimeoutMs = config.getInt("providers.websocket.connect-timeout-ms", 3_000).coerceIn(300, 30_000),
            finishTimeoutMs = config.getInt("providers.websocket.finish-timeout-ms", 8_000).coerceIn(1_000, 60_000),
        )

        dictionary = DictionaryConfig(
            includeOnlinePlayers = config.getBoolean("dictionary.include-online-players", true),
            maxHotwords = config.getInt("dictionary.max-hotwords", 48).coerceIn(0, 128),
            hotwords = config.getStringList("dictionary.hotwords").map { it.trim() }.filter { it.isNotEmpty() },
            replacements = parseReplacements(config),
        )

        limits = LimitsConfig(
            maxDurationSeconds = config.getInt("limits.max-duration-seconds", 20).coerceIn(3, 120),
            cooldownMs = (config.getDouble("limits.cooldown-seconds", 2.0) * 1_000.0).toInt().coerceIn(0, 300_000),
            maxConcurrentSessions = config.getInt("limits.max-concurrent-sessions", 8).coerceIn(1, 256),
            sessionTimeoutSeconds = config.getInt("limits.session-timeout-seconds", 30).coerceIn(5, 300),
            maxAudioBufferBytes = config.getInt("limits.max-audio-buffer-kb", 1_024).coerceIn(64, 16_384) * 1_024,
            maxPacketsPerSecond = config.getInt("limits.max-packets-per-second", 80).coerceIn(10, 500),
        )
    }

    private fun parseReplacements(config: FileConfiguration): List<ReplacementRule> {
        val result = ArrayList<ReplacementRule>()
        val list = config.getMapList("dictionary.replacements")
        if (list.isNotEmpty()) {
            for (entry in list) {
                val pattern = entry["pattern"]?.toString()?.trim().orEmpty()
                val replacement = entry["replacement"]?.toString().orEmpty()
                val isRegex = entry["regex"]?.toString()?.equals("true", ignoreCase = true) == true
                if (pattern.isNotEmpty()) {
                    result.add(ReplacementRule(pattern, replacement, isRegex))
                }
            }
            return result
        }

        // Also gracefully accept a plain key: value YAML section under dictionary.replacements.
        val section = config.getConfigurationSection("dictionary.replacements")
        if (section != null) {
            for (key in section.getKeys(false)) {
                val value = section.getString(key) ?: continue
                if (key.isNotBlank()) {
                    result.add(ReplacementRule(key.trim(), value, isRegex = false))
                }
            }
        }
        return result
    }
}
