package zorahm.sqdasr.mod.audio

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusBandwidth
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal
import zorahm.sqdasr.protocol.AsrProtocol

/**
 * Pure-JVM Opus frame encoder backed by Concentus (zero native `.dll`/`.so` dependencies).
 * Encodes 16 kHz mono 20 ms (320 sample) PCM frames into compact Opus packets.
 */
class OpusFrameEncoder(
    sampleRateHz: Int = AsrProtocol.SAMPLE_RATE_HZ,
    channels: Int = AsrProtocol.CHANNELS,
    bitrateBps: Int = 24_000,
) {
    private val encoder: OpusEncoder = OpusEncoder(sampleRateHz, channels, OpusApplication.OPUS_APPLICATION_VOIP).apply {
        bitrate = bitrateBps.coerceIn(8_000, 64_000)
        signalType = OpusSignal.OPUS_SIGNAL_VOICE
        bandwidth = OpusBandwidth.OPUS_BANDWIDTH_WIDEBAND
        complexity = 5
        useVBR = true
        useConstrainedVBR = true
    }

    private val outputScratch = ByteArray(1_275)

    fun encode(pcmSamples: ShortArray, frameSamples: Int = AsrProtocol.SAMPLES_PER_FRAME): ByteArray {
        require(pcmSamples.size >= frameSamples) {
            "Expected at least $frameSamples PCM samples, got ${pcmSamples.size}"
        }
        val encodedLength = encoder.encode(
            pcmSamples,
            0,
            frameSamples,
            outputScratch,
            0,
            outputScratch.size,
        )
        return outputScratch.copyOf(encodedLength)
    }

    fun reset() {
        encoder.resetState()
    }
}
