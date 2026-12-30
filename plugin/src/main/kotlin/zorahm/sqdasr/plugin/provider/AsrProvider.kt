package zorahm.sqdasr.plugin.provider

import zorahm.sqdasr.protocol.AsrErrorCode
import zorahm.sqdasr.protocol.AsrServerMode
import java.util.UUID

data class AsrSessionRequest(
    val sessionId: Int,
    val playerUuid: UUID,
    val playerName: String,
    val language: String,
    val hotwords: List<String>,
)

interface AsrSessionCallback {
    fun onInterim(text: String)
    fun onFinal(text: String, isSessionComplete: Boolean)
    fun onError(code: AsrErrorCode, detail: String)
}

/**
 * Active recognition session owned by an [AsrProvider].
 * All methods are invoked strictly off the main Minecraft server thread.
 */
interface AsrProviderSession {
    /** Feeds decoded 16 kHz mono signed 16-bit little-endian PCM bytes. */
    fun pushPcm(pcmLeBytes: ByteArray)

    /** Signals end-of-speech and triggers final recognition. */
    fun finish()

    /** Immediately cancels recognition and releases underlying resources. */
    fun cancel(reason: String)
}

/**
 * Pluggable ASR backend abstraction supporting both real-time streaming engines
 * (`INTERIM` + `FINAL`) and batch/utterance engines (`PROCESSING` -> `FINAL`).
 */
interface AsrProvider {
    val id: String
    val mode: AsrServerMode
    val isReady: Boolean
    val statusDetail: String
    val supportedLanguages: List<String>

    fun start()
    fun shutdown()

    fun openSession(request: AsrSessionRequest, callback: AsrSessionCallback): AsrProviderSession
}
