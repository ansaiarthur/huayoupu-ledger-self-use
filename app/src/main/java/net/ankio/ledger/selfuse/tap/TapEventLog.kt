package net.ankio.ledger.selfuse.tap

/**
 * One recent gesture-level event kept for the exported diagnostics report.
 *
 * [kind] mirrors the TapGestureDetector event names (`peak`, `excursion_ignored`,
 * `sequence_restarted`, `sequence_expired`, `triggered`) plus monitor-level events
 * (`gyro_reset`, `trigger_accepted`, `trigger_rejected`, `inspect_none`, `inspect_blocked`,
 * `inspect_target`, `inspect_aborted`). Unknown strings are tolerated: the report is
 * diagnostic only.
 */
data class TapEvent(
    val kind: String,
    val atMs: Long,
    val strength: Float = -1f,
    val gapMs: Long = -1L,
    val count: Int = 0,
    val detail: String = "",
)

/**
 * Fixed-size in-memory ring of recent tap events.
 *
 * Deliberately tiny and allocation-light: it is written from the sensor thread on every
 * accepted peak (a handful of events per tap) and read when the user exports a report.
 */
class TapEventLog(private val capacity: Int = 48) {
    private val entries = ArrayDeque<TapEvent>()

    @Synchronized fun add(event: TapEvent) {
        entries.addLast(event)
        while (entries.size > capacity) entries.removeFirst()
    }

    @Synchronized fun snapshot(): List<TapEvent> = entries.toList()

    @Synchronized fun clear() { entries.clear() }

    @get:Synchronized val size: Int get() = entries.size
}
