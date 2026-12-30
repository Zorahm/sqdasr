package zorahm.sqdasr.mod.config

import com.google.gson.GsonBuilder
import com.google.gson.JsonSyntaxException
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class ConfigManager(private val configPath: Path) {
    private val logger = LoggerFactory.getLogger("sqdasr-config")
    private val gson = GsonBuilder()
        .setPrettyPrinting()
        .disableHtmlEscaping()
        .create()

    @Volatile
    var current: SqdAsrConfig = SqdAsrConfig()
        private set

    fun load(): SqdAsrConfig {
        if (!Files.exists(configPath)) {
            current = SqdAsrConfig()
            save()
            return current
        }

        return try {
            val raw = Files.readString(configPath, StandardCharsets.UTF_8)
            val parsed = gson.fromJson(raw, RawConfig::class.java)
            val defaults = SqdAsrConfig()
            val repaired = if (parsed == null) {
                defaults
            } else {
                SqdAsrConfig(
                    microphoneName = parsed.microphoneName ?: defaults.microphoneName,
                    hotkeyMode = parsed.hotkeyMode ?: defaults.hotkeyMode,
                    quickDictateAction = parsed.quickDictateAction ?: defaults.quickDictateAction,
                    quickDictateCancelWindowMs = parsed.quickDictateCancelWindowMs ?: defaults.quickDictateCancelWindowMs,
                    mockMode = parsed.mockMode ?: defaults.mockMode,
                    localWorkerHost = parsed.localWorkerHost ?: defaults.localWorkerHost,
                    localWorkerPort = parsed.localWorkerPort ?: defaults.localWorkerPort,
                    languageHint = parsed.languageHint ?: defaults.languageHint,
                    vadThresholdRms = parsed.vadThresholdRms ?: defaults.vadThresholdRms,
                    silenceHangoverMs = parsed.silenceHangoverMs ?: defaults.silenceHangoverMs,
                    opusBitrateBps = parsed.opusBitrateBps ?: defaults.opusBitrateBps,
                    framesPerChunk = parsed.framesPerChunk ?: defaults.framesPerChunk,
                ).sanitized()
            }
            current = repaired
            repaired
        } catch (e: JsonSyntaxException) {
            logger.warn("Malformed sqdasr.json config, falling back to defaults: {}", e.message)
            current = SqdAsrConfig()
            current
        } catch (e: Exception) {
            logger.warn("Failed to read sqdasr.json, falling back to defaults: {}", e.message)
            current = SqdAsrConfig()
            current
        }
    }

    fun update(transform: (SqdAsrConfig) -> SqdAsrConfig): SqdAsrConfig {
        current = transform(current).sanitized()
        save()
        return current
    }

    fun save() {
        try {
            configPath.parent?.let { Files.createDirectories(it) }
            Files.writeString(configPath, gson.toJson(current) + "\n", StandardCharsets.UTF_8)
        } catch (e: Exception) {
            logger.warn("Failed to save sqdasr.json: {}", e.message)
        }
    }

    private data class RawConfig(
        val microphoneName: String? = null,
        val hotkeyMode: HotkeyMode? = null,
        val quickDictateAction: QuickDictateAction? = null,
        val quickDictateCancelWindowMs: Int? = null,
        val mockMode: MockMode? = null,
        val localWorkerHost: String? = null,
        val localWorkerPort: Int? = null,
        val languageHint: String? = null,
        val vadThresholdRms: Float? = null,
        val silenceHangoverMs: Int? = null,
        val opusBitrateBps: Int? = null,
        val framesPerChunk: Int? = null,
    )
}
