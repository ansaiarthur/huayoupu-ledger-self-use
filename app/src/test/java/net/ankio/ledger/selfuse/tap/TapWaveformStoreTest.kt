package net.ankio.ledger.selfuse.tap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TapWaveformStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun snapshot(at: Long, samples: Int = 10): TapTriggerSnapshot {
        val waveform = TapWaveform(at - 1_000L, at, samples)
        repeat(samples) { index -> waveform.add(at - 1_000L + index * 2L, index.toFloat(), -index.toFloat(), 9.8f) }
        return TapTriggerSnapshot(at, waveform, 6f, 50, 1_200, taskId = 0L, outcome = "accepted")
    }

    // ---- raw sample ring ----------------------------------------------------------------------

    @Test fun ringKeepsOnlyTheNewestSamples() {
        val ring = TapSampleRing(capacity = 5)
        for (index in 0 until 8) ring.add(index * 10L, index.toFloat(), 0f, 0f)
        assertEquals(5, ring.size)
        assertEquals(70L, ring.latestAtMs)
        val copy = ring.copySince(sinceMs = 50L, triggerAtMs = 70L, extra = 3)!!
        assertEquals(3, copy.size)
        assertEquals(50L, copy.sinceMs)
        assertEquals(70L, copy.triggerAtMs)
        // Room for the post-trigger samples was reserved, and the copy is independent of the ring.
        assertEquals(6, copy.timeMs.size)
        copy.add(72L, 1f, 2f, 3f)
        assertEquals(4, copy.size)
        assertEquals(5, ring.size)
    }

    @Test fun ringReturnsNothingBeforeTheFirstKeptSample() {
        val ring = TapSampleRing(capacity = 4)
        ring.add(1_000L, 1f, 2f, 3f)
        assertNull(ring.copySince(sinceMs = 5_000L, triggerAtMs = 6_000L, extra = 0))
        ring.clear()
        assertEquals(0, ring.size)
        assertEquals(-1L, ring.latestAtMs)
    }

    // ---- persisted captures --------------------------------------------------------------------

    @Test fun savesAndReloadsEveryField() {
        val directory = temporary.newFolder()
        val store = TapWaveformStore(directory)
        val original = snapshot(1_700_000_000_000L).also { it.taskId = 42L; it.outcome = "rejected:cooldown"; it.packageName = "com.tencent.mm"; it.inspect = "target" }
        assertTrue(store.upsert(original, now = original.triggerWallMs))
        val reloaded = TapWaveformStore(directory)
        assertEquals(1, reloaded.load(now = original.triggerWallMs + 1))
        val read = reloaded.all().single()
        assertEquals(original.triggerWallMs, read.triggerWallMs)
        assertEquals(42L, read.taskId)
        assertEquals("rejected:cooldown", read.outcome)
        assertEquals("com.tencent.mm", read.packageName)
        assertEquals("target", read.inspect)
        assertEquals(6f, read.threshold, 0f)
        assertEquals(50, read.sensitivity)
        assertEquals(1_200, read.armedAgoMs)
        assertEquals(10, read.waveform.size)
        assertTrue(original.waveform.x.contentEquals(read.waveform.x))
        assertTrue(original.waveform.y.contentEquals(read.waveform.y))
        assertTrue(original.waveform.timeMs.contentEquals(read.waveform.timeMs))
        assertEquals(original.waveform.sinceMs, read.waveform.sinceMs)
    }

    @Test fun upsertReplacesTheSameTriggerAndKeepsTheTaskLink() {
        val directory = temporary.newFolder()
        val store = TapWaveformStore(directory)
        val capture = snapshot(1_000L)
        store.upsert(capture, now = 1_000L)
        assertEquals(0L, store.newestUnlinked()!!.taskId)
        capture.taskId = 7L
        assertTrue(store.upsert(capture, now = 1_000L))
        assertEquals(1, store.count())
        assertNull("a linked capture is never bound again", store.newestUnlinked())
        val reloaded = TapWaveformStore(directory)
        reloaded.load(now = 1_000L)
        assertEquals(7L, reloaded.all().single().taskId)
        assertEquals(1, directory.listFiles { file -> file.name.endsWith(TapWaveformStore.SUFFIX) }!!.size)
    }

    @Test fun cleanupRemovesTheCapturesOfDeletedTasks() {
        val directory = temporary.newFolder()
        val store = TapWaveformStore(directory)
        val kept = snapshot(1_000L).also { it.taskId = 5L }
        val removed = snapshot(2_000L).also { it.taskId = 9L }
        val unlinked = snapshot(3_000L).also { it.outcome = "context_rejected" }
        listOf(kept, removed, unlinked).forEach { store.upsert(it, now = 3_000L) }
        val existing = setOf(5L)
        assertEquals(1, store.removeWhere { it.taskId != 0L && it.taskId !in existing })
        assertEquals(listOf(1_000L, 3_000L), store.all().map { it.triggerWallMs })
        assertFalse(File(directory, "2000${TapWaveformStore.SUFFIX}").exists())
        assertTrue(File(directory, "1000${TapWaveformStore.SUFFIX}").exists())
        assertTrue(File(directory, "3000${TapWaveformStore.SUFFIX}").exists())
    }

    @Test fun surplusAndExpiredCapturesArePruned() {
        val directory = temporary.newFolder()
        val store = TapWaveformStore(directory, maxCount = 3)
        for (at in 1_000L..4_000L step 1_000L) store.upsert(snapshot(at), now = at)
        assertEquals(listOf(2_000L, 3_000L, 4_000L), store.all().map { it.triggerWallMs })
        assertFalse("the oldest file is deleted as well", File(directory, "1000${TapWaveformStore.SUFFIX}").exists())
        // A week later every earlier capture has expired; only the new one survives.
        val fresh = snapshot(10_000_000L)
        store.upsert(fresh, now = 4_000L + TapWaveformStore.MAX_AGE_MS + 1)
        assertEquals(listOf(fresh.triggerWallMs), store.all().map { it.triggerWallMs })
    }

    @Test fun unreadableAndInterruptedFilesAreDroppedOnLoad() {
        val directory = temporary.newFolder()
        File(directory, "500${TapWaveformStore.SUFFIX}").writeText("not a waveform")
        File(directory, "600${TapWaveformStore.SUFFIX}.tmp").writeText("interrupted write")
        val store = TapWaveformStore(directory)
        assertEquals(0, store.load())
        assertTrue(directory.listFiles()!!.isEmpty())
    }
}
