package com.pathscan.core

/**
 * ISO 14229 (UDS) DTC status byte. A module that answers 19 02 FF lists every code it *knows*,
 * including ones whose test simply has not run yet; only some bits mean an actual fault.
 */
object UdsStatus {
    const val TEST_FAILED = 0x01
    const val FAILED_THIS_CYCLE = 0x02
    const val PENDING = 0x04
    const val CONFIRMED = 0x08
    const val NOT_COMPLETED_SINCE_CLEAR = 0x10
    const val FAILED_SINCE_CLEAR = 0x20
    const val NOT_COMPLETED_THIS_CYCLE = 0x40
    const val WARNING_LAMP = 0x80

    /** Any bit that says the test has failed at some point since the last clear. */
    private const val FAULT_BITS = TEST_FAILED or FAILED_THIS_CYCLE or PENDING or CONFIRMED or FAILED_SINCE_CLEAR

    fun isFault(status: Int): Boolean = status and FAULT_BITS != 0

    /** Short human summary, most important first, e.g. "Active · stored · warning lamp on". */
    fun summary(status: Int): String {
        val parts = ArrayList<String>()
        if (status and TEST_FAILED != 0) parts += "Active now"
        if (status and CONFIRMED != 0) parts += "stored"
        if (status and PENDING != 0) parts += "pending"
        if (status and (TEST_FAILED or CONFIRMED or PENDING) == 0 && status and (FAILED_SINCE_CLEAR or FAILED_THIS_CYCLE) != 0) {
            parts += "failed earlier (intermittent)"
        }
        if (status and WARNING_LAMP != 0) parts += "warning lamp on"
        if (parts.isEmpty()) parts += "test not run yet (not a fault)"
        return parts.joinToString(" · ").replaceFirstChar { it.uppercase() }
    }
}

/**
 * SAE J2012 failure-type byte (the "-13" in B0001-13): what kind of fault the module saw.
 * Only the commonly used, standardized values are listed; others are shown as their number.
 */
object FailureType {
    private val names = mapOf(
        0x00 to "no sub-type information",
        0x01 to "general electrical failure",
        0x02 to "general signal failure",
        0x04 to "system internal failure",
        0x08 to "bus signal / message failure",
        0x11 to "circuit short to ground",
        0x12 to "circuit short to battery",
        0x13 to "circuit open",
        0x14 to "circuit short to ground or open",
        0x15 to "circuit short to battery or open",
        0x16 to "circuit voltage below threshold",
        0x17 to "circuit voltage above threshold",
        0x18 to "circuit current below threshold",
        0x19 to "circuit current above threshold",
        0x1A to "circuit resistance below threshold",
        0x1B to "circuit resistance above threshold",
        0x1C to "circuit voltage out of range",
        0x1D to "circuit current out of range",
        0x1E to "circuit resistance out of range",
        0x21 to "signal amplitude below minimum",
        0x22 to "signal amplitude above maximum",
        0x23 to "signal stuck low",
        0x24 to "signal stuck high",
        0x29 to "signal invalid",
        0x2A to "signal stuck in range",
        0x2B to "signal cross coupled",
        0x31 to "no signal",
        0x41 to "general checksum failure",
        0x44 to "data memory failure",
        0x45 to "program memory failure",
        0x46 to "calibration / parameter memory failure",
        0x47 to "watchdog / safety processor failure",
        0x49 to "internal electronic failure",
        0x4A to "incorrect component installed",
        0x4B to "over temperature",
        0x51 to "not programmed",
        0x52 to "not activated",
        0x53 to "deactivated",
        0x54 to "missing calibration",
        0x55 to "not configured",
        0x56 to "invalid or incompatible configuration",
        0x62 to "signal compare failure",
        0x64 to "signal plausibility failure",
        0x67 to "signal incorrect after event",
        0x68 to "event information",
        0x71 to "actuator stuck",
        0x72 to "actuator stuck open",
        0x73 to "actuator stuck closed",
        0x81 to "invalid serial data received",
        0x82 to "alive / sequence counter incorrect",
        0x83 to "value of signal protection calculation incorrect",
        0x86 to "signal invalid",
        0x87 to "missing message",
        0x88 to "bus off",
        0x96 to "component internal failure",
    )

    fun describe(code: Int): String? = names[code]
}

/** Vehicle make from the VIN's world manufacturer identifier, for labelling makers' own codes. */
object VinMake {
    // Longer prefixes first so they win over shorter ones.
    private val prefixes: List<Pair<String, String>> = listOf(
        "5NP" to "Hyundai", "5NM" to "Hyundai", "5XY" to "Kia", "5YJ" to "Tesla", "7SA" to "Tesla",
        "3VW" to "Volkswagen", "1VW" to "Volkswagen", "5UX" to "BMW", "4JG" to "Mercedes-Benz",
        "JN" to "Nissan", "1N" to "Nissan", "3N" to "Nissan", "5N" to "Nissan",
        "1F" to "Ford", "2F" to "Ford", "3F" to "Ford", "WF" to "Ford",
        "1L" to "Lincoln", "2L" to "Lincoln", "5L" to "Lincoln",
        "JT" to "Toyota", "2T" to "Toyota", "4T" to "Toyota", "5T" to "Toyota",
        "JH" to "Honda", "1H" to "Honda", "2H" to "Honda", "5J" to "Honda",
        "1G" to "GM", "2G" to "GM", "3G" to "GM", "KL" to "GM",
        "1C" to "Stellantis", "2C" to "Stellantis", "3C" to "Stellantis",
        "KM" to "Hyundai", "KN" to "Kia", "JF" to "Subaru", "4S" to "Subaru", "JM" to "Mazda",
        "WV" to "Volkswagen", "WB" to "BMW", "WD" to "Mercedes-Benz", "JA" to "Mitsubishi",
    )

    fun fromVin(vin: String?): String? {
        val v = vin?.trim()?.uppercase() ?: return null
        if (v.length < 3) return null
        return prefixes.firstOrNull { v.startsWith(it.first) }?.second
    }
}
