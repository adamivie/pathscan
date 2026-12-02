package com.pathscan.core

/** The CAN buses on the diagnostic connector that an OBDLink can reach. */
enum class CanBus(val label: String, val pins: String, val rawPreset: Int, val isoTpPreset: Int) {
    HS("High-speed CAN", "pins 6 and 14", rawPreset = 31, isoTpPreset = 33),
    MS("Ford medium-speed CAN", "pins 3 and 11", rawPreset = 51, isoTpPreset = 53),
    SW("GM single-wire CAN", "pin 1", rawPreset = 61, isoTpPreset = 63),
}

/**
 * Collects passively monitored CAN frames by identifier and tracks which bytes changed, so the
 * user can press a button or turn a knob and see which message reacts.
 */
class CanMonitor {
    data class Frame(val id: Int, val data: IntArray, val time: Long)

    data class Entry(
        val id: Int,
        val data: IntArray,
        val count: Int,
        /** Per byte: time of the last change, or 0 if unchanged since the last mark. */
        val changedAt: LongArray,
        val firstSeen: Long,
        val lastSeen: Long,
    ) {
        fun ratePerSecond(now: Long): Double {
            val span = (lastSeen - firstSeen).coerceAtLeast(1)
            return if (count < 2) 0.0 else (count - 1) * 1000.0 / span
        }

        val changedSinceMark: Boolean get() = changedAt.any { it != 0L }
    }

    private val entries = LinkedHashMap<Int, Entry>()
    var framesSeen: Long = 0
        private set
    var badLines: Long = 0
        private set

    @Synchronized
    fun add(frame: Frame) {
        framesSeen++
        val old = entries[frame.id]
        if (old == null) {
            entries[frame.id] = Entry(frame.id, frame.data, 1, LongArray(frame.data.size), frame.time, frame.time)
            return
        }
        val changed = LongArray(maxOf(old.changedAt.size, frame.data.size)) { i -> old.changedAt.getOrElse(i) { 0L } }
        for (i in frame.data.indices) {
            if (i >= old.data.size || old.data[i] != frame.data[i]) changed[i] = frame.time
        }
        entries[frame.id] = old.copy(data = frame.data, count = old.count + 1, changedAt = changed, lastSeen = frame.time)
    }

    /** Parses one monitor line ("3B3 41 00 7F 05 00 00 00 00") and records it. */
    fun addLine(line: String, time: Long): Boolean {
        val frame = parseLine(line, time)
        if (frame == null) {
            badLines++
            return false
        }
        add(frame)
        return true
    }

    /** Forget which bytes changed, so only changes after this moment are highlighted. */
    @Synchronized
    fun mark() {
        for ((id, e) in entries) entries[id] = e.copy(changedAt = LongArray(e.changedAt.size))
    }

    @Synchronized
    fun clear() {
        entries.clear()
        framesSeen = 0
        badLines = 0
    }

    @Synchronized
    fun snapshot(): List<Entry> = entries.values.sortedBy { it.id }

    companion object {
        fun parseLine(line: String, time: Long): Frame? {
            val t = line.trim().split(Regex("\\s+"))
            if (t.size < 2) return null
            // 11-bit: "3B3 41 00 ...". 29-bit with spaces: "18 DA F1 10 41 00 ...".
            val idTok = t[0]
            val (id, bytes) = when {
                idTok.length == 3 -> (idTok.toIntOrNull(16) ?: return null) to t.drop(1)
                idTok.length == 8 -> (idTok.toLongOrNull(16)?.toInt() ?: return null) to t.drop(1)
                idTok.length == 2 && t.size >= 5 && t.take(4).all { Hex.isHexByteToken(it) } ->
                    t.take(4).fold(0) { acc, b -> (acc shl 8) or b.toInt(16) } to t.drop(4)
                else -> return null
            }
            if (bytes.size > 8 || bytes.any { !Hex.isHexByteToken(it) }) return null
            return Frame(id, IntArray(bytes.size) { bytes[it].toInt(16) }, time)
        }
    }
}
