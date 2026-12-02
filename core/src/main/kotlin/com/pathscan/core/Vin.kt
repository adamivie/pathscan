package com.pathscan.core

/**
 * What can be read from a VIN without any lookup: make (world manufacturer identifier), model
 * year (position 10) and whether the check digit (position 9) is valid. The full model, trim and
 * engine need the manufacturer's records (the app offers NHTSA's public decoder for that).
 */
data class VinInfo(
    val vin: String,
    val make: String?,
    val modelYear: Int?,
    val checkDigitValid: Boolean,
) {
    /** For example "2013 Ford", or null when nothing could be decoded. */
    val summary: String? get() = listOfNotNull(modelYear?.toString(), make).joinToString(" ").ifBlank { null }

    companion object {
        private val transliteration: Map<Char, Int> = buildMap {
            "ABCDEFGH".forEachIndexed { i, c -> put(c, i + 1) }
            "JKLMN".forEachIndexed { i, c -> put(c, i + 1) }
            put('P', 7); put('R', 9)
            "STUVWXYZ".forEachIndexed { i, c -> put(c, i + 2) }
            ('0'..'9').forEach { put(it, it - '0') }
        }
        private val weights = intArrayOf(8, 7, 6, 5, 4, 3, 2, 10, 0, 9, 8, 7, 6, 5, 4, 3, 2)
        private const val YEAR_CODES = "ABCDEFGHJKLMNPRSTVWXY123456789"

        fun decode(raw: String?): VinInfo? {
            val vin = raw?.trim()?.uppercase() ?: return null
            if (vin.length != 17 || vin.any { it !in transliteration }) return null
            return VinInfo(vin, VinMake.fromVin(vin), modelYear(vin), checkDigitValid(vin))
        }

        /** Mandatory for North American VINs; other markets may not use it. */
        fun checkDigitValid(vin: String): Boolean {
            val sum = vin.indices.sumOf { transliteration.getValue(vin[it]) * weights[it] }
            val r = sum % 11
            return vin[8] == if (r == 10) 'X' else ('0' + r)
        }

        /**
         * Position 10 repeats every 30 years. For North American passenger vehicles, a letter in
         * position 7 marks the 2010-2039 cycle and a digit the 1980-2009 cycle.
         */
        fun modelYear(vin: String): Int? {
            val idx = YEAR_CODES.indexOf(vin[9])
            if (idx < 0) return null
            val base = if (vin[6].isLetter()) 2010 else 1980
            return base + idx
        }
    }
}
