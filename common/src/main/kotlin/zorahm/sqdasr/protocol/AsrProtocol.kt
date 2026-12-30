package zorahm.sqdasr.protocol

/**
 * Shared protocol constants for client-server communication over Minecraft Plugin Messaging.
 */
object AsrProtocol {
    const val CHANNEL_NAMESPACE: String = "sqdasr"
    const val CHANNEL_PATH: String = "main"
    const val CHANNEL_ID: String = "$CHANNEL_NAMESPACE:$CHANNEL_PATH"

    const val PROTOCOL_VERSION: Int = 1
    const val WIRE_FORMAT_VERSION: Int = 1

    const val SAMPLE_RATE_HZ: Int = 16_000
    const val CHANNELS: Int = 1
    const val BITS_PER_SAMPLE: Int = 16
    const val FRAME_DURATION_MS: Int = 20
    const val SAMPLES_PER_FRAME: Int = (SAMPLE_RATE_HZ * FRAME_DURATION_MS) / 1000
    const val BYTES_PER_PCM_FRAME: Int = SAMPLES_PER_FRAME * (BITS_PER_SAMPLE / 8) * CHANNELS

    /** Vanilla C2S custom payload safety ceiling (32 KiB - 1). */
    const val MAX_PLUGIN_MESSAGE_BYTES: Int = 32_767
    const val MAX_OPUS_FRAMES_PER_CHUNK: Int = 8
    const val MAX_OPUS_FRAME_BYTES: Int = 4_000
    const val MAX_STRING_BYTES: Int = 4_096
    const val MAX_LANGUAGES: Int = 32
    const val MAX_HOTWORDS: Int = 64

    // Client -> Server packet IDs
    const val PACKET_C2S_HELLO: Int = 0x01
    const val PACKET_C2S_SESSION_START: Int = 0x02
    const val PACKET_C2S_AUDIO_CHUNK: Int = 0x03
    const val PACKET_C2S_END_OF_SPEECH: Int = 0x04
    const val PACKET_C2S_SESSION_CANCEL: Int = 0x05

    // Server -> Client packet IDs
    const val PACKET_S2C_SERVER_CONFIG: Int = 0x81
    const val PACKET_S2C_STATE_UPDATE: Int = 0x82
    const val PACKET_S2C_TRANSCRIPT_UPDATE: Int = 0x83
    const val PACKET_S2C_ERROR: Int = 0x84
}
