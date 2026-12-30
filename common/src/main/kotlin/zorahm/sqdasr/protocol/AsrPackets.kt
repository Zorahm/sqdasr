package zorahm.sqdasr.protocol

sealed interface AsrPacket {
    val packetId: Int
}

sealed interface ClientToServerPacket : AsrPacket

sealed interface ServerToClientPacket : AsrPacket

/**
 * Client -> Server handshake declaring protocol version and supported audio codecs.
 */
data class HelloPacket(
    val protocolVersion: Int = AsrProtocol.PROTOCOL_VERSION,
    val supportedCodecs: List<AudioCodec> = listOf(AudioCodec.OPUS_16K_MONO),
    val clientVersion: String = "",
) : ClientToServerPacket {
    override val packetId: Int get() = AsrProtocol.PACKET_C2S_HELLO
}

/**
 * Client -> Server start of a voice recognition session.
 */
data class SessionStartPacket(
    val sessionId: Int,
    val codec: AudioCodec = AudioCodec.OPUS_16K_MONO,
    val sampleRateHz: Int = AsrProtocol.SAMPLE_RATE_HZ,
    val channels: Int = AsrProtocol.CHANNELS,
    val frameDurationMs: Int = AsrProtocol.FRAME_DURATION_MS,
    val languageHint: String = "",
    val hotwords: List<String> = emptyList(),
) : ClientToServerPacket {
    override val packetId: Int get() = AsrProtocol.PACKET_C2S_SESSION_START
}

/**
 * Client -> Server compressed audio frames (typically 1..4 Opus 20 ms frames at 16 kHz mono).
 */
data class AudioChunkPacket(
    val sessionId: Int,
    val sequence: Int,
    val frames: List<ByteArray>,
    val speechActive: Boolean,
    val rmsLevel: Float,
) : ClientToServerPacket {
    override val packetId: Int get() = AsrProtocol.PACKET_C2S_AUDIO_CHUNK

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioChunkPacket) return false
        if (sessionId != other.sessionId ||
            sequence != other.sequence ||
            speechActive != other.speechActive ||
            rmsLevel != other.rmsLevel ||
            frames.size != other.frames.size
        ) {
            return false
        }
        for (i in frames.indices) {
            if (!frames[i].contentEquals(other.frames[i])) return false
        }
        return true
    }

    override fun hashCode(): Int {
        var result = sessionId
        result = 31 * result + sequence
        result = 31 * result + speechActive.hashCode()
        result = 31 * result + rmsLevel.hashCode()
        for (frame in frames) {
            result = 31 * result + frame.contentHashCode()
        }
        return result
    }
}

/**
 * Client -> Server end-of-speech marker triggering final ASR decode.
 */
data class EndOfSpeechPacket(
    val sessionId: Int,
    val lastSequence: Int,
) : ClientToServerPacket {
    override val packetId: Int get() = AsrProtocol.PACKET_C2S_END_OF_SPEECH
}

/**
 * Client -> Server immediate cancellation of an active session.
 */
data class SessionCancelPacket(
    val sessionId: Int,
    val reason: String = "",
) : ClientToServerPacket {
    override val packetId: Int get() = AsrProtocol.PACKET_C2S_SESSION_CANCEL
}

/**
 * Server -> Client server capabilities and limits.
 */
data class ServerConfigPacket(
    val enabled: Boolean,
    val maxPhraseDurationMs: Int,
    val cooldownMs: Int,
    val mode: AsrServerMode,
    val selectedCodec: AudioCodec = AudioCodec.OPUS_16K_MONO,
    val serverVersion: String = "",
    val defaultLanguage: String = "",
    val availableLanguages: List<String> = emptyList(),
) : ServerToClientPacket {
    override val packetId: Int get() = AsrProtocol.PACKET_S2C_SERVER_CONFIG
}

/**
 * Server -> Client state transition notification (LISTENING / PROCESSING / IDLE / ERROR).
 */
data class StateUpdatePacket(
    val sessionId: Int,
    val state: AsrState,
) : ServerToClientPacket {
    override val packetId: Int get() = AsrProtocol.PACKET_S2C_STATE_UPDATE
}

/**
 * Server -> Client recognition update carrying either an INTERIM draft or a FINAL confirmed fragment.
 */
data class TranscriptUpdatePacket(
    val sessionId: Int,
    val kind: TranscriptKind,
    val text: String,
    val segmentId: Int = 0,
    val isSessionComplete: Boolean = false,
) : ServerToClientPacket {
    override val packetId: Int get() = AsrProtocol.PACKET_S2C_TRANSCRIPT_UPDATE
}

/**
 * Server -> Client structured error with short tooltip-ready reason.
 */
data class ErrorPacket(
    val sessionId: Int,
    val code: AsrErrorCode,
    val reason: String,
) : ServerToClientPacket {
    override val packetId: Int get() = AsrProtocol.PACKET_S2C_ERROR
}
