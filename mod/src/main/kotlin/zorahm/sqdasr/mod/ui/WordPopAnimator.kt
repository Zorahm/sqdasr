package zorahm.sqdasr.mod.ui

import kotlin.math.roundToInt

/**
 * Tracks newly confirmed `FINAL` word spans for crisp 120-150 ms ease-out pop-in animations
 * (2-3 px upward rise + alpha fade-in) strictly driven by monotonic milliseconds.
 */
class WordPopAnimator(
    private val defaultDurationMs: Long = 140L,
    private val wordStaggerMs: Long = 22L,
    private val maxStaggerMs: Long = 88L,
    private val risePixels: Float = 2.6f,
) {
    data class WordSpan(
        val startIndex: Int,
        val endIndex: Int,
        val startTimeMs: Long,
        val durationMs: Long,
    )

    data class PopSample(
        val offsetY: Int,
        val alpha: Float,
    )

    private val spans = ArrayList<WordSpan>()

    fun registerInsertedWords(baseIndex: Int, insertedText: String, nowMs: Long) {
        if (insertedText.isEmpty()) return
        var i = 0
        var wordIdx = 0
        val n = insertedText.length
        while (i < n) {
            while (i < n && insertedText[i].isWhitespace()) i++
            if (i >= n) break
            val start = i
            while (i < n && !insertedText[i].isWhitespace()) i++
            val end = i
            val stagger = (wordIdx * wordStaggerMs).coerceAtMost(maxStaggerMs)
            spans.add(
                WordSpan(
                    startIndex = baseIndex + start,
                    endIndex = baseIndex + end,
                    startTimeMs = nowMs + stagger,
                    durationMs = defaultDurationMs,
                ),
            )
            wordIdx++
        }
    }

    fun pruneExpired(nowMs: Long) {
        if (spans.isEmpty()) return
        spans.removeIf { nowMs >= it.startTimeMs + it.durationMs }
    }

    fun hasActive(nowMs: Long): Boolean {
        pruneExpired(nowMs)
        return spans.isNotEmpty()
    }

    fun sampleChar(charIndex: Int, nowMs: Long): PopSample? {
        for (i in spans.lastIndex downTo 0) {
            val span = spans[i]
            if (charIndex in span.startIndex until span.endIndex) {
                val elapsed = nowMs - span.startTimeMs
                if (elapsed <= 0L) {
                    return PopSample(offsetY = risePixels.roundToInt(), alpha = 0.08f)
                }
                if (elapsed >= span.durationMs) {
                    return null
                }
                val t = elapsed.toFloat() / span.durationMs.toFloat()
                val eased = PixelArtRenderer.easeOutCubic(t)
                val offsetY = ((1f - eased) * risePixels).roundToInt()
                return PopSample(offsetY = offsetY, alpha = eased.coerceIn(0.08f, 1f))
            }
        }
        return null
    }

    fun clear() {
        spans.clear()
    }
}
