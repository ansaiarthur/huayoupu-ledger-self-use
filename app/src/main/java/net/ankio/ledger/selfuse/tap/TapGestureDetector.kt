package net.ankio.ledger.selfuse.tap

import kotlin.math.sqrt

/**
 * Pure Kotlin three-tap detector for a raw accelerometer stream.
 *
 * It is deliberately independent from the shake detector and has no Android imports so the
 * algorithm can be unit-tested on the JVM. Feed raw accelerometer readings via [sample];
 * the return value is true on the sample that completes a qualifying three-tap sequence.
 *
 * Signal chain: two cascaded first-order high-pass filters per axis (15 Hz) -> magnitude ->
 * impulse detection (a short burst above [ONSET], peak measured over the next 25 ms) ->
 * three impulses with a peak of at least [threshold], 80–500 ms apart, inside 1 s, each
 * after >= 80 ms of quiet -> 1.5 s cooldown. [sensitivity] (0–100) only maps to the minimum
 * impulse peak: 50 -> 5 m/s², lower is stricter, higher is more sensitive.
 *
 * ### Why impulses and not "acceleration minus gravity" (2026-12-20)
 *
 * The previous detector (v3/v4) counted peaks of |a − slow gravity| above 2.5–3.9 m/s²,
 * which is the same judgement the shake detector makes, only ~5× more sensitive. Real
 * data showed it firing while walking with the phone in hand and when picking the phone
 * up after unlocking: those motions are slow (a few Hz) but several m/s² large, while a
 * knock on the back is a few-millisecond shock. The two overlap in amplitude, so no
 * threshold could separate them. The high-pass front-end removes slow motion by
 * construction (no gravity estimate, so nothing can lag a rotation), and the **stillness
 * gate** refuses a sequence whose first impulse arrives while the hand is not steady.
 *
 * Diagnostics: [onEvent] exposes accepted impulses, impulses refused by the stillness gate,
 * sequence restarts/expiries and the final trigger so the exported report can explain a
 * missed or spurious trigger.
 */
