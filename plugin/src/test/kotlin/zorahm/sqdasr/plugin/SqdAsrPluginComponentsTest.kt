package zorahm.sqdasr.plugin

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import zorahm.sqdasr.plugin.audio.OpusPcmDecoder
import zorahm.sqdasr.plugin.audio.WavEncoder
import zorahm.sqdasr.plugin.config.DictionaryConfig
import zorahm.sqdasr.plugin.config.MessageManager
import zorahm.sqdasr.plugin.config.PluginConfig
import zorahm.sqdasr.plugin.config.ReplacementRule
import zorahm.sqdasr.plugin.provider.OpenAiHttpAsrProvider
import zorahm.sqdasr.plugin.text.TranscriptPostProcessor
import zorahm.sqdasr.protocol.AsrProtocol
import zorahm.sqdasr.protocol.AudioCodec
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.PI
import kotlin.math.sin

class SqdAsrPluginComponentsTest {

    @Test
    fun `post-processor applies case-insensitive word boundaries, regex, sanitization, and 256 limit`() {
        val processor = TranscriptPostProcessor(
            DictionaryConfig(
                includeOnlinePlayers = true,
                maxHotwords = 32,
                hotwords = listOf("TinyASR"),
                replacements = listOf(
                    ReplacementRule("тини аср", "TinyASR", isRegex = false),
                    ReplacementRule("варп\\s+спавн", "/warp spawn", isRegex = true),
                ),
            ),
        )

        val out = processor.processFinal("  Привет,   Тини АСР  и  варп   спавн!\n§aТест  ")
        assertEquals("Привет, TinyASR и /warp spawn! aТест", out)

        val tooLong = processor.processFinal("слово ".repeat(100))
        assertTrue(tooLong.length <= 256)
    }

    @Test
    fun `concentus opus decode round-trips 16kHz mono 20ms frame to 640 PCM bytes`() {
        val encoder = OpusEncoder(AsrProtocol.SAMPLE_RATE_HZ, 1, OpusApplication.OPUS_APPLICATION_VOIP)
        val pcmIn = ShortArray(AsrProtocol.SAMPLES_PER_FRAME) { i ->
            (sin(2.0 * PI * 440.0 * i / AsrProtocol.SAMPLE_RATE_HZ) * 12_000.0).toInt().toShort()
        }
        val scratch = ByteArray(1_275)
        val len = encoder.encode(pcmIn, 0, AsrProtocol.SAMPLES_PER_FRAME, scratch, 0, scratch.size)
        val opusFrame = scratch.copyOf(len)

        val decoder = OpusPcmDecoder(AudioCodec.OPUS_16K_MONO)
        val pcmOut = decoder.decodeFramesToPcmLe(listOf(opusFrame))
        assertEquals(AsrProtocol.BYTES_PER_PCM_FRAME, pcmOut.size)
    }

    @Test
    fun `wav encoder writes valid 16kHz mono PCM header and OpenAI multipart parser works`() {
        val pcm = ByteArray(640)
        val wav = WavEncoder.encodePcm16Mono(pcm)
        assertEquals(44 + 640, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, StandardCharsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, StandardCharsets.US_ASCII))
        val sampleRate = ByteBuffer.wrap(wav, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(16_000, sampleRate)

        val body = OpenAiHttpAsrProvider.buildMultipartBody(
            boundary = "TESTBOUNDARY",
            wavBytes = wav,
            model = "whisper-1",
            language = "ru",
            prompt = "TinyASR, ZorahM",
        )
        val asText = String(body, StandardCharsets.UTF_8)
        assertTrue(asText.contains("filename=\"speech.wav\""))
        assertTrue(asText.contains("whisper-1"))
        assertTrue(asText.contains("TinyASR, ZorahM"))
        assertEquals("Привет, мир!", OpenAiHttpAsrProvider.extractTranscript("{\"text\":\"Привет, мир!\"}"))
    }

    @Test
    fun `bundled config yaml has zero legacy section codes and expands blocks cleanly`() {
        val stream = javaClass.classLoader.getResourceAsStream("config.yml")
            ?: error("config.yml missing from classpath")
        val rawText = stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        // Ignore YAML comment lines when verifying zero legacy § color codes in values
        val nonCommentLines = rawText.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        assertFalse(nonCommentLines.contains('§'), "config.yml must not contain legacy § color codes")

        val yaml = YamlConfiguration.loadConfiguration(InputStreamReader(rawText.byteInputStream(), StandardCharsets.UTF_8))
        val cfg = PluginConfig(yaml)
        assertFalse(cfg.tinyAsr.debugLogging, "providers.tinyasr.debug-logging should be disabled by default")
        val msgs = MessageManager(yaml, cfg)

        // Single-line chat reply auto-prepends prefix when enabled
        val single = msgs.formatRaw(msgs.rawMessage("no-permission"), autoPrefix = true)
        assertTrue(single.startsWith("<#F5B041>SqdASR</#F5B041>"))

        // Multi-line help block omits empty optional admin placeholders without blank gaps
        val helpNonAdmin = msgs.expandBlockLines(
            yaml.getStringList("messages.help"),
            mapOf("admin_help_status" to "", "admin_help_reload" to ""),
        )
        assertEquals(6, helpNonAdmin.size)
        assertFalse(helpNonAdmin.any { it.contains("SqdASR</#F5B041> <white>»</white>") })
        assertFalse(helpNonAdmin.any { it.contains("/sqdasr reload") })

        // Admin sees both optional lines cleanly
        val helpAdmin = msgs.expandBlockLines(
            yaml.getStringList("messages.help"),
            mapOf(
                "admin_help_status" to msgs.rawMessage("help-admin-status"),
                "admin_help_reload" to msgs.rawMessage("help-admin-reload"),
            ),
        )
        assertEquals(8, helpAdmin.size)
        assertTrue(helpAdmin.any { it.contains("/sqdasr reload") })
    }
}
