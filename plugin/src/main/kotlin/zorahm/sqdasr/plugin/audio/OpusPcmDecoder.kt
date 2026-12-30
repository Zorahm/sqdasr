package zorahm.sqdasr.plugin.audio

import io.github.jaredmdobson.concentus.OpusDecoder
import zorahm.sqdasr.protocol.AsrProtocol
import zorahm.sqdasr.protocol.AudioCodec

/**
 * Per-session audio frame decoder converting incoming 16 kHz mono Opus (via pure-JVM Concentus)
 * or raw PCM frames into little-endian signed 16-bit PCM bytes (`PCM_S16LE_16K_MONO`).
 */
class OpusPcmDecoder(
    private val codec: AudioCodec,
    sampleRateHz: Int = AsrProtocol.SAMPLE_RATE_HZ,
    channels: Int = AsrProtocol.CHANNELS,
) {
    private val decoder: OpusDecoder? = if (codec == AudioCodec.OPUS_16K_MONO) {
        OpusDecoder(sampleRateHz, channels)
    } else {
        null
    }

    // Max Opus frame at 16 kHz is 60 ms (960 samples); allocate generously up to 120 ms (1920 samples).
    private val pcmScratch = ShortArray(1_920)

    fun decodeFramesToPcmLe(frames: List<ByteArray>): ByteArray {
        if (frames.isEmpty()) return ByteArray(0)
        if (codec == AudioCodec.PCM_S16LE_16K_MONO) {
            val total = frames.sumOf { it.size }
            val out = ByteArray(total)
            var offset = 0
            for (frame in frames) {
                System.arraycopy(frame, 0, out, offset, frame.size)
                offset += frame.size
            }
            return out
        }

        val opus = decoder ?: error("OpusDecoder not initialized")
        val decodedChunks = ArrayList<ByteArray>(frames.size)
        var totalBytes = 0
        for (frame in frames) {
            if (frame.isEmpty()) continue
            val samples = opus.decode(frame, 0, frame.size, pcmScratch, 0, pcmScratch.size, false)
            if (samples <= 0) continue
            val bytes = ByteArray(samples * 2)
            for (i in 0 until samples) {
                val s = pcmScratch[i].toInt()
                bytes[i * 2] = (s and 0xFF).toByte()
                bytes[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
            }
            decodedChunks.add(bytes)
            totalBytes += bytes.size
        }

        val merged = ByteArray(totalBytes)
        var pos = 0
        for (chunk in decodedChunks) {
            System.arraycopy(chunk, 0, merged, pos, chunk.size)
            pos += chunk.size
        }
        return merged
    }
}