class TapGestureDetector(
    sensitivity: Int = DEFAULT_SENSITIVITY,
    private val minTapGapMs: Long = MIN_TAP_GAP_MS,
    private val maxTapGapMs: Long = MAX_TAP_GAP_MS,
    private val totalWindowMs: Long = TOTAL_WINDOW_MS,
    private val cooldownMs: Long = COOLDOWN_MS,
    private val minQuietMs: Long = MIN_QUIET_MS,
    private val impulseWindowMs: Long = IMPULSE_WINDOW_MS,
    private val stillMs: Long = STILL_MS,
    private val stillLevel: Float = STILL_LEVEL,
    highPassHz: Float = HIGH_PASS_HZ,
) {
    var sensitivity: Int = sensitivity.coerceIn(0, 100)
        set(value) { field = value.coerceIn(0, 100) }

    /** Minimum impulse peak for the current sensitivity; exposed for the settings read-out. */
    val threshold: Float get() = thresholdForSensitivity(sensitivity)

    /** Peak of the most recently accepted impulse (m/s² in the high-passed signal). */
    var lastPeakStrength: Float = 0f
        private set

    /** Sensor time at the end of the most recently accepted impulse. */
    var lastPeakAtMs: Long = -1L
        private set

    /** Sensor time of the most recent completed three-tap sequence. */
    var lastTriggerAtMs: Long = -1L
        private set

    /** Impulses currently accumulated in the candidate sequence (0, 1 or 2 outside a trigger). */
    val peakCount: Int get() = count

    /**
     * Optional diagnostics hook, called on every state change that explains a missed or
     * spurious trigger. Never used for control flow.
     *
     * [kind] is one of [EVENT_PEAK], [EVENT_MOVING], [EVENT_RESTART], [EVENT_EXPIRED] and
     * [EVENT_TRIGGER]; [gapMs] is -1 when there is no previous impulse; [count] is the
     * sequence length after the event.
     */
    var onEvent: ((kind: String, atMs: Long, strength: Float, gapMs: Long, count: Int) -> Unit)? = null

    // High-pass state per axis: previous raw input, stage outputs, previous stage-1 output.
    private val raw = FloatArray(3)
    private val stage1 = FloatArray(3)
    private val stage1Previous = FloatArray(3)
    private val stage2 = FloatArray(3)
    private val impulse = FloatArray(3)
    private val sample = FloatArray(3)
    /** Slow gravity estimate, used by the stillness gate only (its lag is irrelevant there). */
    private val slowGravity = FloatArray(3)
    private val highPassRcMs = 1_000f / (2f * Math.PI.toFloat() * highPassHz)
    private var ready = false
    private var previousAtMs = -1L

    private var count = 0
    private var firstTapAtMs = -1L
    private var previousTapAtMs = -1L
    /** Sensor time of the last sample at or above [ONSET]; a new impulse needs quiet after it. */
    private var lastActiveAtMs = -1L
    private var inImpulse = false
    private var impulseStartAtMs = 0L
    private var impulsePeak = 0f
    /** Start of the current low-motion period, -1 while the low-band motion is above [stillLevel]. */
    private var stillSinceMs = -1L

    /**
     * Process one accelerometer sample. [timeMs] is the sensor timestamp in milliseconds;
     * [ax], [ay], [az] are the raw values including gravity (m/s²). With [armed] false the
     * filters keep running but nothing can be detected (the settling time after the
     * listener starts).
     */
    fun sample(timeMs: Long, ax: Float, ay: Float, az: Float, armed: Boolean = true): Boolean {
        if (!ax.isFinite() || !ay.isFinite() || !az.isFinite()) return false
        if (previousAtMs >= 0 && timeMs <= previousAtMs) {
            reset()
            return false
        }
        val deltaMs = if (previousAtMs < 0) 0f else (timeMs - previousAtMs).coerceIn(0L, 100L).toFloat()
        previousAtMs = timeMs
        sample[0] = ax; sample[1] = ay; sample[2] = az
        if (!ready) {
            // Start from the first sample: a constant gravity produces no start-up transient
            // (stage 2's previous input is zero because stage 1 starts at zero).
            for (axis in 0..2) {
                raw[axis] = sample[axis]
                stage1[axis] = 0f
                stage1Previous[axis] = 0f
                stage2[axis] = 0f
                slowGravity[axis] = sample[axis]
            }
            ready = true
            return false
        }
        val alpha = highPassRcMs / (highPassRcMs + deltaMs)
        var squared = 0f
        var lowSquared = 0f
        val slowAlpha = deltaMs / (deltaMs + SLOW_TAU_MS)
        for (axis in 0..2) {
            val value = sample[axis]
            val first = alpha * (stage1[axis] + value - raw[axis])
            raw[axis] = value
            val second = alpha * (stage2[axis] + first - stage1Previous[axis])
            stage1Previous[axis] = first
            stage1[axis] = first
            stage2[axis] = second
            impulse[axis] = second
            squared += second * second
            slowGravity[axis] += (value - slowGravity[axis]) * slowAlpha
            val low = value - slowGravity[axis]
            lowSquared += low * low
        }
        val magnitude = sqrt(squared)
        // Stillness is judged on the samples before the current one: the impulse itself makes
        // the low band jump and must not disqualify the sequence it is starting.
        val wasStill = stillSinceMs >= 0 && timeMs - stillSinceMs >= stillMs
        stillSinceMs = when {
            sqrt(lowSquared) < stillLevel -> if (stillSinceMs < 0) timeMs else stillSinceMs
            else -> -1L
        }
        if (!armed) return false
        if (lastTriggerAtMs >= 0 && timeMs - lastTriggerAtMs < cooldownMs) return false

        var triggered = false
        if (!inImpulse) {
            val quietMs = if (lastActiveAtMs < 0) Long.MAX_VALUE else timeMs - lastActiveAtMs
            if (magnitude >= ONSET && quietMs >= minQuietMs) {
                if (count == 0 && !wasStill) {
                    // A sharp shock while the hand is moving (a bump while walking) is not a knock.
                    lastActiveAtMs = timeMs
                    onEvent?.invoke(EVENT_MOVING, timeMs, magnitude, -1L, 0)
                } else {
                    inImpulse = true
                    impulseStartAtMs = timeMs
                    impulsePeak = magnitude
                }
            } else if (magnitude >= ONSET) {
                lastActiveAtMs = timeMs
            }
        } else {
            if (magnitude > impulsePeak) impulsePeak = magnitude
            if (timeMs - impulseStartAtMs >= impulseWindowMs) {
                inImpulse = false
                lastActiveAtMs = timeMs
                if (impulsePeak >= threshold) {
                    lastPeakStrength = impulsePeak
                    lastPeakAtMs = timeMs
                    if (count == 0 || previousTapAtMs < 0) {
                        count = 1
                        firstTapAtMs = timeMs
                        previousTapAtMs = timeMs
                        onEvent?.invoke(EVENT_PEAK, timeMs, impulsePeak, -1L, count)
                    } else {
                        val gap = timeMs - previousTapAtMs
                        if (gap in minTapGapMs..maxTapGapMs && timeMs - firstTapAtMs <= totalWindowMs) {
                            count += 1
                            previousTapAtMs = timeMs
                            onEvent?.invoke(EVENT_PEAK, timeMs, impulsePeak, gap, count)
                            if (count >= 3) {
                                lastTriggerAtMs = timeMs
                                clearSequence()
                                onEvent?.invoke(EVENT_TRIGGER, timeMs, impulsePeak, gap, 3)
                                triggered = true
                            }
                        } else {
                            // Gap outside the allowed range starts a new candidate at this impulse.
                            onEvent?.invoke(EVENT_RESTART, timeMs, impulsePeak, gap, 1)
                            count = 1
                            firstTapAtMs = timeMs
                            previousTapAtMs = timeMs
                        }
                    }
                }
            }
        }

        if (count > 0 && timeMs - firstTapAtMs > totalWindowMs) {
            clearSequence()
            onEvent?.invoke(EVENT_EXPIRED, timeMs, magnitude, -1L, 0)
        }
        return triggered
    }

    /** Drops all state including the filters; the next sample re-initialises them (keeps the cooldown). */
    fun reset() {
        clearSequence()
        ready = false
        previousAtMs = -1L
        lastActiveAtMs = -1L
        inImpulse = false
        impulsePeak = 0f
        stillSinceMs = -1L
    }

    private fun clearSequence() {
        count = 0
        firstTapAtMs = -1L
        previousTapAtMs = -1L
    }

    companion object {
        const val DEFAULT_SENSITIVITY = 50
        /** Legal spacing between consecutive knocks. 500 ms covers a relaxed natural rhythm. */
        const val MIN_TAP_GAP_MS = 80L
        const val MAX_TAP_GAP_MS = 500L
        /** All three knocks must start inside this window. */
        const val TOTAL_WINDOW_MS = 1_000L
        const val COOLDOWN_MS = 1_500L
        /** Quiet time required after the last above-onset sample before a new impulse counts. */
        const val MIN_QUIET_MS = 80L
        /** The peak of an impulse is the largest magnitude in this window after its onset. */
        const val IMPULSE_WINDOW_MS = 25L
        /** The hand must have been this steady before the first knock of a sequence. */
        const val STILL_MS = 400L
        /** Low-band |a - slow gravity| below this counts as steady. */
        const val STILL_LEVEL = 1.5f
        /** Cut-off of each of the two high-pass stages. */
        const val HIGH_PASS_HZ = 15f
        /** Magnitude at which an impulse starts. */
        const val ONSET = 4.0f
        private const val SLOW_TAU_MS = 300f

        // Diagnostic event kinds (stable strings; exported in the tapEvents ring of the report).
        const val EVENT_PEAK = "peak"
        const val EVENT_MOVING = "moving_ignored"
        const val EVENT_RESTART = "sequence_restarted"
        const val EVENT_EXPIRED = "sequence_expired"
        const val EVENT_TRIGGER = "triggered"

        /**
         * Sensitivity 0–100 to the minimum impulse peak, piecewise linear:
         * 0 -> 9.0, 50 -> 5.0, 100 -> 3.0 m/s² in the high-passed signal (roughly 0.6–0.7
         * of the raw knock amplitude). The one deliberate triple in the 2026-12-20 logs had
         * knocks of about 7.7, 9.9 and 22.8 m/s² raw, so the weakest of the three peaks at
         * ~4.7–5.4 after the high-pass: the default 5.0 keeps that triple recognisable.
         * Light screen taps measured 4–7 m/s² raw in the same logs, i.e. 2.5–4.9 here.
         */
        fun thresholdForSensitivity(sensitivity: Int): Float {
            val value = sensitivity.coerceIn(0, 100).toFloat()
            return if (value <= 50f) 9.0f + (5.0f - 9.0f) * (value / 50f)
            else 5.0f + (3.0f - 5.0f) * ((value - 50f) / 50f)
        }
    }
}
