package zorahm.sqdasr.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class AsrPacketCodecTest {

    @Test
    fun `round-trip all client-to-server packets`() {
        val packets: List<ClientToServerPacket> = listOf(
            HelloPacket(
                protocolVersion = AsrProtocol.PROTOCOL_VERSION,
                supportedCodecs = listOf(AudioCodec.OPUS_16K_MONO, AudioCodec.PCM_S16LE_16K_MONO),
                clientVersion = "0.1.0",
            ),
            SessionStartPacket(
                sessionId = 42,
                codec = AudioCodec.OPUS_16K_MONO,
                sampleRateHz = 16_000,
                channels = 1,
                frameDurationMs = 20,
                languageHint = "ru",
                hotwords = listOf("TinyASR", "Незер", "ZorahM"),
            ),
            AudioChunkPacket(
                sessionId = 42,
                sequence = 7,
                frames = listOf(byteArrayOf(1, 2, 3, 4), byteArrayOf(-1, 0, 127)),
                speechActive = true,
                rmsLevel = 0.275f,
            ),
            EndOfSpeechPacket(sessionId = 42, lastSequence = 19),
            SessionCancelPacket(sessionId = 42, reason = "user_typed"),
        )

        for (original in packets) {
            val encoded = AsrPacketCodec.encode(original)
            val decoded = AsrPacketCodec.decodeClientToServer(encoded)
            assertEquals(original, decoded)
        }
    }

    @Test
    fun `round-trip all server-to-client packets including Cyrillic UTF-8`() {
        val packets: List<ServerToClientPacket> = listOf(
            ServerConfigPacket(
                enabled = true,
                maxPhraseDurationMs = 15_000,
                cooldownMs = 1_500,
                mode = AsrServerMode.STREAMING,
                selectedCodec = AudioCodec.OPUS_16K_MONO,
                serverVersion = "0.1.0",
                defaultLanguage = "ru",
                availableLanguages = listOf("ru", "en", "uk"),
            ),
            StateUpdatePacket(sessionId = 99, state = AsrState.PROCESSING),
            TranscriptUpdatePacket(
                sessionId = 99,
                kind = TranscriptKind.INTERIM,
                text = "Погнали в Незер, я взял золотой шлем",
                segmentId = 3,
                isSessionComplete = false,
            ),
            TranscriptUpdatePacket(
                sessionId = 99,
                kind = TranscriptKind.FINAL,
                text = "Погнали в Незер, я взял золотой шлем!",
                segmentId = 3,
                isSessionComplete = true,
            ),
            ErrorPacket(
                sessionId = 99,
                code = AsrErrorCode.COOLDOWN_ACTIVE,
                reason = "Подождите 1.5 сек.",
            ),
        )

        for (original in packets) {
            val encoded = AsrPacketCodec.encode(original)
            val decoded = AsrPacketCodec.decodeServerToClient(encoded)
            assertEquals(original, decoded)
        }
    }

    @Test
    fun `rejects truncated or wrong-direction packets`() {
        assertThrows(IllegalArgumentException::class.java) {
            AsrPacketCodec.decode(byteArrayOf())
        }
        assertThrows(IllegalArgumentException::class.java) {
            AsrPacketCodec.decode(byteArrayOf(1, AsrProtocol.PACKET_C2S_END_OF_SPEECH.toByte(), 0))
        }
        val s2c = AsrPacketCodec.encode(StateUpdatePacket(1, AsrState.LISTENING))
        assertThrows(IllegalArgumentException::class.java) {
            AsrPacketCodec.decodeClientToServer(s2c)
        }
    }
}
