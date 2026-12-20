package net.ankio.ledger.selfuse.tap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

class TapGestureDetectorTest {
    private val dt = 2L
    private val gravity = 9.80665f

    // ---- synthetic signals (illustrative models, 2 ms sampling like the phone delivers) -------

    /** Gravity in phone axes for a pitch (0 = flat on a table, 90 = upright) and a roll. */
    private fun gravityVector(pitchDeg: Float, rollDeg: Float = 0f): FloatArray {
        val pitch = Math.toRadians(pitchDeg.toDouble())
        val roll = Math.toRadians(rollDeg.toDouble())
        return floatArrayOf(
            (gravity * cos(pitch) * sin(roll)).toFloat(),
            (gravity * sin(pitch)).toFloat(),
            (gravity * cos(pitch) * cos(roll)).toFloat(),
        )
    }

    /** A knock on the back: 6 ms half-sine body followed by a 150 Hz structural ring, along z. */
    private fun knock(t: Long, t0: Long, amp: Float): Float {
        val d = t - t0
        if (d < 0) return 0f
        if (d <= 6L) return amp * sin(PI * d / 6.0).toFloat()
        val e = d - 6
        return (amp * 0.8f * exp(-e / 12.0) * sin(2 * PI * 150 * e / 1000.0)).toFloat()
    }

    /** A light tap on the screen: a 4 ms half-sine blip along z. */
    private fun blip(t: Long, t0: Long, amp: Float): Float {
        val d = t - t0
        return if (d in 0..4L) amp * sin(PI * d / 4.0).toFloat() else 0f
    }

    /** Rests upright with impulses along z at [times], optionally on top of another [base] signal. */
    private fun impulses(times: List<Long>, amp: Float, shape: (Long, Long, Float) -> Float, base: ((Long) -> FloatArray)? = null): (Long) -> FloatArray = { t ->
        val extra = times.sumOf { shape(t, it, amp).toDouble() }.toFloat()
        val b = base?.invoke(t) ?: gravityVector(75f)
        floatArrayOf(b[0], b[1], b[2] + extra)
    }

    private fun knocks(times: List<Long>, amp: Float, base: ((Long) -> FloatArray)? = null) = impulses(times, amp, ::knock, base)

    /** Phone held in the swinging hand: multi-axis acceleration at the stride harmonics. */
    private fun walking(amp: Float, strideHz: Double, seed: Long = 1L): (Long) -> FloatArray {
        val random = Random(seed)
        val w = 2 * PI * strideHz / 1000.0
        return { t ->
            val tw = w * t
            val ax = (amp * sin(tw + 0.4) + 0.25f * amp * sin(2 * tw)).toFloat()
            val ay = (0.6f * amp * sin(2 * tw + 1.1) + 0.15f * amp * sin(3 * tw)).toFloat()
            val az = (0.8f * amp * sin(tw + 2.0) + 0.2f * amp * sin(4 * tw)).toFloat()
            val g = gravityVector(60f + 6f * sin(tw + 0.5).toFloat(), 15f * sin(tw).toFloat())
            floatArrayOf(
                ax + g[0] + random.nextGaussian().toFloat() * 0.02f,
                ay + g[1] + random.nextGaussian().toFloat() * 0.02f,
                az + g[2] + random.nextGaussian().toFloat() * 0.02f,
            )
        }
    }

    private fun smoothstep(u: Double): Double { val c = u.coerceIn(0.0, 1.0); return c * c * (3 - 2 * c) }

