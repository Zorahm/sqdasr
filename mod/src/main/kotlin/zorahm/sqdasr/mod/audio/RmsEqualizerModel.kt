package zorahm.sqdasr.mod.audio

import kotlin.math.exp
import kotlin.math.sin

/**
 * Delta-time driven RMS smoother and equalizer phase selector (`eq_0..eq_4`).
 * Runs purely in wall-clock milliseconds so motion is smooth at any FPS without 20 TPS stutter.
 */
class RmsEqualizerModel {

    var smoothedLevel: Float = 0f
        private set

    var activePhase: Int = 0
        private set

    private var elapsedMs: Double = 0.0
    private var lastPhaseSwitchMs: Double = 0.0

    fun reset() {
        smoothedLevel = 0f
        activePhase = 0
        lastPhaseSwitchMs = elapsedMs
    }

    /**
     * Advances the smoother by [deltaTimeMs] using the latest local microphone [rawRms] (`0..1`).
     * Returns the discrete equalizer sprite index `0..4`.
     */
    fun update(rawRms: Float, listening: Boolean, deltaTimeMs: Double): Int {
        val dt = deltaTimeMs.coerceIn(0.0, 100.0)
        elapsedMs += dt

        val target = if (listening) {
            // Perceptual loudness curve so normal conversational speech spans eq_1..eq_4 cleanly.
            val boosted = (rawRms * 5.2f).coerceIn(0f, 1.35f)
            (boosted / (1f + boosted * 0.42f)).coerceIn(0f, 1f)
        } else {
            0f
        }

        // Fast attack (~34 ms), smooth organic release (~145 ms).
        val tauMs = if (target > smoothedLevel) 34.0 else 145.0
        val alpha = (1.0 - exp(-dt / tauMs)).toFloat()
        smoothedLevel += (target - smoothedLevel) * alpha
        if (smoothedLevel < 0.002f && !listening) {
            smoothedLevel = 0f
        }

        // Organic micro-modulation while speaking so steady vowels keep the 4 bars feeling alive.
        val animatedEnergy = if (listening && smoothedLevel > 0.06f) {
            val wave = 0.07f * sin(elapsedMs * 0.017).toFloat() +
                0.045f * sin(elapsedMs * 0.031 + 1.3).toFloat()
            (smoothedLevel + wave * smoothedLevel.coerceIn(0.25f, 1f)).coerceIn(0f, 1f)
        } else {
            smoothedLevel
        }

        val desiredPhase = when {
            !listening || animatedEnergy < 0.065f -> 0
            animatedEnergy < 0.20f -> 1
            animatedEnergy < 0.39f -> 2
            animatedEnergy < 0.62f -> 3
            else -> 4
        }

        // Light anti-flicker hysteresis on downward transitions; instant response on upward spikes.
        val canSwitch = desiredPhase > activePhase ||
            (desiredPhase != activePhase && (elapsedMs - lastPhaseSwitchMs) >= 55.0)
        if (canSwitch) {
            activePhase = desiredPhase
            lastPhaseSwitchMs = elapsedMs
        }

        return activePhase
    }
}
