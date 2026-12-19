package net.ankio.ledger.selfuse.tap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TapEventLogTest {
    @Test fun keepsOnlyTheMostRecentCapacityEventsInOrder() {
        val log = TapEventLog(capacity = 3)
        log.add(TapEvent("peak", 1L, strength = 10f, gapMs = -1L, count = 1))
        log.add(TapEvent("peak", 2L, strength = 11f, gapMs = 100L, count = 2))
        log.add(TapEvent("triggered", 3L, strength = 12f, gapMs = 100L, count = 3))
        log.add(TapEvent("inspect_none", 4L))

        val entries = log.snapshot()
        assertEquals(3, entries.size)
        assertEquals(listOf("peak", "triggered", "inspect_none"), entries.map { it.kind })
        assertEquals(3, log.size)
    }

    @Test fun clearAndSnapshotAreIndependentCopies() {
        val log = TapEventLog(capacity = 8)
        log.add(TapEvent("peak", 1L, strength = 5f, gapMs = -1L, count = 1))
        val first = log.snapshot()
        log.clear()
        assertEquals(0, log.size)
        assertEquals(1, first.size)
        assertTrue(log.snapshot().isEmpty())
    }
}
