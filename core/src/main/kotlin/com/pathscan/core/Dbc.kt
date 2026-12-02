package com.pathscan.core

/**
 * Minimal reader and decoder for DBC files (the de-facto format for CAN message/signal
 * definitions, e.g. from comma.ai's opendbc or built with a tool like cabana).
 *
 * This is read-only: it turns raw broadcast frames seen by the passive monitor into named,
 * engineering-unit signals (e.g. "VehicleSpeed: 42.0 km/h"). It never transmits. Only the `BO_`
 * (message) and `SG_` (signal) records are parsed; everything else in a DBC is ignored.
 */
data class DbcSignal(
    val name: String,
    /** Start bit. Little-endian: LSB position. Big-endian (Motorola): MSB position. */
    val startBit: Int,
    val length: Int,
    /** DBC `@1` = little-endian (Intel); `@0` = big-endian (Motorola). */
    val littleEndian: Boolean,
    val signed: Boolean,
    val factor: Double,
    val offset: Double,
    val min: Double,
    val max: Double,
    val unit: String,
)

data class DbcMessage(
    /** CAN identifier (11- or 29-bit), without the DBC extended-flag bit. */
    val id: Int,
    val extended: Boolean,
    val name: String,
    val dlc: Int,
    val signals: List<DbcSignal>,
)

data class DbcDatabase(val messages: Map<Int, DbcMessage>) {
    val size: Int get() = messages.size
    val signalCount: Int get() = messages.values.sumOf { it.signals.size }
    fun message(id: Int): DbcMessage? = messages[id]
}

/** One decoded signal value, ready to display. */
data class DecodedSignal(val name: String, val value: Double, val unit: String) {
    fun formatValue(): String {
        if (value.isNaN() || value.isInfinite()) return "—"
        val rounded = if (value == Math.rint(value)) "%.0f".format(value)
        else "%.3f".format(value).trimEnd('0').trimEnd('.')
        return if (unit.isBlank()) rounded else "$rounded $unit"
    }
}

object DbcDecode {
    /**
     * Extracts a signal's raw (pre-scale) value from a frame's bytes, honouring the DBC byte
     * order. Returns null if the signal runs past the available data (so a short frame is skipped,
     * not mis-decoded).
     *
     * Little-endian (Intel): bits run upward from [startBit]. Big-endian (Motorola): [startBit] is
     * the MSB; bits run toward the LSB, wrapping to bit 7 of the next byte at each byte boundary.
     */
    fun extractRaw(data: IntArray, sig: DbcSignal): Long? {
        if (sig.length !in 1..64) return null
        var raw = 0L
        if (sig.littleEndian) {
            for (i in 0 until sig.length) {
                val bit = sig.startBit + i
                val b = bit ushr 3
                if (b < 0 || b >= data.size) return null
                val bitVal = (data[b] ushr (bit and 7)) and 1
                raw = raw or (bitVal.toLong() shl i)
            }
        } else {
            var bit = sig.startBit
            for (i in 0 until sig.length) {
                val b = bit ushr 3
                if (b < 0 || b >= data.size) return null
                val bitVal = (data[b] ushr (bit and 7)) and 1
                raw = (raw shl 1) or bitVal.toLong()
                bit = if (bit and 7 == 0) bit + 15 else bit - 1
            }
        }
        return raw
    }

    /** Decodes one signal to its physical value (raw * factor + offset, sign-extended if signed). */
    fun decodeSignal(data: IntArray, sig: DbcSignal): Double? {
        var raw = extractRaw(data, sig) ?: return null
        if (sig.signed && sig.length in 1..63) {
            val signBit = 1L shl (sig.length - 1)
            if (raw and signBit != 0L) raw -= (1L shl sig.length)
        }
        return raw * sig.factor + sig.offset
    }

    /** Decodes every signal of the message with [id] that fits in [data]. */
    fun decode(db: DbcDatabase, id: Int, data: IntArray): List<DecodedSignal> {
        val msg = db.message(id) ?: return emptyList()
        return msg.signals.mapNotNull { s ->
            decodeSignal(data, s)?.let { DecodedSignal(s.name, it, s.unit) }
        }
    }
}

object DbcParser {
    // BO_ <id> <name>: <dlc> <transmitter>
    private val MESSAGE = Regex("""^\s*BO_\s+(\d+)\s+([A-Za-z0-9_]+)\s*:\s*(\d+)\s+(\S+)""")
    //  SG_ <name> [mux] : <start>|<len>@<order><sign> (<factor>,<offset>) [<min>|<max>] "<unit>" ...
    private val SIGNAL = Regex(
        """^\s*SG_\s+([A-Za-z0-9_]+)\s*(?:[Mm]\d*)?\s*:\s*(\d+)\|(\d+)@([01])([+-])\s*""" +
            """\(([^,]+),([^)]+)\)\s*\[([^|]*)\|([^\]]*)\]\s*"([^"]*)"""",
    )

    /** Parses DBC text. Unknown lines are ignored; a signal attaches to the most recent message. */
    fun parse(text: String): DbcDatabase {
        val messages = LinkedHashMap<Int, DbcMessage>()
        var currentId: Int? = null
        val pending = LinkedHashMap<Int, MutableList<DbcSignal>>()
        val meta = LinkedHashMap<Int, Triple<Boolean, String, Int>>() // id -> (extended, name, dlc)

        for (line in text.lineSequence()) {
            MESSAGE.find(line)?.let { m ->
                val raw = m.groupValues[1].toLong()
                val extended = (raw and 0x80000000L) != 0L
                val id = (raw and 0x1FFFFFFFL).toInt()
                val name = m.groupValues[2]
                val dlc = m.groupValues[3].toIntOrNull() ?: 8
                meta[id] = Triple(extended, name, dlc)
                pending.getOrPut(id) { mutableListOf() }
                currentId = id
                return@let
            }
            if (line.contains("SG_")) {
                SIGNAL.find(line)?.let { s ->
                    val id = currentId ?: return@let
                    pending.getOrPut(id) { mutableListOf() }.add(
                        DbcSignal(
                            name = s.groupValues[1],
                            startBit = s.groupValues[2].toInt(),
                            length = s.groupValues[3].toInt(),
                            littleEndian = s.groupValues[4] == "1",
                            signed = s.groupValues[5] == "-",
                            factor = s.groupValues[6].trim().toDoubleOrNull() ?: 1.0,
                            offset = s.groupValues[7].trim().toDoubleOrNull() ?: 0.0,
                            min = s.groupValues[8].trim().toDoubleOrNull() ?: 0.0,
                            max = s.groupValues[9].trim().toDoubleOrNull() ?: 0.0,
                            unit = s.groupValues[10],
                        ),
                    )
                }
            }
        }
        for ((id, m) in meta) {
            val (extended, name, dlc) = m
            messages[id] = DbcMessage(id, extended, name, dlc, pending[id].orEmpty().sortedBy { it.startBit })
        }
        return DbcDatabase(messages)
    }
}
