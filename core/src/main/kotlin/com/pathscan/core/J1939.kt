package com.pathscan.core

/**
 * SAE J1939 (heavy-duty trucks, buses, equipment). The app only listens for DM1, the "active
 * diagnostic trouble codes" message every engine/transmission/ABS controller broadcasts, so no
 * requests are sent on the bus.
 */
object J1939 {
    const val PGN_DM1 = 0xFECA

    data class Message(val priority: Int, val pgn: Int, val source: Int, val data: IntArray)

    enum class Lamp(val label: String) { MIL("Check engine"), RED_STOP("Red stop"), AMBER_WARNING("Amber warning"), PROTECT("Protect") }

    data class Fault(val spn: Int, val fmi: Int, val occurrences: Int) {
        val fmiText: String get() = fmiDescription(fmi)
        val code: String get() = "SPN $spn FMI $fmi"
    }

    data class Dm1(val source: Int, val lampsOn: Set<Lamp>, val faults: List<Fault>)

    /**
     * Parses an OBDLink J1939 monitor line with headers and J1939 header formatting on:
     * "6 0FECA 00 04 FF 64 00 03 01 FF FF" (priority, PGN, source address, data...).
     */
    fun parseLine(line: String): Message? {
        val t = line.trim().split(Regex("\\s+"))
        if (t.size < 4) return null
        val priority = t[0].toIntOrNull(16)?.takeIf { t[0].length == 1 } ?: return null
        val pgn = t[1].takeIf { it.length == 5 }?.toIntOrNull(16) ?: return null
        val source = t[2].takeIf { Hex.isHexByteToken(it) }?.toInt(16) ?: return null
        val data = t.drop(3)
        if (data.any { !Hex.isHexByteToken(it) }) return null
        return Message(priority, pgn, source, IntArray(data.size) { data[it].toInt(16) })
    }

    /**
     * DM1 layout (J1939-73): two lamp bytes, then 4 bytes per fault (SPN conversion method 4):
     * SPN low, SPN mid, [SPN high 3 bits | FMI 5 bits], [CM bit | occurrence count 7 bits].
     * A single all-zero fault means "no active faults".
     */
    fun parseDm1(source: Int, data: IntArray): Dm1? {
        if (data.size < 2) return null
        val lamps = HashSet<Lamp>()
        val l = data[0]
        if ((l shr 6) and 3 == 1) lamps += Lamp.MIL
        if ((l shr 4) and 3 == 1) lamps += Lamp.RED_STOP
        if ((l shr 2) and 3 == 1) lamps += Lamp.AMBER_WARNING
        if (l and 3 == 1) lamps += Lamp.PROTECT
        val faults = ArrayList<Fault>()
        var i = 2
        while (i + 3 < data.size) {
            val spn = data[i] or (data[i + 1] shl 8) or ((data[i + 2] shr 5) shl 16)
            val fmi = data[i + 2] and 0x1F
            val oc = data[i + 3] and 0x7F
            // Padding (FF) and the "no faults" placeholder (all zero) are not faults.
            val padding = data[i] == 0xFF && data[i + 1] == 0xFF && data[i + 2] == 0xFF
            if (!padding && !(spn == 0 && fmi == 0)) faults += Fault(spn, fmi, oc)
            i += 4
        }
        return Dm1(source, lamps, faults)
    }

    /** J1939-73 failure mode identifiers. */
    fun fmiDescription(fmi: Int): String = when (fmi) {
        0 -> "data valid but above normal range (most severe)"
        1 -> "data valid but below normal range (most severe)"
        2 -> "data erratic, intermittent or incorrect"
        3 -> "voltage above normal or shorted to high source"
        4 -> "voltage below normal or shorted to low source"
        5 -> "current below normal or open circuit"
        6 -> "current above normal or grounded circuit"
        7 -> "mechanical system not responding or out of adjustment"
        8 -> "abnormal frequency, pulse width or period"
        9 -> "abnormal update rate"
        10 -> "abnormal rate of change"
        11 -> "root cause not known"
        12 -> "bad intelligent device or component"
        13 -> "out of calibration"
        14 -> "special instructions"
        15 -> "data valid but above normal range (least severe)"
        16 -> "data valid but above normal range (moderately severe)"
        17 -> "data valid but below normal range (least severe)"
        18 -> "data valid but below normal range (moderately severe)"
        19 -> "received network data in error"
        20 -> "data drifted high"
        21 -> "data drifted low"
        31 -> "condition exists"
        else -> "reserved ($fmi)"
    }

    /** Common controller source addresses (J1939 address list). */
    fun sourceName(sa: Int): String = when (sa) {
        0x00 -> "engine #1"
        0x01 -> "engine #2"
        0x03 -> "transmission #1"
        0x0B -> "brakes (ABS)"
        0x0F -> "retarder (engine)"
        0x10 -> "retarder (driveline)"
        0x17 -> "instrument cluster"
        0x21 -> "body controller"
        0x31 -> "cab controller"
        0x3D -> "exhaust aftertreatment #1"
        else -> "address 0x${Hex.byte(sa)}"
    }
}
