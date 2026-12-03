package com.pathscan.core

/**
 * Combines the Ford GPS broadcast messages (decoded from a DBC) into a usable position fix.
 *
 * GPS_Data_Nav_1 (0x465) carries latitude/longitude as degrees + whole minutes + decimal minutes,
 * with N/S and E/W hemisphere flags. GPS_Data_Nav_2 (0x466) carries UTC time, PDOP (fix quality),
 * a 16-point compass direction and a GPS-fault bit. Read-only — PathScan only interprets frames the
 * passive monitor already heard; it never transmits and never stores or sends the position.
 *
 * NOTE: the degree-field encoding in the community DBC is not fully pinned down, so the combined
 * lat/lon is EXPERIMENTAL until validated against a known location. The raw decoded fields are kept
 * in [GpsFix.raw] so the pieces are always visible even if the combine needs correcting.
 */
data class GpsFix(
    val latitude: Double?,
    val longitude: Double?,
    val pdop: Double?,
    val compass: String?,
    val utc: String?,
    val fault: Boolean,
    /** Every decoded GPS field (name -> formatted value), for display and validation. */
    val raw: List<Pair<String, String>>,
) {
    /** True when a latitude/longitude was computed and isn't the null-island 0,0. */
    val hasPosition: Boolean get() = latitude != null && longitude != null && !(latitude == 0.0 && longitude == 0.0)
}

object Gps {
    const val NAV1 = 0x465
    const val NAV2 = 0x466

    private val COMPASS_16 = listOf(
        "N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
        "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW",
    )

    /**
     * Combines decoded signal maps from messages 0x465 ([nav1]) and 0x466 ([nav2]). Returns null if
     * neither message has been seen. Latitude is negative in the southern hemisphere; longitude is
     * negative in the west (standard convention).
     */
    fun combine(nav1: Map<String, Double>?, nav2: Map<String, Double>?): GpsFix? {
        if (nav1 == null && nav2 == null) return null
        val raw = ArrayList<Pair<String, String>>()
        nav1?.forEach { (k, v) -> raw += k to fmt(v) }
        nav2?.forEach { (k, v) -> raw += k to fmt(v) }

        var latitude: Double? = null
        var longitude: Double? = null
        if (nav1 != null) {
            val latDeg = nav1["GPS_Latitude_Degrees"]
            val lonDeg = nav1["GPS_Longitude_Degrees"]
            if (latDeg != null) {
                val minutes = (nav1["GPS_Latitude_Minutes"] ?: 0.0) + (nav1["GPS_Latitude_Min_dec"] ?: 0.0)
                val mag = Math.abs(latDeg) + minutes / 60.0
                val south = (nav1["GpsHsphLattSth_D_Actl"] ?: 0.0) != 0.0
                latitude = if (south) -mag else mag
            }
            if (lonDeg != null) {
                val minutes = (nav1["GPS_Longitude_Minutes"] ?: 0.0) + (nav1["GPS_Longitude_Min_dec"] ?: 0.0)
                val mag = Math.abs(lonDeg) + minutes / 60.0
                val east = (nav1["GpsHsphLongEast_D_Actl"] ?: 0.0) != 0.0
                longitude = if (east) mag else -mag
            }
        }

        val pdop = nav2?.get("GPS_Pdop")
        val compass = nav2?.get("GPS_Compass_direction")?.let { COMPASS_16.getOrNull(it.toInt() and 0x0F) }
        val fault = (nav2?.get("Gps_B_Falt") ?: 0.0) != 0.0
        val utc = nav2?.let { utcString(it) }

        return GpsFix(latitude, longitude, pdop, compass, utc, fault, raw)
    }

    private fun utcString(n: Map<String, Double>): String? {
        val y = n["GpsUtcYr_No_Actl"]?.toInt() ?: return null
        val mo = n["GpsUtcMnth_No_Actl"]?.toInt() ?: return null
        val d = n["GpsUtcDay_No_Actl"]?.toInt() ?: return null
        val h = n["GPS_UTC_hours"]?.toInt() ?: 0
        val mi = n["GPS_UTC_minutes"]?.toInt() ?: 0
        val s = n["GPS_UTC_seconds"]?.toInt() ?: 0
        // Year field is a 5-bit value already offset by +1; interpret as 2000+.
        return "%04d-%02d-%02d %02d:%02d:%02dZ".format(2000 + y, mo, d, h, mi, s)
    }

    private fun fmt(v: Double): String =
        if (v == Math.rint(v)) "%.0f".format(v) else "%.4f".format(v).trimEnd('0').trimEnd('.')
}
