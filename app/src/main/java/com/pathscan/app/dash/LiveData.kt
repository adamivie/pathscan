package com.pathscan.app.dash

import androidx.compose.runtime.Immutable

/** An immutable snapshot of one value's recent history, oldest first. Times are epoch millis. */
@Immutable
class Series(val times: LongArray, val values: FloatArray) {
    val size: Int get() = values.size
    val last: Float? get() = if (values.isEmpty()) null else values[values.size - 1]

    /** The samples newer than [windowMs] before the latest one. */
    fun window(windowMs: Long): Series {
        if (values.isEmpty()) return this
        val cutoff = times[times.size - 1] - windowMs
        var start = 0
        while (start < times.size && times[start] < cutoff) start++
        return if (start == 0) this else Series(times.copyOfRange(start, times.size), values.copyOfRange(start, values.size))
    }

    companion object {
        val EMPTY = Series(LongArray(0), FloatArray(0))
    }
}

/** Fixed-capacity ring buffer; [snapshot] copies out an ordered [Series]. */
class SeriesBuffer(private val capacity: Int = 2400) {
    private val times = LongArray(capacity)
    private val values = FloatArray(capacity)
    private var head = 0
    private var count = 0

    fun add(time: Long, value: Float) {
        times[head] = time
        values[head] = value
        head = (head + 1) % capacity
        if (count < capacity) count++
    }

    fun snapshot(): Series {
        val t = LongArray(count)
        val v = FloatArray(count)
        val start = (head - count + capacity) % capacity
        for (i in 0 until count) {
            val idx = (start + i) % capacity
            t[i] = times[idx]
            v[i] = values[idx]
        }
        return Series(t, v)
    }
}

/** Everything the dashboard needs, in metric units, keyed by [Metric.key]. */
@Immutable
data class LiveState(
    val running: Boolean = false,
    val values: Map<Int, Double> = emptyMap(),
    val series: Map<Int, Series> = emptyMap(),
    val peaks: Map<Int, Double> = emptyMap(),
    /** Keys the vehicle does not report, so widgets can say so instead of waiting forever. */
    val unsupported: Set<Int> = emptySet(),
    /** Full refreshes of the visible values per second. */
    val rateHz: Double = 0.0,
    /** Changes each time live data starts, to trigger the needle sweep. */
    val sweepToken: Long = 0,
)
