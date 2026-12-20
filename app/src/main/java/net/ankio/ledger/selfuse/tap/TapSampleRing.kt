package net.ankio.ledger.selfuse.tap

/**
 * Raw three-axis accelerometer samples around one back-tap trigger.
 *
 * A capture starts as a copy of the last [TapSampleRing] seconds before the trigger and keeps
 * appending for a short post-trigger window, so the exported report shows the whole motion
 * (the knock itself and what the hand was doing before it). Times are sensor timestamps.
 */
class TapWaveform(val sinceMs: Long, val triggerAtMs: Long, capacity: Int) {
    var size = 0
        private set
    val timeMs = LongArray(capacity)
    val x = FloatArray(capacity)
    val y = FloatArray(capacity)
    val z = FloatArray(capacity)

    /** Appends one sample; returns false once the buffer is full. */
    fun add(atMs: Long, ax: Float, ay: Float, az: Float): Boolean {
        if (size >= timeMs.size) return false
        timeMs[size] = atMs
        x[size] = ax
        y[size] = ay
        z[size] = az
        size++
        return true
    }
}

/**
 * Fixed-capacity ring of the most recent raw accelerometer samples.
 *
 * Written from the sensor thread only. [copySince] hands out an independent copy, so a
 * capture stays valid after the ring has moved on. The phone delivers roughly 500 Hz, so
 * the default capacity holds about 2.4 s: enough for the 1.5 s pre-trigger window plus slack
 * for slower deliveries.
 */
class TapSampleRing(private val capacity: Int = DEFAULT_CAPACITY) {
    private val timeMs = LongArray(capacity)
    private val x = FloatArray(capacity)
    private val y = FloatArray(capacity)
    private val z = FloatArray(capacity)
    private var head = 0

    var size = 0
        private set
    var latestAtMs = -1L
        private set

    fun add(atMs: Long, ax: Float, ay: Float, az: Float) {
        val index = (head + size) % capacity
        timeMs[index] = atMs
        x[index] = ax
        y[index] = ay
        z[index] = az
        if (size < capacity) size++ else head = (head + 1) % capacity
        latestAtMs = atMs
    }

    /**
     * Copy of every sample at or after [sinceMs], oldest first. [extra] reserves room for
     * the post-trigger samples that will be appended later. Null when nothing qualifies.
     */
    fun copySince(sinceMs: Long, triggerAtMs: Long, extra: Int): TapWaveform? {
        var count = 0
        var first = -1L
        for (offset in 0 until size) {
            val index = (head + offset) % capacity
            if (timeMs[index] >= sinceMs) {
                if (count == 0) first = timeMs[index]
                count++
            }
        }
        if (count == 0) return null
        val out = TapWaveform(first, triggerAtMs, count + extra)
        for (offset in 0 until size) {
            val index = (head + offset) % capacity
            if (timeMs[index] >= sinceMs) out.add(timeMs[index], x[index], y[index], z[index])
        }
        return out
    }

    fun clear() {
        head = 0
        size = 0
        latestAtMs = -1L
    }

    companion object {
        const val DEFAULT_CAPACITY = 1_200
    }
}
