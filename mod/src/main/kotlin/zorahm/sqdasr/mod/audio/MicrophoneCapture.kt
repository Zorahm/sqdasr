package zorahm.sqdasr.mod.audio

import org.slf4j.LoggerFactory
import zorahm.sqdasr.protocol.AsrErrorCode
import zorahm.sqdasr.protocol.AsrProtocol
import zorahm.sqdasr.protocol.AudioCodec
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine
import kotlin.math.sqrt

data class CaptureConfig(
    val deviceName: String,
    val vadThresholdRms: Float,
    val silenceHangoverMs: Int,
    val opusBitrateBps: Int,
    val framesPerChunk: Int,
    val codec: AudioCodec = AudioCodec.OPUS_16K_MONO,
    val streamSilence: Boolean = false,
)

interface MicrophoneListener {
    fun onAudioChunk(
        sessionId: Int,
        sequence: Int,
        opusFrames: List<ByteArray>,
        speechActive: Boolean,
        rmsLevel: Float,
    )

    fun onCaptureError(sessionId: Int, code: AsrErrorCode, detail: String)
}

/**
 * Background microphone capturer (`16 kHz`, `16-bit PCM`, mono) with local RMS/VAD gating
 * and Concentus Opus frame encoding.
 */
class MicrophoneCapture {
    private val logger = LoggerFactory.getLogger("sqdasr-audio")

    private val running = AtomicBoolean(false)
    @Volatile
    private var activeLine: TargetDataLine? = null
    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    var latestRms: Float = 0f
        private set

    @Volatile
    var speechDetectedInSession: Boolean = false
        private set

    @Volatile
    var lastSequenceSent: Int = 0
        private set

    val isCapturing: Boolean
        get() = running.get()

