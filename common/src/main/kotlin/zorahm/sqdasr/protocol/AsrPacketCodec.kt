package zorahm.sqdasr.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/**
 * Lightweight, reflection-free big-endian binary codec for `sqdasr:main` Plugin Messaging payloads.
 */
object AsrPacketCodec {

    fun encode(packet: AsrPacket): ByteArray {
        val baos = ByteArrayOutputStream(128)
        val out = DataOutputStream(baos)
        out.writeByte(AsrProtocol.WIRE_FORMAT_VERSION)
        out.writeByte(packet.packetId)

        when (packet) {
            is HelloPacket -> {
                out.writeShort(packet.protocolVersion)
                require(packet.supportedCodecs.size <= 16) { "Too many codecs: ${packet.supportedCodecs.size}" }
                out.writeByte(packet.supportedCodecs.size)
                for (codec in packet.supportedCodecs) {
                    out.writeByte(codec.wireId)
                }
                writeBoundedString(out, packet.clientVersion)
            }

            is SessionStartPacket -> {
                out.writeInt(packet.sessionId)
                out.writeByte(packet.codec.wireId)
                out.writeInt(packet.sampleRateHz)
                out.writeByte(packet.channels)
                out.writeShort(packet.frameDurationMs)
                writeBoundedString(out, packet.languageHint)
                val cappedHotwords = packet.hotwords.take(AsrProtocol.MAX_HOTWORDS)
                out.writeByte(cappedHotwords.size)
                for (hw in cappedHotwords) {
                    writeBoundedString(out, hw)
                }
            }

            is AudioChunkPacket -> {
                require(packet.frames.size <= AsrProtocol.MAX_OPUS_FRAMES_PER_CHUNK) {
                    "Too many audio frames in chunk: ${packet.frames.size}"
                }
                out.writeInt(packet.sessionId)
                out.writeInt(packet.sequence)
                out.writeBoolean(packet.speechActive)
                out.writeFloat(packet.rmsLevel)
                out.writeByte(packet.frames.size)
                for (frame in packet.frames) {
                    require(frame.size <= AsrProtocol.MAX_OPUS_FRAME_BYTES) {
                        "Audio frame exceeds max size: ${frame.size}"
                    }
                    out.writeShort(frame.size)
                    out.write(frame)
                }
            }

            is EndOfSpeechPacket -> {
                out.writeInt(packet.sessionId)
                out.writeInt(packet.lastSequence)
            }

            is SessionCancelPacket -> {
                out.writeInt(packet.sessionId)
                writeBoundedString(out, packet.reason)
            }

            is ServerConfigPacket -> {
                out.writeBoolean(packet.enabled)
                out.writeInt(packet.maxPhraseDurationMs)
                out.writeInt(packet.cooldownMs)
                out.writeByte(packet.mode.wireId)
                out.writeByte(packet.selectedCodec.wireId)
                writeBoundedString(out, packet.serverVersion)
                writeBoundedString(out, packet.defaultLanguage)
                val cappedLangs = packet.availableLanguages.take(AsrProtocol.MAX_LANGUAGES)
                out.writeByte(cappedLangs.size)
                for (lang in cappedLangs) {
                    writeBoundedString(out, lang)
                }
            }

            is StateUpdatePacket -> {
                out.writeInt(packet.sessionId)
                out.writeByte(packet.state.wireId)
            }

            is TranscriptUpdatePacket -> {
                out.writeInt(packet.sessionId)
                out.writeByte(packet.kind.wireId)
                out.writeInt(packet.segmentId)
                out.writeBoolean(packet.isSessionComplete)
                writeBoundedString(out, packet.text)
            }

            is ErrorPacket -> {
                out.writeInt(packet.sessionId)
                out.writeShort(packet.code.wireId)
                writeBoundedString(out, packet.reason)
            }
        }

        out.flush()
        val result = baos.toByteArray()
        require(result.size <= AsrProtocol.MAX_PLUGIN_MESSAGE_BYTES) {
            "Encoded packet exceeds plugin messaging ceiling (${result.size} > ${AsrProtocol.MAX_PLUGIN_MESSAGE_BYTES})"
        }
        return result
    }

