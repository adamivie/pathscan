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

    // ---- Optional raw capture: a timestamped ring buffer of every frame, for export and offline
    // analysis. The aggregated [entries] view answers "which message reacted"; this answers "what
    // was the exact sequence, and when" — needed to chase an intermittent fault to its moment.
    data class RawFrame(val time: Long, val id: Int, val data: IntArray)

    private val rawLog = ArrayDeque<RawFrame>()
    private var rawEnabled = false
    private var rawCapacity = 250_000
    var rawDropped: Long = 0
        private set

    val recording: Boolean @Synchronized get() = rawEnabled

    /** Begin capturing raw frames (clears any previous capture). [capacity] bounds memory; once
     *  full, the oldest frames are dropped and counted in [rawDropped]. */
    @Synchronized
    fun startRaw(capacity: Int = 250_000) {
        rawEnabled = true
        rawCapacity = capacity.coerceAtLeast(1)
        rawLog.clear()
        rawDropped = 0
    }

    /** Stop capturing but keep what was captured, so it can still be exported. */
    @Synchronized
    fun stopRaw() {
        rawEnabled = false
    }

    @Synchronized
    fun rawCount(): Int = rawLog.size

    @Synchronized
    fun rawSnapshot(): List<RawFrame> = rawLog.toList()

    @Synchronized
    fun add(frame: Frame) {
        framesSeen++
        if (rawEnabled) {
            if (rawLog.size >= rawCapacity) {
                rawLog.removeFirst()
                rawDropped++
            }
            rawLog.addLast(RawFrame(frame.time, frame.id, frame.data))
        }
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
        rawLog.clear()
        rawDropped = 0
    }

    /**
     * The captured raw frames as text for export. Each line is the time in seconds since the first
     * frame, the identifier, then the data bytes — a format that is easy to read and to re-parse.
     */
    @Synchronized
    fun exportRaw(header: String): String = buildString {
        appendLine(header)
        appendLine("Captured ${rawLog.size} frames" + if (rawDropped > 0) " (+$rawDropped dropped once the buffer filled)" else "")
        appendLine("Format: (seconds since first frame)  ID  data bytes")
        appendLine()
        val t0 = rawLog.firstOrNull()?.time ?: 0L
        for (f in rawLog) {
            append("(%.3f) ".format((f.time - t0) / 1000.0))
            append(if (f.id > 0x7FF) "%08X".format(f.id) else "%03X".format(f.id))
            append("  ")
            append(f.data.joinToString(" ") { "%02X".format(it) })
            appendLine()
        }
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