    /** Rest flat -> lift -> rotate upright -> held in front of the face with slow hand drift. */
    private fun pickup(lift: Float, rotateMs: Long, drift: Float): (Long) -> FloatArray {
        val frequencies = listOf(1.1, 1.7, 2.6, 3.4, 4.2)
        return { t ->
            var pitch = 0f
            val motion = FloatArray(3)
            if (t >= 1650) frequencies.forEachIndexed { index, hz ->
                for (axis in 0..2) motion[axis] += (drift / 3f) * sin(2 * PI * hz * t / 1000.0 + index * 1.7 + axis * 2.1).toFloat()
            }
            if (t in 1000L until 1600L) motion[2] += lift * sin(2 * PI * (t - 1000) / 600.0).toFloat()
            if (t in 1250L until 1250L + rotateMs) pitch = (75.0 * smoothstep((t - 1250.0) / rotateMs)).toFloat()
            else if (t >= 1250L + rotateMs) pitch = 75f
            val g = gravityVector(pitch)
            floatArrayOf(motion[0] + g[0], motion[1] + g[1], motion[2] + g[2])
        }
    }

    /** Feeds [signal] from 0 to [untilMs]; the detector is armed from [armedFromMs]. */
    private fun feed(detector: TapGestureDetector, untilMs: Long, armedFromMs: Long = 0L, signal: (Long) -> FloatArray): List<Long> {
        val found = mutableListOf<Long>()
        var t = 0L
        while (t <= untilMs) {
            val a = signal(t)
            if (detector.sample(t, a[0], a[1], a[2], armed = t >= armedFromMs)) found.add(t)
            t += dt
        }
        return found
    }

    private fun record(detector: TapGestureDetector): MutableList<String> {
        val kinds = mutableListOf<String>()
        detector.onEvent = { kind, _, _, _, _ -> kinds.add(kind) }
        return kinds
    }

    private fun triple(first: Long, gap1: Long, gap2: Long, amp: Float = 20f, base: ((Long) -> FloatArray)? = null): (Long) -> FloatArray =
        knocks(listOf(first, first + gap1, first + gap1 + gap2), amp, base)

    // ---- real knocks ------------------------------------------------------------------------

    @Test fun threeKnocksAt326And331msTriggerOnce() {
        // The spacing of the one deliberate triple that succeeded in the 2026-12-20 logs.
        val detector = TapGestureDetector()
        val triggered = feed(detector, 3_000L, signal = triple(1_000L, 331L, 326L))
        assertEquals(triggered.toString(), 1, triggered.size)
        assertTrue(triggered[0].toString(), triggered[0] in 1_657L..1_700L)
    }

    @Test fun naturalRhythmUpTo500msTriggers() {
        // 377/348 ms is the rhythm the old 350 ms limit rejected (sequence_restarted in the logs).
        for (gaps in listOf(377L to 348L, 450L to 450L, 150L to 150L, 120L to 480L)) {
            val detector = TapGestureDetector()
            val triggered = feed(detector, 3_500L, signal = triple(1_000L, gaps.first, gaps.second))
            assertEquals("gaps $gaps -> $triggered", 1, triggered.size)
        }
    }

    @Test fun slowRhythmAndTwoKnocksDoNotTrigger() {
        for (gaps in listOf(600L to 600L, 520L to 300L, 300L to 520L)) {
            val detector = TapGestureDetector()
            assertTrue("gaps $gaps", feed(detector, 3_500L, signal = triple(1_000L, gaps.first, gaps.second)).isEmpty())
        }
        val detector = TapGestureDetector()
        assertTrue(feed(detector, 3_500L, signal = knocks(listOf(1_000L, 1_400L), 20f)).isEmpty())
    }

    @Test fun weakKnocksBelowTheThresholdDoNotTrigger() {
        val detector = TapGestureDetector()
        assertTrue(feed(detector, 3_000L, signal = triple(1_000L, 330L, 330L, amp = 3f)).isEmpty())
    }

    // ---- motion that used to trigger ---------------------------------------------------------

    @Test fun walkingWithThePhoneInHandNeverTriggers() {
        for (amp in listOf(2f, 4f, 6f, 8f, 10f)) for (stride in listOf(1.7, 1.9, 2.1)) {
            val detector = TapGestureDetector()
            val kinds = record(detector)
            val triggered = feed(detector, 20_000L, signal = walking(amp, stride))
            assertTrue("amp $amp stride $stride -> $triggered", triggered.isEmpty())
            if (amp == 6f && stride == 1.9) assertFalse(" impulses seen while walking: $kinds", kinds.contains(TapGestureDetector.EVENT_PEAK))
        }
    }

