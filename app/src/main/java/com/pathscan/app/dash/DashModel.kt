package com.pathscan.app.dash

import com.pathscan.core.Pid
import com.pathscan.core.Pids
import java.util.UUID
import kotlin.math.abs

/**
 * Something a dashboard widget can show: an OBD-II PID, the adapter's battery voltage, or the
 * check-engine lamp. All values are stored in metric units; [display] converts for the UI.
 */
data class Metric(
    val key: Int,
    val name: String,
    val short: String,
    val unit: String,
    val pid: Pid?,
    val defaults: Range,
    private val imperialUnit: String? = null,
    private val toImperial: ((Double) -> Double)? = null,
) {
    val isLamp: Boolean get() = key == Metrics.MIL

    fun unit(imperial: Boolean): String = if (imperial && imperialUnit != null) imperialUnit else unit

    fun display(metric: Double, imperial: Boolean): Double =
        if (imperial && toImperial != null) toImperial.invoke(metric) else metric

    /** Inverse of [display]; every conversion used here is linear, so two points define it. */
    fun fromDisplay(value: Double, imperial: Boolean): Double {
        val f = toImperial
        if (!imperial || f == null) return value
        val b = f(0.0)
        val a = f(1.0) - b
        return (value - b) / a
    }

    /** Decimal places that suit the display range. */
    fun decimals(min: Double, max: Double): Int {
        val span = abs(max - min)
        return when {
            span >= 200 -> 0
            span >= 20 -> if (unit == "V") 1 else 0
            span >= 2 -> 1
            else -> 2
        }
    }
}

/** Display range and thresholds in metric units. Null threshold = off. */
data class Range(
    val min: Double,
    val max: Double,
    val warnHigh: Double? = null,
    val critHigh: Double? = null,
    val warnLow: Double? = null,
    val critLow: Double? = null,
)

object Metrics {
    const val ADAPTER_VOLTAGE = 0x1000
    const val MIL = 0x1001

    private fun pidMetric(id: Int, short: String, range: Range): Metric? {
        val pid = Pids.get(id) ?: return null
        return Metric(id, pid.name, short, pid.unit, pid, range, pid.imperial?.first, pid.imperial?.second)
    }

    private val trims = Range(-25.0, 25.0, warnHigh = 10.0, critHigh = 20.0, warnLow = -10.0, critLow = -20.0)
    private val o2 = Range(0.0, 1.1)
    private val pct = Range(0.0, 100.0)

    val all: List<Metric> = listOfNotNull(
        pidMetric(0x0C, "RPM", Range(0.0, 7000.0, warnHigh = 6000.0, critHigh = 6500.0)),
        pidMetric(0x0D, "SPEED", Range(0.0, 200.0)),
        pidMetric(0x05, "COOLANT", Range(40.0, 130.0, warnHigh = 105.0, critHigh = 115.0)),
        pidMetric(0x0F, "INTAKE AIR", Range(-20.0, 80.0, warnHigh = 60.0)),
        pidMetric(0x46, "AMBIENT", Range(-30.0, 50.0)),
        pidMetric(0x04, "LOAD", pct),
        pidMetric(0x43, "ABS LOAD", pct),
        pidMetric(0x11, "THROTTLE", pct),
        pidMetric(0x45, "REL THROTTLE", pct),
        pidMetric(0x47, "THROTTLE B", pct),
        pidMetric(0x49, "PEDAL D", pct),
        pidMetric(0x4A, "PEDAL E", pct),
        pidMetric(0x4C, "THROTTLE CMD", pct),
        pidMetric(0x10, "MAF", Range(0.0, 200.0)),
        pidMetric(0x0B, "MAP", Range(0.0, 110.0)),
        pidMetric(0x33, "BARO", Range(60.0, 110.0)),
        pidMetric(0x0E, "TIMING", Range(-10.0, 50.0)),
        pidMetric(0x06, "STFT B1", trims),
        pidMetric(0x07, "LTFT B1", trims),
        pidMetric(0x08, "STFT B2", trims),
        pidMetric(0x09, "LTFT B2", trims),
        pidMetric(0x14, "O2 B1S1", o2),
        pidMetric(0x15, "O2 B1S2", o2),
        pidMetric(0x16, "O2 B1S3", o2),
        pidMetric(0x17, "O2 B1S4", o2),
        pidMetric(0x18, "O2 B2S1", o2),
        pidMetric(0x19, "O2 B2S2", o2),
        pidMetric(0x1A, "O2 B2S3", o2),
        pidMetric(0x1B, "O2 B2S4", o2),
        pidMetric(0x0A, "FUEL PRESS", Range(0.0, 765.0)),
        pidMetric(0x2F, "FUEL LEVEL", Range(0.0, 100.0, warnLow = 15.0, critLow = 8.0)),
        pidMetric(0x42, "ECU VOLTS", Range(10.0, 16.0, warnHigh = 14.8, critHigh = 15.2, warnLow = 12.2, critLow = 11.8)),
        pidMetric(0x3C, "CAT B1", Range(0.0, 1000.0, warnHigh = 850.0, critHigh = 950.0)),
        pidMetric(0x3D, "CAT B2", Range(0.0, 1000.0, warnHigh = 850.0, critHigh = 950.0)),
        pidMetric(0x2C, "EGR CMD", pct),
        pidMetric(0x2E, "EVAP PURGE", pct),
        pidMetric(0x44, "LAMBDA", Range(0.5, 1.5)),
        pidMetric(0x1F, "RUN TIME", Range(0.0, 3600.0)),
        pidMetric(0x21, "MIL DIST", Range(0.0, 1000.0)),
        pidMetric(0x31, "DIST CLEARED", Range(0.0, 1000.0)),
        pidMetric(0x30, "WARM-UPS", Range(0.0, 255.0)),
        Metric(
            ADAPTER_VOLTAGE, "Battery voltage (adapter)", "BATTERY", "V", null,
            Range(10.0, 16.0, warnHigh = 14.8, critHigh = 15.2, warnLow = 12.2, critLow = 11.8),
        ),
        Metric(MIL, "Check-engine light", "CHECK ENGINE", "", null, Range(0.0, 1.0, warnHigh = 0.5)),
    )