    fun decode(bytes: ByteArray): AsrPacket {
        require(bytes.size >= 2) { "Packet too short: ${bytes.size} bytes" }
        require(bytes.size <= AsrProtocol.MAX_PLUGIN_MESSAGE_BYTES) {
            "Packet exceeds max size: ${bytes.size}"
        }

        val input = DataInputStream(ByteArrayInputStream(bytes))
        try {
            val wireVersion = input.readUnsignedByte()
            require(wireVersion == AsrProtocol.WIRE_FORMAT_VERSION) {
                "Unsupported wire format version: $wireVersion"
            }
            val packetId = input.readUnsignedByte()

            return when (packetId) {
                AsrProtocol.PACKET_C2S_HELLO -> {
                    val protocolVersion = input.readUnsignedShort()
                    val codecCount = input.readUnsignedByte()
                    require(codecCount <= 16) { "Invalid codec count: $codecCount" }
                    val codecs = ArrayList<AudioCodec>(codecCount)
                    repeat(codecCount) {
                        val wireId = input.readUnsignedByte()
                        AudioCodec.fromWireId(wireId)?.let { codecs.add(it) }
                    }
                    val clientVersion = readBoundedString(input)
                    HelloPacket(protocolVersion, codecs, clientVersion)
                }

                AsrProtocol.PACKET_C2S_SESSION_START -> {
                    val sessionId = input.readInt()
                    val codecId = input.readUnsignedByte()
                    val codec = AudioCodec.fromWireId(codecId)
                        ?: throw IllegalArgumentException("Unknown audio codec wireId: $codecId")
                    val sampleRateHz = input.readInt()
                    val channels = input.readUnsignedByte()
                    val frameDurationMs = input.readUnsignedShort()
                    val languageHint = readBoundedString(input)
                    val hotwords = if (input.available() > 0) {
                        val count = input.readUnsignedByte()
                        require(count <= AsrProtocol.MAX_HOTWORDS) { "Too many hotwords: $count" }
                        List(count) { readBoundedString(input) }
                    } else {
                        emptyList()
                    }
                    SessionStartPacket(sessionId, codec, sampleRateHz, channels, frameDurationMs, languageHint, hotwords)
                }

                AsrProtocol.PACKET_C2S_AUDIO_CHUNK -> {
                    val sessionId = input.readInt()
                    val sequence = input.readInt()
                    val speechActive = input.readBoolean()
                    val rmsLevel = input.readFloat()
                    val frameCount = input.readUnsignedByte()
                    require(frameCount <= AsrProtocol.MAX_OPUS_FRAMES_PER_CHUNK) {
                        "Audio chunk has too many frames: $frameCount"
                    }
                    val frames = ArrayList<ByteArray>(frameCount)
                    repeat(frameCount) {
                        val len = input.readUnsignedShort()
                        require(len <= AsrProtocol.MAX_OPUS_FRAME_BYTES) {
                            "Audio frame exceeds max bytes: $len"
                        }
                        val frame = ByteArray(len)
                        input.readFully(frame)
                        frames.add(frame)
                    }
                    AudioChunkPacket(sessionId, sequence, frames, speechActive, rmsLevel)
                }

                AsrProtocol.PACKET_C2S_END_OF_SPEECH -> {
                    val sessionId = input.readInt()
                    val lastSequence = input.readInt()
                    EndOfSpeechPacket(sessionId, lastSequence)
                }

                AsrProtocol.PACKET_C2S_SESSION_CANCEL -> {
                    val sessionId = input.readInt()
                    val reason = readBoundedString(input)
                    SessionCancelPacket(sessionId, reason)
                }

                AsrProtocol.PACKET_S2C_SERVER_CONFIG -> {
                    val enabled = input.readBoolean()
                    val maxPhraseDurationMs = input.readInt()
                    val cooldownMs = input.readInt()
                    val mode = AsrServerMode.fromWireId(input.readUnsignedByte())
                    val codecId = input.readUnsignedByte()
                    val codec = AudioCodec.fromWireId(codecId) ?: AudioCodec.OPUS_16K_MONO
                    val serverVersion = readBoundedString(input)
                    val defaultLanguage = if (input.available() > 0) readBoundedString(input) else ""
                    val availableLanguages = if (input.available() > 0) {
                        val count = input.readUnsignedByte()
                        require(count <= AsrProtocol.MAX_LANGUAGES) { "Too many languages: $count" }
                        List(count) { readBoundedString(input) }
                    } else {
                        emptyList()
                    }
                    ServerConfigPacket(
                        enabled = enabled,
                        maxPhraseDurationMs = maxPhraseDurationMs,
                        cooldownMs = cooldownMs,
                        mode = mode,
                        selectedCodec = codec,
                        serverVersion = serverVersion,
                        defaultLanguage = defaultLanguage,
                        availableLanguages = availableLanguages,
                    )
                }

                AsrProtocol.PACKET_S2C_STATE_UPDATE -> {
                    val sessionId = input.readInt()
                    val state = AsrState.fromWireId(input.readUnsignedByte())
                    StateUpdatePacket(sessionId, state)
                }

                AsrProtocol.PACKET_S2C_TRANSCRIPT_UPDATE -> {
                    val sessionId = input.readInt()
                    val kind = TranscriptKind.fromWireId(input.readUnsignedByte())
                    val segmentId = input.readInt()
                    val isComplete = input.readBoolean()
                    val text = readBoundedString(input)
                    TranscriptUpdatePacket(sessionId, kind, text, segmentId, isComplete)
                }

                AsrProtocol.PACKET_S2C_ERROR -> {
                    val sessionId = input.readInt()
                    val code = AsrErrorCode.fromWireId(input.readUnsignedShort())
                    val reason = readBoundedString(input)
                    ErrorPacket(sessionId, code, reason)
                }

                else -> throw IllegalArgumentException("Unknown packetId: 0x${packetId.toString(16)}")
            }
        } catch (e: EOFException) {
            throw IllegalArgumentException("Truncated sqdasr packet (${bytes.size} bytes)", e)
        }
    }

    fun decodeClientToServer(bytes: ByteArray): ClientToServerPacket {
        val packet = decode(bytes)
        return packet as? ClientToServerPacket
            ?: throw IllegalArgumentException("Expected C2S packet, got ${packet::class.simpleName}")
    }

    fun decodeServerToClient(bytes: ByteArray): ServerToClientPacket {
        val packet = decode(bytes)
        return packet as? ServerToClientPacket
            ?: throw IllegalArgumentException("Expected S2C packet, got ${packet::class.simpleName}")
    }

    private fun writeBoundedString(out: DataOutputStream, value: String) {
        val utf8 = value.toByteArray(Charsets.UTF_8)
        require(utf8.size <= AsrProtocol.MAX_STRING_BYTES) {
            "String payload exceeds max bytes: ${utf8.size}"
        }
        out.writeShort(utf8.size)
        out.write(utf8)
    }

    private fun readBoundedString(input: DataInputStream): String {
        val len = input.readUnsignedShort()
        require(len <= AsrProtocol.MAX_STRING_BYTES) {
            "String payload exceeds max bytes: $len"
        }
        if (len == 0) return ""
        val bytes = ByteArray(len)
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }
}
