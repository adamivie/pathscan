package com.pathscan.core

import kotlin.math.abs

/** One odometer value read from a source (a module, or the standardized OBD PID), in kilometres. */
data class OdometerReading(val source: String, val km: Double, val origin: String) {
    fun miles(): Double = km * 0.621371
}

/** A previously stored reading for the same source, for the over-time rollback check. */
data class OdometerHistory(val source: String, val km: Double, val epochMillis: Long)

enum class OdometerVerdict { CONSISTENT, DISCREPANCY, LIKELY_TAMPERED, NO_DATA }

data class OdometerReport(
    val readings: List<OdometerReading>,
    val verdict: OdometerVerdict,
    /** The widest gap between any two current readings, in km. */
    val spreadKm: Double,
    /** Sources whose current reading is below the highest by more than the tolerance. */
    val lowSources: List<String>,
    /** Sources whose reading decreased versus a stored earlier reading (hard rollback signal). */
    val decreasedSources: List<String>,
    val summary: String,
)

object Odometer {
    /** Standardized SAE J1979 odometer (mode 01 PID A6): 4 bytes, 0.1 km per count. */
    fun decodePidA6(bytes: IntArray): Double? {
        if (bytes.size < 4) return null
        var v = 0L
        for (i in 0 until 4) v = (v shl 8) or (bytes[i].toLong() and 0xFF)
        return v / 10.0
    }

    /**
     * Compares odometer readings from several sources and against stored history.
     *
     * Different modules update at different resolutions, so small gaps are normal; the tolerance
     * ([toleranceKm], default ~160 km / 100 mi) sets what counts as a real discrepancy. A spread
     * beyond [tamperKm] (default 1609 km / 1000 mi), or any source reading lower than a stored
     * earlier value, is treated as likely tampering. All numbers are reported so a person judges.
     */
    fun compare(
        readings: List<OdometerReading>,
        history: List<OdometerHistory> = emptyList(),
        toleranceKm: Double = 160.0,
        tamperKm: Double = 1609.0,
    ): OdometerReport {
        if (readings.isEmpty()) {
            return OdometerReport(emptyList(), OdometerVerdict.NO_DATA, 0.0, emptyList(), emptyList(), "No odometer source responded.")
        }
        val maxKm = readings.maxOf { it.km }
        val minKm = readings.minOf { it.km }
        val spread = maxKm - minKm
        val low = readings.filter { maxKm - it.km > toleranceKm }.map { it.source }

        // Over-time: a current reading below the most recent stored reading for the same source.
        val lastBySource = history.groupBy { it.source }.mapValues { (_, h) -> h.maxByOrNull { it.epochMillis }!! }
        val decreased = readings.filter { r -> lastBySource[r.source]?.let { r.km < it.km - 1.0 } == true }.map { it.source }

        val verdict = when {
            decreased.isNotEmpty() || spread > tamperKm -> OdometerVerdict.LIKELY_TAMPERED
            spread > toleranceKm -> OdometerVerdict.DISCREPANCY
            else -> OdometerVerdict.CONSISTENT
        }
        val summary = when (verdict) {
            OdometerVerdict.CONSISTENT -> "All sources agree within ${fmtKm(toleranceKm)}."
            OdometerVerdict.DISCREPANCY -> "Sources differ by ${fmtKm(spread)}. Worth a closer look."
            OdometerVerdict.LIKELY_TAMPERED -> buildString {
                if (decreased.isNotEmpty()) append("A reading dropped since last check (${decreased.joinToString()}). ")
                if (spread > tamperKm) append("Sources differ by ${fmtKm(spread)}. ")
                append("This is a strong sign of odometer tampering.")
            }.trim()
            OdometerVerdict.NO_DATA -> "No odometer source responded."
        }
        return OdometerReport(readings.sortedByDescending { it.km }, verdict, spread, low, decreased, summary)
    }

    private fun fmtKm(km: Double): String = "%,.0f km (%,.0f mi)".format(km, km * 0.621371)

    fun approxEqual(a: Double, b: Double, eps: Double = 0.05): Boolean = abs(a - b) < eps
}
