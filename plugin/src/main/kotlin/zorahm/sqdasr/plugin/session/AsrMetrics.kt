package zorahm.sqdasr.plugin.session

import java.util.concurrent.atomic.AtomicLong

/**
 * Lock-free runtime statistics displayed in `/sqdasr status`.
 */
class AsrMetrics {
    private val totalStarted = AtomicLong(0)
    private val totalCompleted = AtomicLong(0)
    private val totalFailed = AtomicLong(0)
    private val totalRecognitionLatencyMs = AtomicLong(0)

    fun recordStarted() {
        totalStarted.incrementAndGet()
    }

    fun recordCompleted(recognitionLatencyMs: Long) {
        totalCompleted.incrementAndGet()
        totalRecognitionLatencyMs.addAndGet(recognitionLatencyMs.coerceAtLeast(0L))
    }

    fun recordFailed() {
        totalFailed.incrementAndGet()
    }

    val startedCount: Long get() = totalStarted.get()
    val completedCount: Long get() = totalCompleted.get()
    val failedCount: Long get() = totalFailed.get()

    val averageLatencyMs: Long
        get() {
            val done = totalCompleted.get()
            return if (done <= 0L) 0L else totalRecognitionLatencyMs.get() / done
        }
}
