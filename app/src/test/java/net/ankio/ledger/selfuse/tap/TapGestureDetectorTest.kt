package net.ankio.ledger.selfuse.tap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TapGestureDetectorTest {
    /** Feed 200 Hz samples; a peak replaces z=9.8 with 30.0 for exactly one sample. */
    private fun feed(detector: TapGestureDetector, peaks: List<Long>, until: Long): List<Long> {
        val found = mutableListOf<Long>()
        var t = 0L
        val peakSet = peaks.toSet()
        while (t <= until) {
            val z = if (t in peakSet) 30f else 9.8f
            if (detector.sample(t, 0f, 0f, z)) found.add(t)
            t += 5L
        }
        return found
    }

    @Test fun threeSeparatedPeaksInWindowTriggerOnce() {
        val detector = TapGestureDetector()
        assertEquals(listOf(700L), feed(detector, listOf(500L, 600L, 700L), 1_500L))
    }

    @Test fun constantGravityDoesNotTrigger() {
        val detector = TapGestureDetector()
        assertTrue(feed(detector, emptyList(), 5_000L).isEmpty())
    }

    @Test fun tooShortGapIsNotACount() {
        val detector = TapGestureDetector()
        assertTrue(feed(detector, listOf(500L, 550L, 650L), 1_500L).isEmpty())
    }

    @Test fun tooLongGapStartsANewSequence() {
        val detector = TapGestureDetector()
        assertTrue(feed(detector, listOf(500L, 900L, 1_000L), 1_500L).isEmpty())
    }

    @Test fun fullWindowAt700msStillTriggers() {
        val detector = TapGestureDetector()
        assertEquals(listOf(1_200L), feed(detector, listOf(500L, 850L, 1_200L), 1_500L))
    }

    @Test fun cooldownPreventsASecondSequenceWithin1500ms() {
        val detector = TapGestureDetector()
        val triggered = feed(detector, listOf(500L, 600L, 700L, 800L, 900L, 1_000L, 2_210L, 2_310L, 2_410L), 3_000L)
        assertEquals(listOf(700L, 2_410L), triggered)
    }

    @Test fun weakPeaksBelowThresholdAreIgnored() {
        val detector = TapGestureDetector()
        var t = 0L
        var triggered = false
        while (t <= 1_500L) {
            val z = if (t in setOf(500L, 600L, 700L)) 10.5f else 9.8f
            triggered = triggered || detector.sample(t, 0f, 0f, z)
            t += 5L
        }
        assertFalse(triggered)
    }

    @Test fun sensitivityMapsToThreshold() {
        assertEquals(2.5f, TapGestureDetector.thresholdForSensitivity(50), 0.0001f)
        assertEquals(6.0f, TapGestureDetector.thresholdForSensitivity(0), 0.0001f)
        assertTrue(TapGestureDetector.thresholdForSensitivity(100) < TapGestureDetector.thresholdForSensitivity(50))
        assertTrue(TapGestureDetector.thresholdForSensitivity(0) > TapGestureDetector.thresholdForSensitivity(50))
    }

    @Test fun higherSensitivityDetectsSmallerPeak() {
        fun run(sensitivity: Int): Boolean {
            val detector = TapGestureDetector(sensitivity = sensitivity)
            var t = 0L
            var hit = false
            while (t <= 1_500L) {
                // +2.2 m/s² linear peak: below the default 2.5 threshold, above 1.0 at sens 100.
                val z = if (t in setOf(500L, 600L, 700L)) 12.0f else 9.8f
                hit = hit || detector.sample(t, 0f, 0f, z)
                t += 5L
            }
            return hit
        }
        assertFalse(run(50))
        assertTrue(run(100))
    }

    @Test fun resetDropsPartialSequence() {
        val detector = TapGestureDetector()
        var t = 0L
        while (t < 800L) { detector.sample(t, 0f, 0f, if (t == 500L || t == 600L) 30f else 9.8f); t += 5L }
        detector.reset()
        var hit = false
        while (t <= 1_200L) { hit = hit || detector.sample(t, 0f, 0f, if (t == 900L || t == 1_000L) 30f else 9.8f); t += 5L }
        assertFalse(hit)
    }

    @Test fun nonFiniteSamplesAreIgnored() {
        val detector = TapGestureDetector()
        assertFalse(detector.sample(0L, Float.NaN, 0f, 9.8f))
        assertFalse(detector.sample(5L, 0f, Float.POSITIVE_INFINITY, 9.8f))
        assertEquals(2.5f, TapGestureDetector.thresholdForSensitivity(50), 0.0001f)
        assertTrue(abs(TapGestureDetector.thresholdForSensitivity(100) - 1.0f) < 0.0001f)
    }

    // ---- 2026-12-19 evening: rebound / damped-ring regressions -----------------------------

    /** Feed raw z samples (gravity 9.8 included) produced by [zAt]; returns trigger times. */
    private fun feedSignal(detector: TapGestureDetector, until: Long, zAt: (Long) -> Float): List<Long> {
        val found = mutableListOf<Long>()
        var t = 0L
        while (t <= until) {
            if (detector.sample(t, 0f, 0f, zAt(t))) found.add(t)
            t += 5L
        }
        return found
    }

    /** A tap as a half-sine pulse plus a decaying oscillation (the phone ringing in the hand). */
    private fun tapWithRing(t0: Long, amp: Float, ringHz: Double = 8.0, ringTauMs: Double = 60.0, pulseMs: Double = 15.0): (Long) -> Float {
        return { t ->
            val d = t - t0
            if (d < 0) 9.8f
            else if (d <= pulseMs) 9.8f + (amp * kotlin.math.sin(Math.PI * d / pulseMs)).toFloat()
            else {
                val decay = kotlin.math.exp(-(d - pulseMs) / ringTauMs)
                val ring = amp * 0.45 * decay * kotlin.math.sin(2.0 * Math.PI * ringHz * (d - pulseMs) / 1000.0)
                9.8f + ring.toFloat()
            }
        }
    }

    private fun taps(times: List<Long>, amp: Float, ringHz: Double = 8.0, ringTauMs: Double = 60.0): (Long) -> Float {
        return { t -> times.sumOf { tapWithRing(it, amp, ringHz, ringTauMs)(t).toDouble() }.toFloat() - (times.size - 1) * 9.8f }
    }

    @Test fun aSingleTapWithDecayingReboundNeverTriggers() {
        for (ringTau in listOf(30.0, 60.0, 120.0, 200.0)) {
            for (ringHz in listOf(5.0, 8.0, 12.0, 20.0)) {
                val detector = TapGestureDetector()
                val triggered = feedSignal(detector, 1_500L, tapWithRing(500L, 60f, ringHz, ringTau))
                assertTrue("single tap ringHz=$ringHz ringTau=$ringTau -> $triggered", triggered.isEmpty())
            }
        }
    }

    @Test fun hardTapReboundDoesNotResetTheSecondAndThirdTap() {
        // A strong tap used to pull the gravity estimate up, leaving a ~1 m/s² rebound above
        // the threshold for ~100 ms; the old gap<70 reset then ate the next two taps.
        for (spacing in listOf(100L, 150L, 200L, 250L, 330L)) {
            val detector = TapGestureDetector()
            val triggered = feedSignal(detector, 1_500L, taps(listOf(500L, 500L + spacing, 500L + 2 * spacing), 40f, ringTauMs = 0.1))
            // The half-sine pulse reaches its first sample above threshold 5 ms after its start.
            assertEquals("spacing=$spacing", listOf(505L + 2 * spacing), triggered)
        }
    }

    @Test fun cleanTripleTapAt100to330msSpacingTriggers() {
        // A one-sample spike is the cleanest possible tap. Every legal spacing must trigger.
        for (spacing in listOf(80L, 100L, 120L, 150L, 200L, 250L, 300L, 330L, 350L)) {
            val detector = TapGestureDetector()
            val peaks = listOf(500L, 500L + spacing, 500L + 2 * spacing)
            val triggered = feed(detector, peaks, 1_500L)
            assertEquals("spacing=$spacing", listOf(peaks.last()), triggered)
        }
    }

    @Test fun sustainedHighAccelerationCountsAsOnePeakOnly() {
        // Holding / pressing the phone hard (above threshold for 300 ms) is not three taps.
        val detector = TapGestureDetector()
        val triggered = feedSignal(detector, 1_200L) { t -> if (t in 500L..800L) 25f else 9.8f }
        assertTrue("sustained press triggered: $triggered", triggered.isEmpty())
    }

    @Test fun ringingAfterATapDoesNotCreatePhantomTaps() {
        // The tail of tap 1 stays above threshold for a while. It must be ignored rather than
        // counting as tap 2; the real tap 2 and tap 3 still complete the sequence.
        val detector = TapGestureDetector()
        val signal = taps(listOf(500L, 750L, 1_000L), 60f, ringHz = 8.0, ringTauMs = 40.0)
        val triggered = feedSignal(detector, 1_600L, signal)
        assertEquals(listOf(1_005L), triggered)
    }

    @Test fun twoTapsDoNotTrigger() {
        for (spacing in listOf(100L, 150L, 250L, 330L)) {
            val detector = TapGestureDetector()
            val triggered = feedSignal(detector, 1_200L, taps(listOf(500L, 500L + spacing), 40f, ringTauMs = 40.0))
            assertTrue("two taps spacing=$spacing -> $triggered", triggered.isEmpty())
        }
    }

    @Test fun partialCandidateIsDroppedAfterWindowBeforeALaterTap() {
        // Two taps, a long pause, then one more tap must not "complete" the old sequence.
        val detector = TapGestureDetector()
        val signal = taps(listOf(500L, 600L, 2_000L), 40f, ringTauMs = 40.0)
        assertTrue(feedSignal(detector, 2_600L, signal).isEmpty())
    }

    @Test fun diagnosticsEventsExplainATrigger() {
        val events = mutableListOf<String>()
        val detector = TapGestureDetector()
        detector.onEvent = { kind, _, _, _, count -> events.add("$kind:$count") }
        feedSignal(detector, 1_500L, taps(listOf(500L, 600L, 700L), 40f, ringTauMs = 0.1))
        assertTrue(events.toString(), events.contains("peak:1"))
        assertTrue(events.toString(), events.contains("peak:2"))
        assertTrue(events.toString(), events.contains("triggered:3"))
    }

    // ---- 2026-12-19 late evening: v3 false-trigger data (threshold raised to 2.5) -----------

    /** Single-sample z spike that yields roughly [strength] m/s² of linear acceleration. */
    private fun spike(strength: Float) = 9.8f + strength

    @Test fun pickupFromTablePeakSequencesDoNotTrigger() {
        // Peak rings copied from the two v3 diagnostics (花有谱识别诊断-2026-12-19-1/-2.json).
        // Picking the phone up from a table produced these at 0.83–1.36 m/s² (one at 5.76).
        val sequences = listOf(
            listOf(500L to 5.76f, 778L to 1.17f, 1061L to 0.91f),
            listOf(500L to 0.94f, 603L to 0.83f, 675L to 1.06f),
            listOf(500L to 1.82f, 650L to 1.13f, 845L to 1.27f),
            listOf(500L to 1.28f, 700L to 1.44f, 975L to 0.99f),
        )
        for (seq in sequences) {
            val detector = TapGestureDetector()
            val triggered = feedSignal(detector, 1_600L) { t ->
                val hit = seq.firstOrNull { it.first == t }
                if (hit != null) spike(hit.second) else 9.8f
            }
            assertTrue("pickup sequence $seq triggered at $triggered", triggered.isEmpty())
        }
    }

    @Test fun firmTripleTapStillTriggersAtTheRaisedThreshold() {
        // A firm tap gives a pulse amplitude around 4–5 m/s² (linear peak ~3.5–4). Three taps
        // at 150 ms spacing must still be recognised at the new default threshold 2.5.
        val detector = TapGestureDetector()
        val triggered = feedSignal(detector, 1_600L, taps(listOf(500L, 650L, 800L), 4.5f, ringTauMs = 40.0))
        assertEquals(1, triggered.size)
    }

    @Test fun lightHandlingPeaksBelowNewThresholdAreIgnored() {
        // 1.2 m/s² bumps used to count as peaks under the old 0.8 threshold; now they do not.
        val detector = TapGestureDetector()
        val triggered = feedSignal(detector, 1_600L) { t ->
            if (t in setOf(500L, 600L, 700L)) spike(1.2f) else 9.8f
        }
        assertTrue(triggered.isEmpty())
    }
}