    @Test fun pickingThePhoneUpAndUnlockingNeverTriggers() {
        // The listener arms in the middle of the lift: that was the v4 "unlock triggers it" case.
        for (rotate in listOf(400L, 300L)) for (lift in listOf(3f, 6f, 9f)) for (drift in listOf(0f, 2f, 4f)) for (armed in listOf(1_200L, 1_350L)) {
            val detector = TapGestureDetector()
            val triggered = feed(detector, 6_000L, armedFromMs = armed, signal = pickup(lift, rotate, drift))
            assertTrue("rotate $rotate lift $lift drift $drift armed $armed -> $triggered", triggered.isEmpty())
        }
    }

    @Test fun lightScreenTapsDoNotTrigger() {
        for (amp in listOf(5f, 7f)) {
            val detector = TapGestureDetector()
            val signal = impulses(listOf(1_000L, 1_325L, 1_653L), amp, ::blip)
            assertTrue("amp $amp", feed(detector, 3_000L, signal = signal).isEmpty())
        }
    }

    // ---- stillness gate and arming ------------------------------------------------------------

    @Test fun knocksWhileWalkingAreRefusedByTheStillnessGate() {
        // Three sharp shocks during a walk (bumps, steps): impulses, but the hand is not steady.
        val detector = TapGestureDetector()
        val kinds = record(detector)
        val signal = triple(20_000L, 325L, 328L, amp = 20f, base = walking(5f, 1.9))
        val triggered = feed(detector, 25_000L, signal = signal)
        assertTrue(triggered.toString(), triggered.isEmpty())
        assertTrue(kinds.toString(), kinds.contains(TapGestureDetector.EVENT_MOVING))
        assertFalse(kinds.toString(), kinds.contains(TapGestureDetector.EVENT_PEAK))
    }

    @Test fun knocksDuringTheArmingSecondAreIgnoredAndLaterOnesStillTrigger() {
        val detector = TapGestureDetector()
        val signal = knocks(listOf(500L, 825L, 1_150L, 1_700L, 2_026L, 2_352L), 20f)
        val triggered = feed(detector, 4_000L, armedFromMs = 1_000L, signal = signal)
        // Only the second group (after arming, with 400 ms of stillness before its first knock) counts.
        assertEquals(triggered.toString(), 1, triggered.size)
        assertTrue(triggered[0].toString(), triggered[0] in 2_352L..2_400L)
    }

    @Test fun cooldownIgnoresAKnockWithin1500msOfATrigger() {
        val detector = TapGestureDetector()
        val signal = knocks(listOf(1_000L, 1_331L, 1_657L, 2_682L, 3_013L, 3_339L, 5_000L, 5_331L, 5_657L), 20f)
        val triggered = feed(detector, 7_000L, signal = signal)
        assertEquals(triggered.toString(), 2, triggered.size)
    }

    // ---- sensitivity, robustness, diagnostics ------------------------------------------------

    @Test fun sensitivityMapsToTheImpulsePeak() {
        assertEquals(9.0f, TapGestureDetector.thresholdForSensitivity(0), 0.0001f)
        assertEquals(5.0f, TapGestureDetector.thresholdForSensitivity(50), 0.0001f)
        assertEquals(3.0f, TapGestureDetector.thresholdForSensitivity(100), 0.0001f)
        assertTrue(TapGestureDetector.thresholdForSensitivity(30) > TapGestureDetector.thresholdForSensitivity(70))
        assertEquals(5.0f, TapGestureDetector().threshold, 0.0001f)
        // A 7 m/s² knock is about 4.3 m/s² after the high-pass: below the default, above 3.0.
        assertTrue(feed(TapGestureDetector(sensitivity = 50), 3_000L, signal = triple(1_000L, 330L, 330L, amp = 7f)).isEmpty())
        assertEquals(1, feed(TapGestureDetector(sensitivity = 100), 3_000L, signal = triple(1_000L, 330L, 330L, amp = 7f)).size)
        assertEquals(1, feed(TapGestureDetector(sensitivity = 0), 3_000L, signal = triple(1_000L, 330L, 330L, amp = 20f)).size)
    }

