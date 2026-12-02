package com.pathscan.core

/**
 * Decodes the standardized identification data a module returns from UDS ReadDataByIdentifier
 * (service 0x22). These identifiers are defined by ISO 14229-1 (the F180-F1FF range), so their
 * meaning is the same across manufacturers and they decode without any reverse-engineered tables.
 *
 * Manufacturer-proprietary configuration ("as-built") blocks are NOT interpreted here: their bit
 * meanings come from community tables, and guessing them would be misinformation. Those are kept
 * as raw bytes ([VehicleConfig.rawBlocks]) for display and backup only.
 */
data class DidValue(val did: Int, val name: String, val raw: IntArray, val decoded: String, val standard: Boolean) {
    val didHex: String get() = "%04X".format(did)
}

object ConfigDids {
    enum class Kind { ASCII, BCD_DATE, HEX }

    data class Spec(val did: Int, val name: String, val kind: Kind)

    /** Standardized identity identifiers worth reading from every module. */
    val identity: List<Spec> = listOf(
        Spec(0xF190, "VIN", Kind.ASCII),
        Spec(0xF187, "Spare part number", Kind.ASCII),
        Spec(0xF188, "Software number", Kind.ASCII),
        Spec(0xF189, "Software version", Kind.ASCII),
        Spec(0xF191, "Hardware number", Kind.ASCII),
        Spec(0xF193, "Hardware version", Kind.ASCII),
        Spec(0xF18C, "Serial number", Kind.ASCII),
        Spec(0xF18A, "Supplier", Kind.ASCII),
        Spec(0xF197, "Module name", Kind.ASCII),
        Spec(0xF195, "Software version (SU)", Kind.ASCII),
        Spec(0xF199, "Programming date", Kind.BCD_DATE),
        Spec(0xF19D, "Calibration date", Kind.BCD_DATE),
        Spec(0xF18B, "Manufacturing date", Kind.BCD_DATE),
    )

    private val byDid = identity.associateBy { it.did }

    fun decode(did: Int, body: IntArray): DidValue {
        val spec = byDid[did]
        val kind = spec?.kind ?: Kind.HEX
        val decoded = when (kind) {
            Kind.ASCII -> ascii(body)
            Kind.BCD_DATE -> bcdDate(body) ?: Hex.bytes(body)
            Kind.HEX -> Hex.bytes(body)
        }
        return DidValue(did, spec?.name ?: "DID ${"%04X".format(did)}", body, decoded, spec != null)
    }

    /** Printable ASCII, trimmed; falls back to hex when the content is mostly non-text. */
    fun ascii(body: IntArray): String {
        if (body.isEmpty()) return ""
        val printable = body.filter { it in 0x20..0x7E }
        return if (printable.size >= body.size * 3 / 4) {
            body.filter { it in 0x20..0x7E }.map { it.toChar() }.joinToString("").trim().trimEnd('\u0000').trim()
        } else {
            Hex.bytes(body)
        }
    }

    /**
     * BCD date. ISO uses 4 bytes (year hi, year lo, month, day) or 3 bytes (year, month, day).
     * Returns ISO "YYYY-MM-DD" when the bytes are valid BCD and form a plausible date.
     */
    fun bcdDate(body: IntArray): String? {
        fun bcd(b: Int): Int? = if ((b shr 4) <= 9 && (b and 0xF) <= 9) (b shr 4) * 10 + (b and 0xF) else null
        val (year, month, day) = when (body.size) {
            4 -> {
                val yh = bcd(body[0]) ?: return null
                val yl = bcd(body[1]) ?: return null
                Triple(yh * 100 + yl, bcd(body[2]), bcd(body[3]))
            }
            3 -> {
                val y = bcd(body[0]) ?: return null
                Triple(if (y >= 80) 1900 + y else 2000 + y, bcd(body[1]), bcd(body[2]))
            }
            else -> return null
        }
        val m = month ?: return null
        val d = day ?: return null
        if (year < 1980 || year > 2100 || m < 1 || m > 12 || d < 1 || d > 31) return null
        return "%04d-%02d-%02d".format(year, m, d)
    }
}

/** Everything read from one module's configuration: decoded identity plus raw proprietary blocks. */
data class VehicleConfig(
    val identity: List<DidValue>,
    /** did -> raw bytes for identifiers that responded but are not standardized (as-built, etc.). */
    val rawBlocks: Map<Int, IntArray>,
)
