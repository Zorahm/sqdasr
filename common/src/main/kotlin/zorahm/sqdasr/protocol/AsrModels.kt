package zorahm.sqdasr.protocol

enum class AudioCodec(val wireId: Int) {
    OPUS_16K_MONO(1),
    PCM_S16LE_16K_MONO(2),
    ;

    companion object {
        fun fromWireId(id: Int): AudioCodec? = entries.firstOrNull { it.wireId == id }
    }
}

enum class AsrServerMode(val wireId: Int) {
    DISABLED(0),
    STREAMING(1),
    UTTERANCE(2),
    ;

    companion object {
        fun fromWireId(id: Int): AsrServerMode = entries.firstOrNull { it.wireId == id } ?: DISABLED
    }
}

enum class AsrState(val wireId: Int) {
    IDLE(0),
    LISTENING(1),
    PROCESSING(2),
    ERROR(3),
    ;

    companion object {
        fun fromWireId(id: Int): AsrState = entries.firstOrNull { it.wireId == id } ?: IDLE
    }
}

enum class TranscriptKind(val wireId: Int) {
    INTERIM(0),
    FINAL(1),
    ;

    companion object {
        fun fromWireId(id: Int): TranscriptKind = entries.firstOrNull { it.wireId == id } ?: INTERIM
    }
}

enum class AsrErrorCode(val wireId: Int) {
    UNKNOWN(0),
    DISABLED_BY_SERVER(1),
    NO_PERMISSION(2),
    COOLDOWN_ACTIVE(3),
    RATE_LIMITED(4),
    MAX_DURATION_EXCEEDED(5),
    UNSUPPORTED_PROTOCOL(6),
    UNSUPPORTED_CODEC(7),
    BAD_AUDIO(8),
    ASR_BACKEND_UNAVAILABLE(9),
    SESSION_NOT_FOUND(10),
    INTERNAL_ERROR(11),

    // Client-side local errors (kept in the same taxonomy for uniform UI handling)
    SERVER_UNSUPPORTED(99),
    MIC_UNAVAILABLE(100),
    MIC_BUSY(101),
    MIC_CAPTURE_ERROR(102),
    ;

    companion object {
        fun fromWireId(id: Int): AsrErrorCode = entries.firstOrNull { it.wireId == id } ?: UNKNOWN
    }
}
