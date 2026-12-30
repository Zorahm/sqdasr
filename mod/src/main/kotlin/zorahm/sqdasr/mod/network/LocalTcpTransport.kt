package zorahm.sqdasr.mod.network

import org.slf4j.LoggerFactory
import zorahm.sqdasr.protocol.AsrErrorCode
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
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct TCP transport speaking the exact `:common` `AsrPacketCodec` wire format
 * (length-prefixed with 4-byte big-endian u32) to a local `sqdasr-worker` TinyASR process.
 */
class LocalTcpTransport(
    private val clientVersion: String,
    private val endpointProvider: () -> Pair<String, Int>,
    private val dispatchToMainThread: (Runnable) -> Unit,
) : AsrTransport {

    private val logger = LoggerFactory.getLogger("sqdasr-local-worker")

    override val name: String = "tinyasr-local"
    override val isMock: Boolean = false
    override val isLocalWorker: Boolean = true

    private val writeLock = Any()
    private val connected = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)

    @Volatile
    private var listener: AsrTransportListener? = null
    @Volatile
    private var socket: Socket? = null
    @Volatile
    private var outStream: DataOutputStream? = null
    @Volatile
    private var readerThread: Thread? = null
    @Volatile
    private var onConnectFailure: (() -> Unit)? = null

    val isConnected: Boolean
        get() = connected.get()

    fun connect(listener: AsrTransportListener, onConnectFailure: (() -> Unit)?) {
        disconnect()
        this.listener = listener
        this.onConnectFailure = onConnectFailure
        closing.set(false)

        val (host, port) = endpointProvider()
        val thread = Thread(
            {
                runConnectionLoop(host, port, listener, onConnectFailure)
            },
            "sqdasr-local-tcp",
        ).apply {
            isDaemon = true
        }
        readerThread = thread
        thread.start()
    }

    override fun connect(listener: AsrTransportListener) {
        connect(listener, null)
    }

    override fun disconnect() {
        closing.set(true)
        connected.set(false)
        onConnectFailure = null
        synchronized(writeLock) {
            runCatching { outStream?.close() }
            outStream = null
            runCatching { socket?.close() }
            socket = null
        }
        val t = readerThread
        readerThread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(200) }
        }
        listener = null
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
        if (opusFrames.isEmpty() || !connected.get()) return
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

    private fun runConnectionLoop(
        host: String,
        port: Int,
        targetListener: AsrTransportListener,
        failureCallback: (() -> Unit)?,
    ) {
        val sock = Socket()
        try {
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(host, port), 350)
            val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 16_384))
            val output = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 16_384))
            synchronized(writeLock) {
                if (closing.get()) {
                    runCatching { sock.close() }
                    return
                }
                socket = sock
                outStream = output
                connected.set(true)
            }

            logger.info("Connected to local TinyASR worker at {}:{}", host, port)
            sendPacket(
                HelloPacket(
                    protocolVersion = AsrProtocol.PROTOCOL_VERSION,
                    supportedCodecs = listOf(AudioCodec.PCM_S16LE_16K_MONO, AudioCodec.OPUS_16K_MONO),
                    clientVersion = clientVersion,
                ),
            )

            while (!closing.get() && connected.get()) {
                val frameLen = try {
                    input.readInt()
                } catch (_: EOFException) {
                    break
                }
                if (frameLen <= 0 || frameLen > AsrProtocol.MAX_PLUGIN_MESSAGE_BYTES) {
                    logger.warn("Invalid frame length from local worker: {}", frameLen)
                    break
                }
                val payload = ByteArray(frameLen)
                input.readFully(payload)
                val packet = AsrPacketCodec.decodeServerToClient(payload)
                dispatchToMainThread(Runnable {
                    if (listener === targetListener) {
                        when (packet) {
                            is ServerConfigPacket -> targetListener.onServerConfig(packet)
                            is StateUpdatePacket -> targetListener.onStateUpdate(packet)
                            is TranscriptUpdatePacket -> targetListener.onTranscriptUpdate(packet)
                            is ErrorPacket -> targetListener.onError(packet)
                        }
                    }
                })
            }
        } catch (e: Exception) {
            val wasConnected = connected.getAndSet(false)
            if (!closing.get()) {
                if (!wasConnected) {
                    logger.debug("Local TinyASR worker not reachable at {}:{} ({})", host, port, e.message)
                    if (failureCallback != null) {
                        dispatchToMainThread(Runnable { failureCallback() })
                    }
                } else {
                    logger.warn("Lost connection to local TinyASR worker: {}", e.message)
                    dispatchToMainThread(Runnable {
                        if (listener === targetListener) {
                            targetListener.onError(
                                ErrorPacket(
                                    sessionId = 0,
                                    code = AsrErrorCode.ASR_BACKEND_UNAVAILABLE,
                                    reason = "TinyASR worker disconnected",
                                ),
                            )
                        }
                    })
                }
            }
        } finally {
            connected.set(false)
            synchronized(writeLock) {
                if (socket === sock) {
                    outStream = null
                    socket = null
                }
            }
            runCatching { sock.close() }
        }
    }

    private fun sendPacket(packet: ClientToServerPacket) {
        if (!connected.get()) return
        val encoded = AsrPacketCodec.encode(packet)
        synchronized(writeLock) {
            val out = outStream ?: return
            try {
                out.writeInt(encoded.size)
                out.write(encoded)
                out.flush()
            } catch (e: Exception) {
                if (!closing.get()) {
                    logger.warn("Write failed to local TinyASR worker: {}", e.message)
                }
                connected.set(false)
                runCatching { socket?.close() }
            }
        }
    }
}
