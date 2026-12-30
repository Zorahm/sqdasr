package zorahm.sqdasr.mod

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import zorahm.sqdasr.mod.audio.MicrophoneCapture
import zorahm.sqdasr.mod.audio.OpusFrameEncoder
import zorahm.sqdasr.mod.audio.RmsEqualizerModel
import zorahm.sqdasr.mod.config.ConfigManager
import zorahm.sqdasr.mod.config.HotkeyMode
import zorahm.sqdasr.mod.config.MockMode
import zorahm.sqdasr.mod.config.QuickDictateAction
import zorahm.sqdasr.mod.ui.WordPopAnimator
import zorahm.sqdasr.protocol.AsrProtocol
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.sin

class ModCoreComponentsTest {

    @Test
    fun `concentus encodes 16kHz mono 20ms PCM frame without native libs`() {
        val encoder = OpusFrameEncoder(sampleRateHz = AsrProtocol.SAMPLE_RATE_HZ, channels = 1, bitrateBps = 24_000)
        val pcm = ShortArray(AsrProtocol.SAMPLES_PER_FRAME) { i ->
            (sin(2.0 * PI * 440.0 * i / AsrProtocol.SAMPLE_RATE_HZ) * 14_000.0).toInt().toShort()
        }
        val opusBytes = encoder.encode(pcm)
        assertTrue(opusBytes.isNotEmpty(), "Encoded Opus packet should not be empty")
        assertTrue(opusBytes.size < AsrProtocol.BYTES_PER_PCM_FRAME, "Opus frame should compress PCM dramatically")
    }

    @Test
    fun `PCM little-endian decode and RMS calculation match expected amplitude`() {
        val pcmBytes = ByteArray(AsrProtocol.BYTES_PER_PCM_FRAME)
        val value: Short = 16_384 // 0.5 of full scale
        for (i in 0 until AsrProtocol.SAMPLES_PER_FRAME) {
            pcmBytes[i * 2] = (value.toInt() and 0xFF).toByte()
            pcmBytes[i * 2 + 1] = ((value.toInt() shr 8) and 0xFF).toByte()
        }
        val shorts = ShortArray(AsrProtocol.SAMPLES_PER_FRAME)
        val rms = MicrophoneCapture.decodeLittleEndianPcmAndRms(pcmBytes, shorts)
        assertEquals(value, shorts[0])
        assertEquals(0.5f, rms, 0.001f)
    }

    @Test
    fun `RMS equalizer rises smoothly to peak and decays back to zero`() {
        val eq = RmsEqualizerModel()
        assertEquals(0, eq.activePhase)

        repeat(20) {
            eq.update(rawRms = 0.25f, listening = true, deltaTimeMs = 16.0)
        }
        assertTrue(eq.activePhase >= 3, "Expected high equalizer phase during loud speech, got ${eq.activePhase}")

        repeat(60) {
            eq.update(rawRms = 0f, listening = false, deltaTimeMs = 16.0)
        }
        assertEquals(0, eq.activePhase)
    }

    @Test
    fun `word pop animator slides words upward and expires cleanly`() {
        val animator = WordPopAnimator(defaultDurationMs = 140L, wordStaggerMs = 20L, maxStaggerMs = 80L, risePixels = 3f)
        animator.registerInsertedWords(baseIndex = 10, insertedText = "привет мир", nowMs = 1_000L)

        assertTrue(animator.hasActive(1_000L))
        val startSample = animator.sampleChar(10, 1_000L)
        assertNotNull(startSample)
        assertEquals(3, startSample!!.offsetY)

        val midSample = animator.sampleChar(10, 1_070L)
        assertNotNull(midSample)
        assertTrue(midSample!!.offsetY in 0..2)
        assertTrue(midSample.alpha > 0.5f)

        // Space between words should not be animated
        assertNull(animator.sampleChar(16, 1_050L))

        // After duration + stagger, all spans expire
        assertFalse(animator.hasActive(1_300L))
    }

    @Test
    fun `config manager persists JSON and sanitizes invalid values`(@TempDir tempDir: Path) {
        val cfgPath = tempDir.resolve("sqdasr.json")
        val manager = ConfigManager(cfgPath)
        val initial = manager.load()
        assertEquals(MockMode.AUTO, initial.mockMode)
        assertTrue(Files.exists(cfgPath))

        manager.update {
            it.copy(
                microphoneName = "  USB Mic  ",
                hotkeyMode = HotkeyMode.TOGGLE,
                quickDictateAction = QuickDictateAction.AUTO_SEND,
                quickDictateCancelWindowMs = 99_999,
                mockMode = MockMode.ALWAYS,
            )
        }

        val reloaded = ConfigManager(cfgPath).load()
        assertEquals("USB Mic", reloaded.microphoneName)
        assertEquals(HotkeyMode.TOGGLE, reloaded.hotkeyMode)
        assertEquals(QuickDictateAction.AUTO_SEND, reloaded.quickDictateAction)
        assertEquals(5_000, reloaded.quickDictateCancelWindowMs)
        assertEquals(MockMode.ALWAYS, reloaded.mockMode)
    }
}