    private val byKey = all.associateBy { it.key }

    fun get(key: Int): Metric? = byKey[key]
}

enum class Level { NORMAL, WARNING, CRITICAL }

data class Status(val level: Level, val word: String)

enum class WidgetType(val label: String) {
    DIAL("Dial"),
    RING("Ring"),
    BAR("Bar"),
    LED("LED bar"),
    DIGITAL("Digital"),
    CHART("Chart"),
    LAMP("Lamp"),
}

/** One widget on a dashboard page. Ranges and thresholds are metric; null threshold = off. */
data class WidgetSpec(
    val id: String = UUID.randomUUID().toString(),
    val key: Int,
    val type: WidgetType,
    val wide: Boolean = false,
    val min: Double,
    val max: Double,
    val warnHigh: Double? = null,
    val critHigh: Double? = null,
    val warnLow: Double? = null,
    val critLow: Double? = null,
    val label: String? = null,
    val windowSec: Int = 60,
    /** Gradient override by name; null follows the theme. */
    val gradient: String? = null,
) {
    fun status(value: Double, metric: Metric): Status {
        if (metric.isLamp) {
            return if (value >= 0.5) Status(Level.WARNING, "ON") else Status(Level.NORMAL, "OFF")
        }
        val temp = metric.unit == "°C"
        return when {
            critHigh != null && value >= critHigh -> Status(Level.CRITICAL, if (temp) "HOT" else "HIGH")
            critLow != null && value <= critLow -> Status(Level.CRITICAL, if (temp) "COLD" else "LOW")
            warnHigh != null && value >= warnHigh -> Status(Level.WARNING, if (temp) "WARM" else "HIGH")
            warnLow != null && value <= warnLow -> Status(Level.WARNING, if (temp) "COOL" else "LOW")
            else -> Status(Level.NORMAL, "OK")
        }
    }

    /** Level for an arbitrary scale value (used to color zones and LED segments). */
    fun levelAt(value: Double): Level = when {
        (critHigh != null && value >= critHigh) || (critLow != null && value <= critLow) -> Level.CRITICAL
        (warnHigh != null && value >= warnHigh) || (warnLow != null && value <= warnLow) -> Level.WARNING
        else -> Level.NORMAL
    }

    val hasThresholds: Boolean get() = listOf(warnHigh, critHigh, warnLow, critLow).any { it != null }

    companion object {
        fun forMetric(metric: Metric, type: WidgetType, wide: Boolean = false): WidgetSpec {
            val r = metric.defaults
            return WidgetSpec(
                key = metric.key, type = if (metric.isLamp) WidgetType.LAMP else type, wide = wide,
                min = r.min, max = r.max, warnHigh = r.warnHigh, critHigh = r.critHigh, warnLow = r.warnLow, critLow = r.critLow,
            )
        }
    }
}

data class DashPage(val id: String = UUID.randomUUID().toString(), val name: String, val widgets: List<WidgetSpec>)

object DashPresets {
    private fun w(key: Int, type: WidgetType, wide: Boolean = false): WidgetSpec? =
        Metrics.get(key)?.let { WidgetSpec.forMetric(it, type, wide) }

    fun cluster() = DashPage(
        name = "Cluster",
        widgets = listOfNotNull(
            w(0x0C, WidgetType.DIAL), w(0x0D, WidgetType.DIAL),
            w(0x05, WidgetType.RING), w(Metrics.ADAPTER_VOLTAGE, WidgetType.DIGITAL),
            w(Metrics.MIL, WidgetType.LAMP), w(0x05, WidgetType.LAMP),
            w(0x04, WidgetType.LED, wide = true),
            w(0x11, WidgetType.BAR, wide = true),
        ),
    )

    fun fuel() = DashPage(
        name = "Fuel trims",
        widgets = listOfNotNull(
            w(0x06, WidgetType.BAR), w(0x08, WidgetType.BAR),
            w(0x07, WidgetType.BAR), w(0x09, WidgetType.BAR),
            w(0x10, WidgetType.CHART, wide = true),
            w(0x14, WidgetType.CHART), w(0x18, WidgetType.CHART),
        ),
    )

    fun temps() = DashPage(
        name = "Temps",
        widgets = listOfNotNull(
            w(0x05, WidgetType.RING), w(0x0F, WidgetType.RING),
            w(0x05, WidgetType.CHART, wide = true),
            w(0x0E, WidgetType.DIGITAL), w(0x42, WidgetType.DIGITAL),
        ),
    )

    fun blank(name: String = "New page") = DashPage(name = name, widgets = emptyList())

    fun defaults(): List<DashPage> = listOf(cluster(), fuel(), temps())

    val templates: List<Pair<String, () -> DashPage>> = listOf(
        "Cluster" to ::cluster, "Fuel trims" to ::fuel, "Temps" to ::temps, "Blank" to { blank() },
    )
}
