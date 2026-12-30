package zorahm.sqdasr.plugin.audio

import zorahm.sqdasr.protocol.AsrProtocol
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal RIFF/WAVE encoder wrapping raw signed 16-bit little-endian mono PCM into a standard WAV buffer.
 */
object WavEncoder {

    fun encodePcm16Mono(
        pcmLeBytes: ByteArray,
        sampleRateHz: Int = AsrProtocol.SAMPLE_RATE_HZ,
        channels: Int = AsrProtocol.CHANNELS,
        bitsPerSample: Int = AsrProtocol.BITS_PER_SAMPLE,
    ): ByteArray {
        val dataSize = pcmLeBytes.size
        val byteRate = sampleRateHz * channels * (bitsPerSample / 8)
        val blockAlign = (channels * (bitsPerSample / 8)).toShort()

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM fmt chunk size
        header.putShort(1) // AudioFormat = 1 (PCM)
        header.putShort(channels.toShort())
        header.putInt(sampleRateHz)
        header.putInt(byteRate)
        header.putShort(blockAlign)
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)

        val out = ByteArrayOutputStream(44 + dataSize)
        out.write(header.array())
        out.write(pcmLeBytes)
        return out.toByteArray()
    }
}
