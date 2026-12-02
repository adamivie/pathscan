package com.pathscan.core

/**
 * Descriptions for SAE-defined (generic) trouble codes.
 *
 * Manufacturer-specific codes (P1xxx, most B/C/U1xxx) are deliberately NOT described: their
 * meaning is defined by each manufacturer (often per model and engine), and showing another
 * maker's text would be misleading. For those the app names the make and offers a web search.
 */
class DtcDatabase private constructor(private val descriptions: Map<String, String>) {

    val size: Int get() = descriptions.size

    fun describe(dtc: Dtc, make: String? = null): String = describe(dtc.code, make)

    /** [make] (from the VIN) names whose service information to consult for makers' codes. */
    fun describe(code: String, make: String? = null): String {
        descriptions[code]?.let { return it }
        return if (isManufacturerSpecific(code)) {
            if (make != null) "$make-specific code (see the $make service information)" else "Manufacturer-specific code"
        } else {
            "Standard SAE code, description not in the built-in list"
        }
    }

    fun isManufacturerSpecific(code: String): Boolean {
        if (code.length != 5) return true
        return when (code.substring(0, 2)) {
            "P1", "C1", "C2", "B1", "B2", "U1", "U2" -> true
            "P3" -> code[2] in '0'..'3'
            else -> false
        }
    }

    companion object {
        private const val RESOURCE = "/dtc/sae_generic.tsv"

        fun load(): DtcDatabase {
            val stream = DtcDatabase::class.java.getResourceAsStream(RESOURCE)
                ?: error("DTC database resource $RESOURCE missing from the build")
            return stream.bufferedReader(Charsets.UTF_8).use { reader -> parse(reader.readLines()) }
        }

        fun parse(lines: List<String>): DtcDatabase {
            val map = HashMap<String, String>(lines.size * 2)
            for (line in lines) {
                if (line.isBlank() || line.startsWith("#")) continue
                val tab = line.indexOf('\t')
                if (tab != 5) continue
                map[line.substring(0, 5)] = line.substring(6)
            }
            return DtcDatabase(map)
        }
    }
}
