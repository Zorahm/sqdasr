package zorahm.sqdasr.mod.network

import zorahm.sqdasr.protocol.AudioCodec
import zorahm.sqdasr.protocol.ErrorPacket
import zorahm.sqdasr.protocol.ServerConfigPacket
import zorahm.sqdasr.protocol.StateUpdatePacket
import zorahm.sqdasr.protocol.TranscriptUpdatePacket

interface AsrTransportListener {
    fun onServerConfig(packet: ServerConfigPacket)
    fun onStateUpdate(packet: StateUpdatePacket)
    fun onTranscriptUpdate(packet: TranscriptUpdatePacket)
    fun onError(packet: ErrorPacket)
}

/**
 * Abstraction over client-server ASR communication so the UI and audio pipeline are
 * completely decoupled from whether transcription comes from a live server plugin,
 * a local TinyASR worker, or built-in Mock mode.
 */
interface AsrTransport {
    val name: String
    val isMock: Boolean
    val isLocalWorker: Boolean get() = false

    fun connect(listener: AsrTransportListener)
    fun disconnect()

    fun startSession(
        sessionId: Int,
        languageHint: String,
        codec: AudioCodec = AudioCodec.OPUS_16K_MONO,
    )

    fun sendAudioChunk(
        sessionId: Int,
        sequence: Int,
        opusFrames: List<ByteArray>,
        speechActive: Boolean,
        rmsLevel: Float,
    )

    fun endOfSpeech(sessionId: Int, lastSequence: Int)
    fun cancelSession(sessionId: Int, reason: String)
}
