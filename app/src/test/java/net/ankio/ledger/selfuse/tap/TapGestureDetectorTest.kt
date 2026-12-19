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
        assertEquals(0.8f, TapGestureDetector.thresholdForSensitivity(50), 0.0001f)
        assertTrue(TapGestureDetector.thresholdForSensitivity(100) < TapGestureDetector.thresholdForSensitivity(50))
        assertTrue(TapGestureDetector.thresholdForSensitivity(0) > TapGestureDetector.thresholdForSensitivity(50))
    }

    @Test fun higherSensitivityDetectsSmallerPeak() {
        fun run(sensitivity: Int): Boolean {
            val detector = TapGestureDetector(sensitivity = sensitivity)
            var t = 0L
            var hit = false
            while (t <= 1_500L) {
                val z = if (t in setOf(500L, 600L, 700L)) 10.5f else 9.8f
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
        assertEquals(0.8f, TapGestureDetector.thresholdForSensitivity(50), 0.0001f)
        assertTrue(abs(TapGestureDetector.thresholdForSensitivity(100) - 0.3f) < 0.0001f)
    }
}
