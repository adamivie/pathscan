package com.pathscan.core

/** A diagnostic trouble code such as P0335, decoded from its two-byte SAE J2012 form. */
data class Dtc(
    val code: String,
    /** The raw bytes as received, kept so odd manufacturer encodings can be looked at later. */
    val raw: IntArray,
    /** Module-reported status byte (KWP2000/UDS reads), or null for generic OBD-II reads. */
    val status: Int? = null,
    /** UDS failure-type byte (third DTC byte), or null. */
    val failureType: Int? = null,
) {
    /** U-codes are vehicle-network (communication) faults: lost comms or invalid data between modules. */
    val isCommunication: Boolean get() = code.startsWith("U")

    val system: String
        get() = when (code[0]) {
            'P' -> "Powertrain"
            'C' -> "Chassis"
            'B' -> "Body"
            'U' -> "Network"
            else -> "Unknown"
        }

    /** True for codes whose meaning is defined by SAE for all makes. */
    val isGeneric: Boolean
        get() = when (code.substring(0, 2)) {
            "P0", "P2", "C0", "B0", "U0" -> true
            "P3" -> code[2] in '4'..'9' // P34xx-P39xx are SAE; P30xx-P33xx are manufacturer
            else -> false
        }

    val displayCode: String get() = if (failureType != null) "$code-${Hex.byte(failureType)}" else code

    /** Read with UDS (three-byte code + ISO 14229 status), so the status bits are meaningful. */
    val isUds: Boolean get() = failureType != null && status != null

    /**
     * False only for UDS entries whose status says the test has not failed (just not run yet).
     * Generic OBD-II and KWP2000 codes are always treated as faults.
     */
    val isFault: Boolean get() = !isUds || UdsStatus.isFault(status!!)

    /** Plain-language status for UDS codes, or null when the status bits are not UDS. */
    val statusText: String? get() = if (isUds) UdsStatus.summary(status!!) else null

    /** Plain-language failure type ("circuit open") for codes with a failure-type byte. */
    val failureText: String? get() = failureType?.let { FailureType.describe(it) }

    override fun equals(other: Any?): Boolean =
        other is Dtc && other.code == code && other.status == status && other.failureType == failureType

    override fun hashCode(): Int = (code.hashCode() * 31 + (status ?: -1)) * 31 + (failureType ?: -1)

    companion object {
        private const val LETTERS = "PCBU"

        fun decode(hi: Int, lo: Int, status: Int? = null, failureType: Int? = null): Dtc {
            val letter = LETTERS[(hi shr 6) and 0x03]
            val digit = (hi shr 4) and 0x03
            val code = "%c%d%X%02X".format(letter, digit, hi and 0x0F, lo and 0xFF)
            val raw = if (failureType != null) intArrayOf(hi, lo, failureType) else intArrayOf(hi, lo)
            return Dtc(code, raw, status, failureType)
        }

        /**
         * Parses a SAE J1979 mode 03/07/0A response body. On CAN the byte after the service id is
         * the number of codes; on K-line/J1850 every frame carries up to three code slots padded
         * with 00 00.
         */
        fun parseObdResponse(data: IntArray, isCan: Boolean): List<Dtc> {
            if (data.isEmpty()) return emptyList()
            var start = 1
            if (isCan && data.size >= 2) {
                val count = data[1]
                if (data.size - 2 == count * 2) start = 2
                else if ((data.size - 1) % 2 != 0) start = 2 // count present but frame padded
            }
            val out = ArrayList<Dtc>()
            var i = start
            while (i + 1 < data.size) {
                val hi = data[i]
                val lo = data[i + 1]
                if (hi != 0 || lo != 0) out += decode(hi, lo)
                i += 2
            }
            return out
        }
    }
}