    @Test fun sharpKnocksLikeTheRecordedTripleStillTriggerAtTheDefault() {
        // 2026-12-20 12:17:48: a successful triple whose three knocks peaked at 22.81, 7.69 and
        // 9.87 m/s² raw (one-sample shocks two milliseconds apart), gaps 331 and 326 ms. A sharp
        // 2 ms shock passes the high-pass at ~0.7 of its raw amplitude, so all three clear 5.0.
        val detector = TapGestureDetector()
        // Even millisecond timestamps because the feed steps 2 ms at a time.
        val peaks = listOf(1_000L to 22.81f, 1_332L to 7.69f, 1_658L to 9.87f)
        val signal: (Long) -> FloatArray = { t ->
            val g = gravityVector(75f)
            val hit = peaks.firstOrNull { it.first == t }
            floatArrayOf(g[0], g[1], g[2] + (hit?.second ?: 0f))
        }
        val triggered = feed(detector, 3_000L, signal = signal)
        assertEquals(triggered.toString(), 1, triggered.size)
        assertTrue(triggered[0].toString(), triggered[0] in 1_658L..1_700L)
    }

    @Test fun nonFiniteSamplesAreIgnored() {
        val detector = TapGestureDetector()
        assertFalse(detector.sample(0L, Float.NaN, 0f, gravity))
        assertFalse(detector.sample(dt, 0f, Float.POSITIVE_INFINITY, gravity))
        assertEquals(0, detector.peakCount)
        assertEquals(1, feed(detector, 3_000L, signal = triple(1_000L, 330L, 330L)).size)
    }

    @Test fun resetDropsThePartialSequenceAndTheFiltersRestartCleanly() {
        val detector = TapGestureDetector()
        val kinds = record(detector)
        feed(detector, 1_500L, signal = knocks(listOf(1_000L, 1_331L), 20f))
        assertEquals(2, detector.peakCount)
        detector.reset()
        assertEquals(0, detector.peakCount)
        kinds.clear()
        // After a reset the first sample seeds the filters: constant gravity is not an impulse.
        var t = 1_500L
        while (t <= 4_000L) {
            val a = gravityVector(75f)
            assertFalse(detector.sample(t, a[0], a[1], a[2]))
            t += dt
        }
        assertTrue(kinds.toString(), kinds.isEmpty())
    }

    @Test fun aNonIncreasingTimestampResets() {
        val detector = TapGestureDetector()
        val kinds = record(detector)
        feed(detector, 1_500L, signal = knocks(listOf(1_000L, 1_331L), 20f))
        assertEquals(2, detector.peakCount)
        assertFalse(detector.sample(1_400L, 0f, 0f, gravity))
        assertEquals(0, detector.peakCount)
        kinds.clear()
        // Two further knocks cannot complete the sequence the reset dropped.
        assertTrue(feed(detector, 4_000L, signal = knocks(listOf(2_000L, 2_331L), 20f)).isEmpty())
    }

    @Test fun constantGravityProducesNoEvents() {
        val detector = TapGestureDetector()
        val kinds = record(detector)
        val still = gravityVector(75f)
        var t = 0L
        while (t <= 5_000L) { detector.sample(t, still[0], still[1], still[2]); t += dt }
        assertTrue(kinds.toString(), kinds.isEmpty())
    }

    @Test fun diagnosticsEventsExplainATrigger() {
        val detector = TapGestureDetector()
        val kinds = record(detector)
        feed(detector, 3_000L, signal = triple(1_000L, 330L, 330L))
        assertEquals(listOf("peak", "peak", "peak", "triggered"), kinds)
    }
}
