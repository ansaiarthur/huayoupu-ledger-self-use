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
 * [sensitivity] (0–100) only maps to the base peak threshold: 50 -> 2.5 m/s², lower is
 * stricter, higher is more sensitive. A slow noise-floor estimate raises the threshold in
 * noisy environments (noise * [NOISE_FACTOR]).
 *
 * ### 2026-12-19 evening fix (why the old detector was flaky)
 *
 * The gravity low-pass used to absorb the tap spike itself: a hard knock pulled the gravity
 * estimate by ~1 m/s² for the next ~100 ms, so the measured "linear acceleration" stayed
 * above the then-0.8 m/s² threshold long after the tap. With the old `gap < 70 -> reset` rule
 * that rebound repeatedly restarted the candidate sequence. Soft taps were flaky and
 * *harder* taps were worse (bigger rebound); a leftover candidate could also be completed by
 * one later tap, looking like "one tap triggered".
 *
 * Two changes fix that:
 *  1. **Slew-limited gravity** ([GRAVITY_MAX_STEP]): a single sample may move the gravity
 *     estimate by at most 1.5 m/s², so a sharp tap cannot contaminate it. Slow tilt and
 *     orientation changes are still tracked (their per-sample deviation is far below that).
 *  2. **Quiet gate** ([MIN_QUIET_MS]): a new peak candidate is accepted only when at least
 *     80 ms have passed since the last above-threshold sample. That rejects ringing /
 *     rebound excursions (they would otherwise be counted as extra taps), instead of the old
 *     "too soon resets the whole sequence" behaviour.
 *
 * ### 2026-12-19 late-evening: raise the bar after v3 false triggers
 *
 * The v3 diagnostics showed `pick the phone up from a table` producing peak strengths of only
 * 0.83–1.36 m/s² (22 / 29 triggers within ~20 minutes, `triggerCount`). The 0.8 m/s² default
 * was far inside normal handling noise. Sensitivity 50 is now 2.5 m/s² and the quiet gate 80
 * ms. Replaying the recorded peak rings: at 2.5 every observed false sequence disappears,
 * while a firm tap (pulse amplitude >= 4 m/s²) still completes a triple.
 *
 * Diagnostics: [onEvent] exposes peaks, ignored excursions, sequence restarts/expiries and
 * the final trigger so the exported report can explain a missed or spurious trigger.
 */
