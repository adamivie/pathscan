package com.pathscan.core

import kotlin.math.roundToInt

/**
 * SAE J1979 mode 01/02 parameters with their standard scaling. Only parameters a 2000s
 * gasoline vehicle is likely to support are listed; the app only polls what the ECU reports as
 * supported.
 */
data class Pid(
    val id: Int,
    val name: String,
    val bytes: Int,
    val unit: String,
    val decode: (IntArray) -> Double,
    /** Optional US-customary conversion (unit, function of the metric value). */
    val imperial: Pair<String, (Double) -> Double>? = null,
) {
    fun format(value: Double): String {
        val metric = "${fmt(value)} $unit".trim()
        val alt = imperial ?: return metric
        return "$metric (${fmt(alt.second(value))} ${alt.first})"
    }

    private fun fmt(v: Double): String =
        if (kotlin.math.abs(v) >= 100 || v == v.roundToInt().toDouble()) v.roundToInt().toString()
        else "%.2f".format(v).trimEnd('0').trimEnd('.')
}

object Pids {
    private val cToF: Pair<String, (Double) -> Double> = "°F" to { c -> c * 9 / 5 + 32 }
    private val kmhToMph: Pair<String, (Double) -> Double> = "mph" to { k -> k * 0.621371 }
    private val kmToMi: Pair<String, (Double) -> Double> = "mi" to { k -> k * 0.621371 }
    private val kpaToPsi: Pair<String, (Double) -> Double> = "psi" to { k -> k * 0.145038 }

    private fun trim(a: IntArray) = (a[0] - 128) * 100.0 / 128.0
    private fun pct(a: IntArray) = a[0] * 100.0 / 255.0
    private fun word(a: IntArray) = (a[0] * 256 + a[1]).toDouble()

    val all: List<Pid> = listOf(
        Pid(0x04, "Calculated engine load", 1, "%", ::pct),
        Pid(0x05, "Coolant temperature", 1, "°C", { it[0] - 40.0 }, cToF),
        Pid(0x06, "Short-term fuel trim, bank 1", 1, "%", ::trim),
        Pid(0x07, "Long-term fuel trim, bank 1", 1, "%", ::trim),
        Pid(0x08, "Short-term fuel trim, bank 2", 1, "%", ::trim),
        Pid(0x09, "Long-term fuel trim, bank 2", 1, "%", ::trim),
        Pid(0x0A, "Fuel pressure", 1, "kPa", { it[0] * 3.0 }, kpaToPsi),
        Pid(0x0B, "Intake manifold pressure", 1, "kPa", { it[0].toDouble() }, kpaToPsi),
        Pid(0x0C, "Engine RPM", 2, "rpm", { word(it) / 4.0 }),
        Pid(0x0D, "Vehicle speed", 1, "km/h", { it[0].toDouble() }, kmhToMph),
        Pid(0x0E, "Ignition timing advance", 1, "° BTDC", { it[0] / 2.0 - 64.0 }),
        Pid(0x0F, "Intake air temperature", 1, "°C", { it[0] - 40.0 }, cToF),
        Pid(0x10, "Mass air flow", 2, "g/s", { word(it) / 100.0 }),
        Pid(0x11, "Throttle position", 1, "%", ::pct),
        Pid(0x14, "O2 sensor B1S1 voltage", 2, "V", { it[0] / 200.0 }),
        Pid(0x15, "O2 sensor B1S2 voltage", 2, "V", { it[0] / 200.0 }),
        Pid(0x16, "O2 sensor B1S3 voltage", 2, "V", { it[0] / 200.0 }),
        Pid(0x17, "O2 sensor B1S4 voltage", 2, "V", { it[0] / 200.0 }),
        Pid(0x18, "O2 sensor B2S1 voltage", 2, "V", { it[0] / 200.0 }),
        Pid(0x19, "O2 sensor B2S2 voltage", 2, "V", { it[0] / 200.0 }),
        Pid(0x1A, "O2 sensor B2S3 voltage", 2, "V", { it[0] / 200.0 }),
        Pid(0x1B, "O2 sensor B2S4 voltage", 2, "V", { it[0] / 200.0 }),
        Pid(0x1F, "Run time since engine start", 2, "s", ::word),
        Pid(0x21, "Distance driven with check-engine light on", 2, "km", ::word, kmToMi),
        Pid(0x2C, "Commanded EGR", 1, "%", ::pct),
        Pid(0x2E, "Commanded evaporative purge", 1, "%", ::pct),
        Pid(0x2F, "Fuel tank level", 1, "%", ::pct),
        Pid(0x30, "Warm-ups since codes cleared", 1, "", { it[0].toDouble() }),
        Pid(0x31, "Distance since codes cleared", 2, "km", ::word, kmToMi),
        Pid(0x33, "Barometric pressure", 1, "kPa", { it[0].toDouble() }, kpaToPsi),
        Pid(0x3C, "Catalyst temperature B1S1", 2, "°C", { word(it) / 10.0 - 40.0 }, cToF),
        Pid(0x3D, "Catalyst temperature B2S1", 2, "°C", { word(it) / 10.0 - 40.0 }, cToF),
        Pid(0x42, "Control module voltage", 2, "V", { word(it) / 1000.0 }),
        Pid(0x43, "Absolute load", 2, "%", { word(it) * 100.0 / 255.0 }),
        Pid(0x44, "Commanded air-fuel equivalence ratio", 2, "λ", { word(it) / 32768.0 }),
        Pid(0x45, "Relative throttle position", 1, "%", ::pct),
        Pid(0x46, "Ambient air temperature", 1, "°C", { it[0] - 40.0 }, cToF),
        Pid(0x47, "Absolute throttle position B", 1, "%", ::pct),
        Pid(0x49, "Accelerator pedal position D", 1, "%", ::pct),
        Pid(0x4A, "Accelerator pedal position E", 1, "%", ::pct),
        Pid(0x4C, "Commanded throttle actuator", 1, "%", ::pct),
        Pid(0xA6, "Odometer", 4, "km", { a -> ((a[0].toLong() shl 24) or (a[1].toLong() shl 16) or (a[2].toLong() shl 8) or a[3].toLong()) / 10.0 }, kmToMi),
    )

    private val byId = all.associateBy { it.id }

    fun get(id: Int): Pid? = byId[id]

    /** Values typically stored in a freeze frame, in display order. */
    val freezeFrameSet: List<Int> = listOf(0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11)
}
