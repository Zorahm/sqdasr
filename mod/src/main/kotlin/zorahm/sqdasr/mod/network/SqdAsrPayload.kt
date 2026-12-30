package zorahm.sqdasr.mod.network

import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.Identifier
import zorahm.sqdasr.protocol.AsrProtocol

/**
 * Raw-bytes CustomPacketPayload on `sqdasr:main`, wire-compatible with vanilla/Paper Plugin Messaging.
 */
data class SqdAsrPayload(val data: ByteArray) : CustomPacketPayload {

    override fun type(): CustomPacketPayload.Type<SqdAsrPayload> = TYPE

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SqdAsrPayload) return false
        return data.contentEquals(other.data)
    }

    override fun hashCode(): Int = data.contentHashCode()

    companion object {
        val CHANNEL_IDENTIFIER: Identifier = Identifier.fromNamespaceAndPath(
            AsrProtocol.CHANNEL_NAMESPACE,
            AsrProtocol.CHANNEL_PATH,
        )

        val TYPE: CustomPacketPayload.Type<SqdAsrPayload> = CustomPacketPayload.Type(CHANNEL_IDENTIFIER)

        val STREAM_CODEC: StreamCodec<FriendlyByteBuf, SqdAsrPayload> = StreamCodec.of(
            { buf, payload ->
                buf.writeBytes(payload.data)
            },
            { buf ->
                val readable = buf.readableBytes().coerceAtLeast(0)
                val clamped = readable.coerceAtMost(AsrProtocol.MAX_PLUGIN_MESSAGE_BYTES)
                val bytes = ByteArray(clamped)
                buf.readBytes(bytes)
                if (readable > clamped) {
                    buf.skipBytes(readable - clamped)
                }
                SqdAsrPayload(bytes)
            },
        )
    }
}
