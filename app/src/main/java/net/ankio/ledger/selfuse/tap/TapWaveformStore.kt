package net.ankio.ledger.selfuse.tap

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * One completed back-tap trigger plus the raw waveform around it.
 *
 * Kept for the exported diagnostics report only. [taskId] links the capture to the
 * recognition task it produced (0 when the trigger never created one); the one-tap cleanup
 * removes captures together with their task, so nothing about a deleted "invalid bill" row
 * survives. [outcome] is `accepted`, `context_rejected`, `rejected:<reason>` or
 * `suppressed:<reason>`; [inspect] mirrors the inspect outcome recorded by the session.
 */
class TapTriggerSnapshot(
    val triggerWallMs: Long,
    val waveform: TapWaveform,
    val threshold: Float,
    val sensitivity: Int,
    val armedAgoMs: Int,
    var taskId: Long = 0L,
    var outcome: String = "",
    var packageName: String = "",
    var inspect: String = "",
)

/**
 * Bounded, file-backed list of recent [TapTriggerSnapshot]s (app-private storage).
 *
 * The memory copy is the source of truth while the process lives; each change rewrites the
 * snapshot's own file so the captures survive a process restart until the user exports the
 * report. Older captures than [maxAgeMs] and the oldest beyond [maxCount] are pruned on
 * every load and save. Pure java.io, so it is unit-tested on the JVM.
 */
class TapWaveformStore(
    private val directory: File,
    private val maxCount: Int = MAX_COUNT,
    private val maxAgeMs: Long = MAX_AGE_MS,
) {
    private val entries = mutableListOf<TapTriggerSnapshot>()
    private val lock = Any()

    init {
        runCatching { directory.mkdirs() }
    }

    /** Reads every stored capture back, dropping unreadable and expired ones. Returns the count kept. */
    fun load(now: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        entries.clear()
        // A crash between the temporary and the final write leaves a .tmp behind.
        directory.listFiles { file -> file.isFile && file.name.endsWith(".tmp") }?.forEach { it.delete() }
        directory.listFiles { file -> file.isFile && file.name.endsWith(SUFFIX) }?.sortedBy { it.name }?.forEach { file ->
            val snapshot = read(file)
            if (snapshot == null) file.delete() else entries.add(snapshot)
        }
        prune(now)
        entries.size
    }

    /** Oldest first. */
    fun all(): List<TapTriggerSnapshot> = synchronized(lock) { entries.toList() }

    fun count(): Int = synchronized(lock) { entries.size }

    /**
     * Inserts or replaces (same [TapTriggerSnapshot.triggerWallMs]) and persists the
     * snapshot, then prunes. Returns false when the write failed; the memory copy is kept
     * either way so the current process can still export it.
     */
    fun upsert(snapshot: TapTriggerSnapshot, now: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        entries.removeAll { it.triggerWallMs == snapshot.triggerWallMs }
        entries.add(snapshot)
        entries.sortBy { it.triggerWallMs }
        prune(now)
        persist(snapshot)
    }

    /** Removes every snapshot matching [predicate]; returns how many were removed. */
    fun removeWhere(predicate: (TapTriggerSnapshot) -> Boolean): Int = synchronized(lock) {
        val doomed = entries.filter(predicate)
        entries.removeAll(doomed)
        doomed.forEach(::delete)
        doomed.size
    }

    fun clear() = synchronized(lock) {
        entries.forEach(::delete)
        entries.clear()
    }

    /** Newest accepted snapshot without a task link; the one a late task creation should bind to. */
    fun newestUnlinked(): TapTriggerSnapshot? = synchronized(lock) { entries.lastOrNull { it.taskId == 0L && it.outcome == "accepted" } }

    private fun prune(now: Long) {
        val doomed = mutableListOf<TapTriggerSnapshot>()
        entries.filter { now - it.triggerWallMs > maxAgeMs }.forEach { doomed.add(it) }
        while (entries.size - doomed.size > maxCount) doomed.add(entries.first { it !in doomed })
        if (doomed.isNotEmpty()) {
            entries.removeAll(doomed.toSet())
            doomed.forEach(::delete)
        }
    }

    private fun file(snapshot: TapTriggerSnapshot) = File(directory, "${snapshot.triggerWallMs}$SUFFIX")

    private fun delete(snapshot: TapTriggerSnapshot) {
        runCatching { file(snapshot).delete() }
    }

    private fun persist(snapshot: TapTriggerSnapshot): Boolean {
        if (snapshot.waveform.size > MAX_SAMPLES) return false
        return try {
            val target = file(snapshot)
            val temporary = File(directory, "${target.name}.tmp")
            DataOutputStream(FileOutputStream(temporary)).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeLong(snapshot.triggerWallMs)
                val waveform = snapshot.waveform
                out.writeLong(waveform.sinceMs)
                out.writeLong(waveform.triggerAtMs)
                out.writeLong(snapshot.taskId)
                out.writeFloat(snapshot.threshold)
                out.writeInt(snapshot.sensitivity)
                out.writeInt(snapshot.armedAgoMs)
                out.writeUTF(snapshot.outcome)
                out.writeUTF(snapshot.packageName)
                out.writeUTF(snapshot.inspect)
                out.writeInt(waveform.size)
                for (index in 0 until waveform.size) {
                    out.writeLong(waveform.timeMs[index])
                    out.writeFloat(waveform.x[index])
                    out.writeFloat(waveform.y[index])
                    out.writeFloat(waveform.z[index])
                }
            }
            if (target.exists() && !target.delete()) return false
            temporary.renameTo(target)
        } catch (_: Exception) {
            false
        }
    }

    private fun read(file: File): TapTriggerSnapshot? = try {
        DataInputStream(FileInputStream(file)).use { input ->
            if (input.readInt() != MAGIC) return null
            if (input.readInt() != VERSION) return null
            val triggerWallMs = input.readLong()
            val sinceMs = input.readLong()
            val triggerAtMs = input.readLong()
            val taskId = input.readLong()
            val threshold = input.readFloat()
            val sensitivity = input.readInt()
            val armedAgoMs = input.readInt()
            val outcome = input.readUTF()
            val packageName = input.readUTF()
            val inspect = input.readUTF()
            val count = input.readInt()
            if (count !in 0..MAX_SAMPLES) return null
            val waveform = TapWaveform(sinceMs, triggerAtMs, count)
            repeat(count) {
                val at = input.readLong()
                waveform.add(at, input.readFloat(), input.readFloat(), input.readFloat())
            }
            TapTriggerSnapshot(triggerWallMs, waveform, threshold, sensitivity, armedAgoMs, taskId, outcome, packageName, inspect)
        }
    } catch (_: Exception) {
        null
    }

    companion object {
        /** 30 captures x ~14 KB: enough for a day of false triggers, negligible on disk. */
        const val MAX_COUNT = 30
        /** Same retention as failed-task screenshots. */
        const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        const val SUFFIX = ".tapw"
        private const val MAX_SAMPLES = 20_000
        private const val MAGIC = 0x54415057
        private const val VERSION = 1
    }
}
