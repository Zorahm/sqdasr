package zorahm.sqdasr.mod.network

import net.fabricmc.fabric.api.client.networking.v1.C2SPlayChannelEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import org.slf4j.LoggerFactory
import zorahm.sqdasr.protocol.AsrPacketCodec
import zorahm.sqdasr.protocol.AsrProtocol
import zorahm.sqdasr.protocol.AudioChunkPacket
import zorahm.sqdasr.protocol.AudioCodec
import zorahm.sqdasr.protocol.ClientToServerPacket
import zorahm.sqdasr.protocol.EndOfSpeechPacket
import zorahm.sqdasr.protocol.ErrorPacket
import zorahm.sqdasr.protocol.HelloPacket
import zorahm.sqdasr.protocol.ServerConfigPacket
import zorahm.sqdasr.protocol.SessionCancelPacket
import zorahm.sqdasr.protocol.SessionStartPacket
import zorahm.sqdasr.protocol.StateUpdatePacket
import zorahm.sqdasr.protocol.TranscriptUpdatePacket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real server-backed transport communicating over Minecraft Plugin Messaging (`sqdasr:main`).
 */
class PluginChannelTransport(
    private val clientVersion: String,
) : AsrTransport {

    private val logger = LoggerFactory.getLogger("sqdasr-net")

    override val name: String = "plugin-channel"
    override val isMock: Boolean = false

    @Volatile
    private var activeListener: AsrTransportListener? = null

    @Volatile
    private var onChannelAvailable: (() -> Unit)? = null

    fun registerNetworkingOnce(onChannelAvailable: (() -> Unit)? = null) {
        if (onChannelAvailable != null) {
            this.onChannelAvailable = onChannelAvailable
        }
        if (!registered.compareAndSet(false, true)) return
        PayloadTypeRegistry.playC2S().register(SqdAsrPayload.TYPE, SqdAsrPayload.STREAM_CODEC)
        PayloadTypeRegistry.playS2C().register(SqdAsrPayload.TYPE, SqdAsrPayload.STREAM_CODEC)

        ClientPlayNetworking.registerGlobalReceiver(SqdAsrPayload.TYPE) { payload, context ->
            context.client().execute {
                handleIncomingBytes(payload.data)
            }
        }

        // Paper sends minecraft:register right around or shortly after JOIN;
        // fire handshake immediately as soon as `sqdasr:main` becomes sendable.
        C2SPlayChannelEvents.REGISTER.register { _, _, client, channels ->
            if (SqdAsrPayload.CHANNEL_IDENTIFIER in channels) {
                client.execute {
                    this.onChannelAvailable?.invoke()
                }
            }
        }
    }

    fun setAlwaysListener(listener: AsrTransportListener?) {
        activeListener = listener
    }

    fun canSendNow(): Boolean = ClientPlayNetworking.canSend(SqdAsrPayload.TYPE)

    override fun connect(listener: AsrTransportListener) {
        activeListener = listener
        sendHello()
    }

    override fun disconnect() {
        // Keep listener if server sends an updated ServerConfig later while connected;
        // cleared explicitly on world disconnect.
    }

    fun sendHello(): Boolean {
        return sendPacket(
            HelloPacket(
                protocolVersion = AsrProtocol.PROTOCOL_VERSION,
                supportedCodecs = listOf(AudioCodec.OPUS_16K_MONO),
                clientVersion = clientVersion,
            ),
        )
    }

    override fun startSession(sessionId: Int, languageHint: String, codec: AudioCodec) {
        sendPacket(
            SessionStartPacket(
                sessionId = sessionId,
                codec = codec,
                sampleRateHz = AsrProtocol.SAMPLE_RATE_HZ,
                channels = AsrProtocol.CHANNELS,
                frameDurationMs = AsrProtocol.FRAME_DURATION_MS,
                languageHint = languageHint,
            ),
        )
    }

    override fun sendAudioChunk(
        sessionId: Int,
        sequence: Int,
        opusFrames: List<ByteArray>,
        speechActive: Boolean,
        rmsLevel: Float,
    ) {
        if (opusFrames.isEmpty()) return
        sendPacket(
            AudioChunkPacket(
                sessionId = sessionId,
                sequence = sequence,
                frames = opusFrames,
                speechActive = speechActive,
                rmsLevel = rmsLevel,
            ),
        )
    }

    override fun endOfSpeech(sessionId: Int, lastSequence: Int) {
        sendPacket(EndOfSpeechPacket(sessionId = sessionId, lastSequence = lastSequence))
    }

    override fun cancelSession(sessionId: Int, reason: String) {
        sendPacket(SessionCancelPacket(sessionId = sessionId, reason = reason))
    }

    private fun sendPacket(packet: ClientToServerPacket): Boolean {
        if (!ClientPlayNetworking.canSend(SqdAsrPayload.TYPE)) {
            return false
        }
        return try {
            val encoded = AsrPacketCodec.encode(packet)
            ClientPlayNetworking.send(SqdAsrPayload(encoded))
            true
        } catch (e: Exception) {
            logger.warn("Failed to send sqdasr packet {}: {}", packet::class.simpleName, e.message)
            false
        }
    }

    private fun handleIncomingBytes(bytes: ByteArray) {
        val listener = activeListener ?: return
        val packet = try {
            AsrPacketCodec.decodeServerToClient(bytes)
        } catch (e: Exception) {
            logger.warn("Ignoring malformed S2C sqdasr payload ({} bytes): {}", bytes.size, e.message)
            return
        }

        when (packet) {
            is ServerConfigPacket -> listener.onServerConfig(packet)
            is StateUpdatePacket -> listener.onStateUpdate(packet)
            is TranscriptUpdatePacket -> listener.onTranscriptUpdate(packet)
            is ErrorPacket -> listener.onError(packet)
        }
    }

    companion object {
        private val registered = AtomicBoolean(false)
    }
}