    fun start(sessionId: Int, config: CaptureConfig, listener: MicrophoneListener): Boolean {
        stop()

        val lineResult = openTargetLine(config.deviceName)
        if (lineResult.errorCode != null || lineResult.line == null) {
            val code = lineResult.errorCode ?: AsrErrorCode.MIC_UNAVAILABLE
            val detail = lineResult.errorDetail ?: "Microphone unavailable"
            logger.warn("Cannot open microphone (code={}, detail={})", code, detail)
            listener.onCaptureError(sessionId, code, detail)
            return false
        }

        val line = lineResult.line
        val encoder: OpusFrameEncoder? = if (config.codec == AudioCodec.OPUS_16K_MONO) {
            try {
                OpusFrameEncoder(
                    sampleRateHz = AsrProtocol.SAMPLE_RATE_HZ,
                    channels = AsrProtocol.CHANNELS,
                    bitrateBps = config.opusBitrateBps,
                )
            } catch (e: Exception) {
                runCatching { line.close() }
                logger.error("Failed to initialize Concentus Opus encoder", e)
                listener.onCaptureError(sessionId, AsrErrorCode.MIC_CAPTURE_ERROR, "Opus encoder init failed")
                return false
            }
        } else {
            null
        }

        activeLine = line
        latestRms = 0f
        speechDetectedInSession = false
        lastSequenceSent = 0
        running.set(true)

        val thread = Thread(
            {
                runCaptureLoop(sessionId, line, encoder, config, listener)
            },
            "sqdasr-mic-capture-$sessionId",
        ).apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
        }
        workerThread = thread
        thread.start()
        return true
    }

    fun stop() {
        running.set(false)
        val line = activeLine
        activeLine = null
        if (line != null) {
            runCatching { line.stop() }
            runCatching { line.flush() }
            runCatching { line.close() }
        }
        val thread = workerThread
        workerThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(250) }
        }
        latestRms = 0f
    }

    private fun runCaptureLoop(
        sessionId: Int,
        line: TargetDataLine,
        encoder: OpusFrameEncoder?,
        config: CaptureConfig,
        listener: MicrophoneListener,
    ) {
        val pcmBytes = ByteArray(AsrProtocol.BYTES_PER_PCM_FRAME)
        val pcmShorts = ShortArray(AsrProtocol.SAMPLES_PER_FRAME)
        val pendingFrames = ArrayList<ByteArray>(config.framesPerChunk)
        val hangoverFrames = (config.silenceHangoverMs / AsrProtocol.FRAME_DURATION_MS).coerceAtLeast(1)

        var hangoverRemaining = 0
        var sequence = 0
        var batchMaxRms = 0f
        var batchSpeech = false
        // Keep a tiny rolling preroll of the last 2 silent frames so word onsets aren't clipped.
        val prerollFrames = ArrayDeque<ByteArray>(2)

        try {
            line.start()
            while (running.get()) {
                val read = readFully(line, pcmBytes)
                if (read < pcmBytes.size) {
                    if (!running.get()) break
                    continue
                }

                val rms = decodeLittleEndianPcmAndRms(pcmBytes, pcmShorts)
                latestRms = rms

                val aboveThreshold = rms >= config.vadThresholdRms
                if (aboveThreshold) {
                    hangoverRemaining = hangoverFrames
                    speechDetectedInSession = true
                } else if (hangoverRemaining > 0) {
                    hangoverRemaining--
                }

                val speechActive = aboveThreshold || hangoverRemaining > 0
                val encodedFrame = if (encoder != null) {
                    encoder.encode(pcmShorts, AsrProtocol.SAMPLES_PER_FRAME)
                } else {
                    pcmBytes.copyOf()
                }

                if (speechActive || config.streamSilence) {
                    if (pendingFrames.isEmpty() && prerollFrames.isNotEmpty()) {
                        // Prepend preroll frames on speech onset without overflowing chunk ceiling.
                        while (prerollFrames.isNotEmpty() && pendingFrames.size < AsrProtocol.MAX_OPUS_FRAMES_PER_CHUNK - 1) {
                            pendingFrames.add(prerollFrames.removeFirst())
                        }
                    }
                    pendingFrames.add(encodedFrame)
                    if (rms > batchMaxRms) batchMaxRms = rms
                    if (speechActive) batchSpeech = true

                    if (pendingFrames.size >= config.framesPerChunk) {
                        sequence++
                        lastSequenceSent = sequence
                        listener.onAudioChunk(
                            sessionId = sessionId,
                            sequence = sequence,
                            opusFrames = pendingFrames.toList(),
                            speechActive = batchSpeech,
                            rmsLevel = batchMaxRms,
                        )
                        pendingFrames.clear()
                        batchMaxRms = 0f
                        batchSpeech = false
                    }
                } else {
                    // Flush any leftover frames right after hangover expires, then avoid streaming empty silence.
                    if (pendingFrames.isNotEmpty()) {
                        sequence++
                        lastSequenceSent = sequence
                        listener.onAudioChunk(
                            sessionId = sessionId,
                            sequence = sequence,
                            opusFrames = pendingFrames.toList(),
                            speechActive = batchSpeech,
                            rmsLevel = batchMaxRms,
                        )
                        pendingFrames.clear()
                        batchMaxRms = 0f
                        batchSpeech = false
                    }
                    if (prerollFrames.size >= 2) {
                        prerollFrames.removeFirst()
                    }
                    prerollFrames.addLast(encodedFrame)
                }
            }

            // Flush any buffered frames cleanly before loop exits.
            if (pendingFrames.isNotEmpty()) {
                sequence++
                lastSequenceSent = sequence
                listener.onAudioChunk(
                    sessionId = sessionId,
                    sequence = sequence,
                    opusFrames = pendingFrames.toList(),
                    speechActive = batchSpeech,
                    rmsLevel = batchMaxRms,
                )
            }
        } catch (e: Exception) {
            if (running.get()) {
                logger.warn("Microphone capture error in session {}: {}", sessionId, e.message)
                running.set(false)
                listener.onCaptureError(
                    sessionId,
                    AsrErrorCode.MIC_CAPTURE_ERROR,
                    e.message ?: "Capture stream interrupted",
                )
            }
        } finally {
            latestRms = 0f
            runCatching { line.stop() }
            runCatching { line.close() }
        }
    }

    private fun readFully(line: TargetDataLine, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size && running.get()) {
            val n = line.read(buffer, offset, buffer.size - offset)
            if (n <= 0) {
                return offset
            }
            offset += n
        }
        return offset
    }

    private data class OpenLineResult(
        val line: TargetDataLine? = null,
        val errorCode: AsrErrorCode? = null,
        val errorDetail: String? = null,
    )

    private fun openTargetLine(preferredName: String): OpenLineResult {
        val format = PCM_FORMAT
        val info = DataLine.Info(TargetDataLine::class.java, format)

        val candidateMixers = findCaptureMixers(info)
        if (candidateMixers.isEmpty()) {
            return OpenLineResult(
                errorCode = AsrErrorCode.MIC_UNAVAILABLE,
                errorDetail = "No 16 kHz mono recording device found",
            )
        }

        if (preferredName.isNotBlank()) {
            val matched = candidateMixers.firstOrNull {
                it.mixerInfo.name.equals(preferredName, ignoreCase = true)
            } ?: candidateMixers.firstOrNull {
                it.mixerInfo.name.contains(preferredName, ignoreCase = true)
            }
            if (matched == null) {
                return OpenLineResult(
                    errorCode = AsrErrorCode.MIC_UNAVAILABLE,
                    errorDetail = "Configured device not found: $preferredName",
                )
            }
            return tryOpenFromMixer(matched, info, format)
        }

        // Default system capture line first, then fallback to first working capture mixer.
        if (AudioSystem.isLineSupported(info)) {
            val direct = try {
                val line = AudioSystem.getLine(info) as TargetDataLine
                // 4 frames (80 ms) internal buffer for low latency without xruns.
                line.open(format, AsrProtocol.BYTES_PER_PCM_FRAME * 4)
                OpenLineResult(line = line)
            } catch (e: LineUnavailableException) {
                OpenLineResult(errorCode = classifyLineUnavailable(e), errorDetail = e.message)
            } catch (e: SecurityException) {
                OpenLineResult(errorCode = AsrErrorCode.MIC_CAPTURE_ERROR, errorDetail = e.message)
            } catch (e: IllegalArgumentException) {
                OpenLineResult(errorCode = AsrErrorCode.MIC_UNAVAILABLE, errorDetail = e.message)
            }
            if (direct.line != null) return direct
            // If default device is busy, try remaining mixers before giving up.
            var lastError = direct
            for (mixer in candidateMixers) {
                val attempt = tryOpenFromMixer(mixer, info, format)
                if (attempt.line != null) return attempt
                lastError = attempt
            }
            return lastError
        }

        var lastError = OpenLineResult(errorCode = AsrErrorCode.MIC_UNAVAILABLE, errorDetail = "Line not supported")
        for (mixer in candidateMixers) {
            val attempt = tryOpenFromMixer(mixer, info, format)
            if (attempt.line != null) return attempt
            lastError = attempt
        }
        return lastError
    }

    private fun tryOpenFromMixer(mixer: Mixer, info: DataLine.Info, format: AudioFormat): OpenLineResult {
        return try {
            val line = mixer.getLine(info) as TargetDataLine
            line.open(format, AsrProtocol.BYTES_PER_PCM_FRAME * 4)
            OpenLineResult(line = line)
        } catch (e: LineUnavailableException) {
            OpenLineResult(errorCode = classifyLineUnavailable(e), errorDetail = e.message)
        } catch (e: SecurityException) {
            OpenLineResult(errorCode = AsrErrorCode.MIC_CAPTURE_ERROR, errorDetail = e.message)
        } catch (e: IllegalArgumentException) {
            OpenLineResult(errorCode = AsrErrorCode.MIC_UNAVAILABLE, errorDetail = e.message)
        }
    }

    private fun classifyLineUnavailable(e: LineUnavailableException): AsrErrorCode {
        val msg = e.message?.lowercase() ?: ""
        return if (msg.contains("busy") || msg.contains("in use") || msg.contains("already") || msg.contains("unexpected")) {
            AsrErrorCode.MIC_BUSY
        } else {
            AsrErrorCode.MIC_BUSY
        }
    }

    companion object {
        val PCM_FORMAT: AudioFormat = AudioFormat(
            AsrProtocol.SAMPLE_RATE_HZ.toFloat(),
            AsrProtocol.BITS_PER_SAMPLE,
            AsrProtocol.CHANNELS,
            true, // signed
            false, // little-endian
        )

        fun listInputDevices(): List<String> {
            val info = DataLine.Info(TargetDataLine::class.java, PCM_FORMAT)
            return findCaptureMixers(info)
                .map { it.mixerInfo.name }
                .distinct()
        }

        private fun findCaptureMixers(info: DataLine.Info): List<Mixer> {
            val result = ArrayList<Mixer>()
            for (mixerInfo in AudioSystem.getMixerInfo()) {
                val mixer = runCatching { AudioSystem.getMixer(mixerInfo) }.getOrNull() ?: continue
                if (mixer.isLineSupported(info)) {
                    result.add(mixer)
                }
            }
            return result
        }

        internal fun decodeLittleEndianPcmAndRms(pcmBytes: ByteArray, outShorts: ShortArray): Float {
            var sumSq = 0.0
            val count = outShorts.size
            for (i in 0 until count) {
                val lo = pcmBytes[i * 2].toInt() and 0xFF
                val hi = pcmBytes[i * 2 + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort()
                outShorts[i] = sample
                val normalized = sample / 32768.0
                sumSq += normalized * normalized
            }
            return sqrt(sumSq / count).toFloat().coerceIn(0f, 1f)
        }
    }
}