class TapGestureDetector(
    sensitivity: Int = DEFAULT_SENSITIVITY,
    private val minPeakGapMs: Long = MIN_PEAK_GAP_MS,
    private val maxPeakGapMs: Long = MAX_PEAK_GAP_MS,
    private val totalWindowMs: Long = TOTAL_WINDOW_MS,
    private val debounceMs: Long = PEAK_DEBOUNCE_MS,
    private val cooldownMs: Long = COOLDOWN_MS,
    private val minQuietMs: Long = MIN_QUIET_MS,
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

    /** Peaks currently accumulated in the candidate sequence (0, 1 or 2 outside a trigger). */
    val peakCount: Int get() = count

    /**
     * Optional diagnostics hook, called on every state change that explains a missed or
     * spurious trigger. Never used for control flow.
     *
     * [kind] is one of [EVENT_PEAK], [EVENT_IGNORED], [EVENT_RESTART], [EVENT_EXPIRED] and
     * [EVENT_TRIGGER]; [gapMs] is -1 when there is no previous peak; [count] is the sequence
     * length after the event.
     */
    var onEvent: ((kind: String, atMs: Long, strength: Float, gapMs: Long, count: Int) -> Unit)? = null

    private var gravityX = 0f
    private var gravityY = 0f
    private var gravityZ = 0f
    private var gravityReady = false
    private var previousSampleAtMs = -1L
    private var noiseFloor = 0f
    private var count = 0
    private var firstPeakAtMs = -1L
    private var previousPeakAtMs = -1L

    /** Sensor time of the last sample whose strength was at/above the effective threshold. */
    private var lastActiveAtMs = -1L
    /** True while the current above-threshold excursion has already been reported as ignored. */
    private var excursion = false

    /** Quiet gate: at least this long must pass after the last active sample to accept a peak. */
    private val quietGateMs = maxOf(minQuietMs, debounceMs)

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
        // Slew limit: a tap spike may move the gravity estimate by at most GRAVITY_MAX_STEP
        // per sample. Without this the filter absorbed the spike and produced a rebound.
        gravityX += (ax - gravityX).coerceIn(-GRAVITY_MAX_STEP, GRAVITY_MAX_STEP) * alpha
        gravityY += (ay - gravityY).coerceIn(-GRAVITY_MAX_STEP, GRAVITY_MAX_STEP) * alpha
        gravityZ += (az - gravityZ).coerceIn(-GRAVITY_MAX_STEP, GRAVITY_MAX_STEP) * alpha
        val lx = ax - gravityX
        val ly = ay - gravityY
        val lz = az - gravityZ
        val strength = sqrt(lx * lx + ly * ly + lz * lz)

        val base = thresholdForSensitivity(sensitivity)
        if (lastTriggerAtMs >= 0 && timeMs - lastTriggerAtMs < cooldownMs) {
            // During cooldown all samples are ignored, but keep tracking activity so a ringing
            // or shaking period during cooldown cannot immediately count as a fresh tap.
            if (strength >= base) lastActiveAtMs = timeMs
            return false
        }

        if (strength < base) noiseFloor += (strength - noiseFloor) * 0.02f
        val effectiveThreshold = max(base, noiseFloor * NOISE_FACTOR)

        if (strength >= effectiveThreshold) {
            val quietMs = if (lastActiveAtMs < 0) Long.MAX_VALUE else timeMs - lastActiveAtMs
            if (quietMs >= quietGateMs) {
                lastPeakStrength = strength
                lastPeakAtMs = timeMs
                if (count == 0 || previousPeakAtMs < 0) {
                    count = 1
                    firstPeakAtMs = timeMs
                    previousPeakAtMs = timeMs
                    onEvent?.invoke(EVENT_PEAK, timeMs, strength, -1L, count)
                } else {
                    val gap = timeMs - previousPeakAtMs
                    if (gap in minPeakGapMs..maxPeakGapMs && timeMs - firstPeakAtMs <= totalWindowMs) {
                        count += 1
                        previousPeakAtMs = timeMs
                        onEvent?.invoke(EVENT_PEAK, timeMs, strength, gap, count)
                        if (count >= 3) {
                            lastTriggerAtMs = timeMs
                            clearSequence()
                            onEvent?.invoke(EVENT_TRIGGER, timeMs, strength, gap, 3)
                            lastActiveAtMs = timeMs
                            return true
                        }
                    } else {
                        // Gap outside the allowed range starts a new candidate at this peak.
                        onEvent?.invoke(EVENT_RESTART, timeMs, strength, gap, 1)
                        count = 1
                        firstPeakAtMs = timeMs
                        previousPeakAtMs = timeMs
                    }
                }
                excursion = false
            } else if (!excursion) {
                // Too soon after a previous above-threshold sample: ringing/rebound, ignore it.
                excursion = true
                onEvent?.invoke(EVENT_IGNORED, timeMs, strength, quietMs, count)
            }
            lastActiveAtMs = timeMs
        } else {
            excursion = false
        }

        if (count > 0 && timeMs - firstPeakAtMs > totalWindowMs) {
            clearSequence()
            onEvent?.invoke(EVENT_EXPIRED, timeMs, strength, -1L, 0)
        }
        return false
    }

    /** Drop an in-progress candidate sequence and the gravity estimate (keeps cooldown). */
    fun reset() {
        clearSequence()
        noiseFloor = 0f
        gravityReady = false
        previousSampleAtMs = -1L
        lastActiveAtMs = -1L
        excursion = false
    }

    private fun clearSequence() {
        count = 0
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
        /** Largest per-sample change the gravity estimate may take; keeps tap spikes out. */
        const val GRAVITY_MAX_STEP = 1.5f
        /** Minimum quiet time after the last above-threshold sample before a new peak counts. */
        const val MIN_QUIET_MS = 80L
        private const val GRAVITY_TAU_MS = 250f
        private const val NOISE_FACTOR = 2.5f

        // Diagnostic event kinds (stable strings; exported in the tapEvents ring of the report).
        const val EVENT_PEAK = "peak"
        const val EVENT_IGNORED = "excursion_ignored"
        const val EVENT_RESTART = "sequence_restarted"
        const val EVENT_EXPIRED = "sequence_expired"
        const val EVENT_TRIGGER = "triggered"

        /**
         * Sensitivity 0–100 to base threshold.
         *
         * 2026-12-19 first feedback lowered the original 1.5 to 50 -> 0.8 m/s², but the v3
         * diagnostics showed table pick-up / handling noise at 0.83–1.36 m/s² triggering
         * constantly. The range is raised again, with a firm tap still comfortably above it:
         * 0 -> 6.0, 50 -> 2.5, 100 -> 1.0 m/s².
         */
        fun thresholdForSensitivity(sensitivity: Int): Float {
            val value = sensitivity.coerceIn(0, 100).toFloat()
            return if (value <= 50f) 6.0f + (2.5f - 6.0f) * (value / 50f)
            else 2.5f + (1.0f - 2.5f) * ((value - 50f) / 50f)
        }
    }
}
