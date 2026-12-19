package net.ankio.ledger.selfuse.tap

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pure Kotlin three-tap detector for a 200 Hz accelerometer stream.
 *
 * It is deliberately independent from the shake detector and has no Android imports so the
 * algorithm can be unit-tested on the JVM. Feed raw accelerometer readings via [sample];
 * the return value is true on the sample that completes a qualifying three-tap sequence.
 *
 * Signal chain: first-order low-pass gravity estimate -> linear acceleration magnitude ->
 * threshold peak detection -> 70–350 ms peak spacing inside a 700 ms window -> 1.5 s cooldown.
 * [sensitivity] (0–100) only maps to the base peak threshold: 50 -> 0.8 m/s², lower is
 * stricter, higher is more sensitive. A slow noise-floor estimate raises the threshold in
 * noisy environments (noise * [NOISE_FACTOR]).
 */
class TapGestureDetector(
    sensitivity: Int = DEFAULT_SENSITIVITY,
    private val minPeakGapMs: Long = MIN_PEAK_GAP_MS,
    private val maxPeakGapMs: Long = MAX_PEAK_GAP_MS,
    private val totalWindowMs: Long = TOTAL_WINDOW_MS,
    private val debounceMs: Long = PEAK_DEBOUNCE_MS,
    private val cooldownMs: Long = COOLDOWN_MS,
) {
    var sensitivity: Int = sensitivity.coerceIn(0, 100)
        set(value) { field = value.coerceIn(0, 100) }

    /** Base amplitude threshold for the current sensitivity; exposed for the settings read-out. */
    val threshold: Float get() = thresholdForSensitivity(sensitivity)

    /** Strength of the most recently accepted candidate peak (m/s² after gravity removal). */
    var lastPeakStrength: Float = 0f
        private set

    /** Sensor time of the most recently accepted candidate peak. */
    var lastPeakAtMs: Long = -1L
        private set

    /** Sensor time of the most recent completed three-tap sequence. */
    var lastTriggerAtMs: Long = -1L
        private set

    private var gravityX = 0f
    private var gravityY = 0f
    private var gravityZ = 0f
    private var gravityReady = false
    private var previousSampleAtMs = -1L
    private var noiseFloor = 0f
    private var peakCount = 0
    private var firstPeakAtMs = -1L
    private var previousPeakAtMs = -1L

    /**
     * Process one accelerometer sample. [timeMs] is the sensor timestamp in milliseconds;
     * [ax], [ay], [az] are the raw values including gravity (m/s²).
     */
    fun sample(timeMs: Long, ax: Float, ay: Float, az: Float): Boolean {
        if (!ax.isFinite() || !ay.isFinite() || !az.isFinite()) return false
        if (previousSampleAtMs >= 0 && timeMs <= previousSampleAtMs) {
            reset()
            return false
        }
        val deltaMs = if (previousSampleAtMs < 0) 0L else (timeMs - previousSampleAtMs).coerceAtMost(1_000L)
        previousSampleAtMs = timeMs
        if (!gravityReady) {
            gravityX = ax; gravityY = ay; gravityZ = az
            gravityReady = true
            return false
        }
        // First-order low-pass estimate of gravity. Alpha follows the sampling interval.
        val alpha = (deltaMs.toFloat() / (deltaMs + GRAVITY_TAU_MS)).coerceIn(0.001f, 0.5f)
        gravityX += (ax - gravityX) * alpha
        gravityY += (ay - gravityY) * alpha
        gravityZ += (az - gravityZ) * alpha
        val lx = ax - gravityX
        val ly = ay - gravityY
        val lz = az - gravityZ
        val strength = sqrt(lx * lx + ly * ly + lz * lz)

        if (lastTriggerAtMs >= 0 && timeMs - lastTriggerAtMs < cooldownMs) return false

        val base = thresholdForSensitivity(sensitivity)
        if (strength < base) noiseFloor += (strength - noiseFloor) * 0.02f
        val effectiveThreshold = max(base, noiseFloor * NOISE_FACTOR)

        if (strength >= effectiveThreshold) {
            if (previousPeakAtMs < 0 || timeMs - previousPeakAtMs >= debounceMs) {
                lastPeakStrength = strength
                lastPeakAtMs = timeMs
                if (peakCount == 0) {
                    peakCount = 1
                    firstPeakAtMs = timeMs
                    previousPeakAtMs = timeMs
                } else {
                    val gap = timeMs - previousPeakAtMs
                    if (gap in minPeakGapMs..maxPeakGapMs && timeMs - firstPeakAtMs <= totalWindowMs) {
                        peakCount += 1
                        previousPeakAtMs = timeMs
                        if (peakCount >= 3) {
                            lastTriggerAtMs = timeMs
                            clearSequence()
                            return true
                        }
                    } else {
                        // A gap outside the allowed range starts a new candidate sequence.
                        peakCount = 1
                        firstPeakAtMs = timeMs
                        previousPeakAtMs = timeMs
                    }
                }
            }
        } else if (peakCount > 0 && timeMs - firstPeakAtMs > totalWindowMs) {
            clearSequence()
        }
        return false
    }

    /** Drop an in-progress candidate sequence and the gravity estimate (keeps cooldown). */
    fun reset() {
        clearSequence()
        noiseFloor = 0f
        gravityReady = false
        previousSampleAtMs = -1L
    }

    private fun clearSequence() {
        peakCount = 0
        firstPeakAtMs = -1L
        previousPeakAtMs = -1L
    }

    companion object {
        const val DEFAULT_SENSITIVITY = 50
        const val MIN_PEAK_GAP_MS = 70L
        const val MAX_PEAK_GAP_MS = 350L
        const val TOTAL_WINDOW_MS = 700L
        const val PEAK_DEBOUNCE_MS = 40L
        const val COOLDOWN_MS = 1_500L
        private const val GRAVITY_TAU_MS = 250f
        private const val NOISE_FACTOR = 2.5f

        /**
         * Sensitivity 0–100 to base threshold. The 2026-12-19 device feedback lowered the
         * range after the original 1.5 m/s² proved too strict for soft back taps:
         * 0 -> 3.0, 50 -> 0.8, 100 -> 0.3 m/s².
         */
        fun thresholdForSensitivity(sensitivity: Int): Float {
            val value = sensitivity.coerceIn(0, 100).toFloat()
            return if (value <= 50f) 3.0f + (0.8f - 3.0f) * (value / 50f)
            else 0.8f + (0.3f - 0.8f) * ((value - 50f) / 50f)
        }
    }
}
