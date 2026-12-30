package zorahm.sqdasr.mod.network

import zorahm.sqdasr.protocol.AsrServerMode
import zorahm.sqdasr.protocol.AsrState
import zorahm.sqdasr.protocol.AudioCodec
import zorahm.sqdasr.protocol.ServerConfigPacket
import zorahm.sqdasr.protocol.StateUpdatePacket
import zorahm.sqdasr.protocol.TranscriptKind
import zorahm.sqdasr.protocol.TranscriptUpdatePacket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Built-in local Mock transport for testing the complete UI, microphone RMS equalizer,
 * word pop-in animations, and Quick Dictate workflow without a server plugin.
 *
 * Accepts real microphone audio chunks/RMS from the client while simulating realistic
 * ASR latency and streaming `INTERIM` -> `PROCESSING` -> `FINAL` transcript updates.
 */
class MockAsrTransport(
    private val dispatchToMainThread: (Runnable) -> Unit,
) : AsrTransport {

    override val name: String = "mock"
    override val isMock: Boolean = true

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "sqdasr-mock-transport").apply { isDaemon = true }
    }

    @Volatile
    private var listener: AsrTransportListener? = null

    private val activeSessionId = AtomicInteger(0)
    private val speechTriggered = AtomicBoolean(false)
    private val finishedSession = AtomicBoolean(false)
    private val phraseCursor = AtomicInteger(0)
    private val scheduledTasks = CopyOnWriteArrayList<ScheduledFuture<*>>()

    @Volatile
    private var activePhrase: MockPhrase = MOCK_PHRASES[0]
    @Volatile
    private var lastInterimEmitted: String = ""

    override fun connect(listener: AsrTransportListener) {
        this.listener = listener
        cancelAllTasks()
        schedule(60L) {
            emit {
                it.onServerConfig(
                    ServerConfigPacket(
                        enabled = true,
                        maxPhraseDurationMs = 15_000,
                        cooldownMs = 400,
                        mode = AsrServerMode.STREAMING,
                        selectedCodec = AudioCodec.OPUS_16K_MONO,
                        serverVersion = "mock-local",
                    ),
                )
            }
        }
    }

    override fun disconnect() {
        activeSessionId.set(0)
        cancelAllTasks()
        listener = null
    }

    override fun startSession(sessionId: Int, languageHint: String, codec: AudioCodec) {
        cancelAllTasks()
        activeSessionId.set(sessionId)
        speechTriggered.set(false)
        finishedSession.set(false)
        lastInterimEmitted = ""
        activePhrase = MOCK_PHRASES[phraseCursor.getAndIncrement() % MOCK_PHRASES.size]

        emit { it.onStateUpdate(StateUpdatePacket(sessionId, AsrState.LISTENING)) }

        // If the user hasn't crossed VAD yet (e.g., quiet mic or quick click test),
        // begin streaming simulated interim drafts after a brief natural grace period.
        schedule(650L) {
            if (activeSessionId.get() == sessionId && !finishedSession.get()) {
                beginInterimStreamingIfNeeded(sessionId)
            }
        }
    }

    override fun sendAudioChunk(
        sessionId: Int,
        sequence: Int,
        opusFrames: List<ByteArray>,
        speechActive: Boolean,
        rmsLevel: Float,
    ) {
        if (activeSessionId.get() != sessionId || finishedSession.get()) return
        if (speechActive || rmsLevel >= 0.015f) {
            beginInterimStreamingIfNeeded(sessionId)
        }
    }

    override fun endOfSpeech(sessionId: Int, lastSequence: Int) {
        if (activeSessionId.get() != sessionId) return
        if (!finishedSession.compareAndSet(false, true)) return

        cancelAllTasks()
        val phrase = activePhrase
        emit { it.onStateUpdate(StateUpdatePacket(sessionId, AsrState.PROCESSING)) }

        // Simulate realistic server-side ASR finalization delay (480 ms).
        schedule(480L) {
            if (activeSessionId.get() != sessionId) return@schedule
            emit {
                it.onTranscriptUpdate(
                    TranscriptUpdatePacket(
                        sessionId = sessionId,
                        kind = TranscriptKind.FINAL,
                        text = phrase.finalText,
                        segmentId = 1,
                        isSessionComplete = true,
                    ),
                )
            }
            emit { it.onStateUpdate(StateUpdatePacket(sessionId, AsrState.IDLE)) }
            activeSessionId.compareAndSet(sessionId, 0)
        }
    }

    override fun cancelSession(sessionId: Int, reason: String) {
        if (activeSessionId.get() != sessionId) return
        finishedSession.set(true)
        activeSessionId.set(0)
        cancelAllTasks()
    }

    fun shutdown() {
        disconnect()
        scheduler.shutdownNow()
    }

    private fun beginInterimStreamingIfNeeded(sessionId: Int) {
        if (!speechTriggered.compareAndSet(false, true)) return
        val phrase = activePhrase

        // Stream progressive interim drafts, committing an early partial FINAL segment on longer phrases
        // so both multi-segment FINAL pop-in and live INTERIM grey preview can be observed cleanly!
        var delayMs = 140L
        phrase.steps.forEachIndexed { idx, step ->
            schedule(delayMs) {
                if (activeSessionId.get() != sessionId || finishedSession.get()) return@schedule
                when (step.kind) {
                    TranscriptKind.INTERIM -> {
                        lastInterimEmitted = step.text
                        emit {
                            it.onTranscriptUpdate(
                                TranscriptUpdatePacket(
                                    sessionId = sessionId,
                                    kind = TranscriptKind.INTERIM,
                                    text = step.text,
                                    segmentId = idx + 1,
                                    isSessionComplete = false,
                                ),
                            )
                        }
                    }

                    TranscriptKind.FINAL -> {
                        lastInterimEmitted = ""
                        emit {
                            it.onTranscriptUpdate(
                                TranscriptUpdatePacket(
                                    sessionId = sessionId,
                                    kind = TranscriptKind.FINAL,
                                    text = step.text,
                                    segmentId = idx + 1,
                                    isSessionComplete = false,
                                ),
                            )
                        }
                    }
                }
            }
            delayMs += step.delayAfterMs
        }
    }

    private fun schedule(delayMs: Long, block: () -> Unit) {
        if (scheduler.isShutdown) return
        lateinit var future: ScheduledFuture<*>
        future = scheduler.schedule(
            {
                scheduledTasks.remove(future)
                block()
            },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
        scheduledTasks.add(future)
    }

    private fun cancelAllTasks() {
        for (task in scheduledTasks) {
            task.cancel(false)
        }
        scheduledTasks.clear()
    }

    private fun emit(block: (AsrTransportListener) -> Unit) {
        val target = listener ?: return
        dispatchToMainThread(Runnable {
            if (listener === target) {
                block(target)
            }
        })
    }

    private data class MockStep(
        val kind: TranscriptKind,
        val text: String,
        val delayAfterMs: Long,
    )

    private data class MockPhrase(
        val steps: List<MockStep>,
        val finalText: String,
    )

    companion object {
        private val MOCK_PHRASES: List<MockPhrase> = listOf(
            MockPhrase(
                steps = listOf(
                    MockStep(TranscriptKind.INTERIM, "Погнали", 320L),
                    MockStep(TranscriptKind.INTERIM, "Погнали в Незер", 340L),
                    MockStep(TranscriptKind.INTERIM, "Погнали в Незер, я взял", 380L),
                    MockStep(TranscriptKind.INTERIM, "Погнали в Незер, я взял золотой шлем", 420L),
                ),
                finalText = "Погнали в Незер, я взял золотой шлем!",
            ),
            MockPhrase(
                steps = listOf(
                    MockStep(TranscriptKind.INTERIM, "Скинь", 300L),
                    MockStep(TranscriptKind.INTERIM, "Скинь факелы и еду", 360L),
                    MockStep(TranscriptKind.INTERIM, "Скинь факелы и немного еды у портала", 420L),
                ),
                finalText = "Скинь факелы и немного еды у портала.",
            ),
            MockPhrase(
                steps = listOf(
                    MockStep(TranscriptKind.INTERIM, "Проверяю", 300L),
                    MockStep(TranscriptKind.INTERIM, "Проверяю голосовой ввод", 350L),
                    MockStep(TranscriptKind.INTERIM, "Проверяю голосовой ввод в чате", 400L),
                ),
                finalText = "Проверяю голосовой ввод в чате, слышно отлично!",
            ),
            MockPhrase(
                steps = listOf(
                    MockStep(TranscriptKind.INTERIM, "Осторожно", 280L),
                    MockStep(TranscriptKind.INTERIM, "Осторожно, там за углом", 360L),
                    MockStep(TranscriptKind.INTERIM, "Осторожно, там за углом крипер", 400L),
                ),
                finalText = "Осторожно, там за углом крипер!",
            ),
        )
    }
}
