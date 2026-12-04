package com.pathscan.app

import android.content.Context
import androidx.core.content.edit
import com.pathscan.app.dash.DashPage
import com.pathscan.app.dash.DashPresets
import com.pathscan.app.dash.WidgetSpec
import com.pathscan.app.dash.WidgetType
import com.pathscan.app.ui.AppStyle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists the look and the dashboards as JSON in private preferences. Unknown or damaged
 * values fall back to defaults field by field, so a bad entry never loses the rest.
 */
class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("pathscan", Context.MODE_PRIVATE)

    private val _style = MutableStateFlow(loadStyle())
    val style: StateFlow<AppStyle> = _style.asStateFlow()

    private val _behavior = MutableStateFlow(loadBehavior())
    val behavior: StateFlow<Behavior> = _behavior.asStateFlow()

    private val _pages = MutableStateFlow(loadPages())
    val pages: StateFlow<List<DashPage>> = _pages.asStateFlow()

    fun updateStyle(transform: (AppStyle) -> AppStyle) {
        val next = transform(_style.value)
        _style.value = next
        prefs.edit { putString(KEY_STYLE, styleToJson(next).toString()) }
    }

    fun updateBehavior(transform: (Behavior) -> Behavior) {
        val next = transform(_behavior.value)
        _behavior.value = next
        prefs.edit { putString(KEY_BEHAVIOR, behaviorToJson(next).toString()) }
    }

    /** Online VIN lookup results, kept per VIN so the lookup is not repeated. */
    fun saveVehicleDetails(d: ScannerController.VehicleDetails) {
        val o = JSONObject().apply {
            put("vin", d.vin)
            put("fields", JSONArray().apply { d.fields.forEach { (k, v) -> put(JSONArray().put(k).put(v)) } })
        }
        prefs.edit { putString("vin.${d.vin}", o.toString()) }
    }

    fun odometerHistory(vin: String): List<com.pathscan.core.OdometerHistory> {
        val raw = prefs.getString("odo.$vin", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                com.pathscan.core.OdometerHistory(o.getString("src"), o.getDouble("km"), o.getLong("t"))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun addOdometerHistory(vin: String, readings: List<com.pathscan.core.OdometerReading>) {
        if (readings.isEmpty()) return
        val now = System.currentTimeMillis()
        val arr = JSONArray(prefs.getString("odo.$vin", "[]"))
        readings.forEach { r ->
            arr.put(JSONObject().apply { put("src", r.source); put("km", r.km); put("t", now) })
        }
        // Keep the list bounded.
        val trimmed = JSONArray()
        val start = (arr.length() - 200).coerceAtLeast(0)
        for (i in start until arr.length()) trimmed.put(arr.get(i))
        prefs.edit { putString("odo.$vin", trimmed.toString()) }
    }

    fun vehicleDetails(vin: String): ScannerController.VehicleDetails? {
        val raw = prefs.getString("vin.$vin", null) ?: return null
        return try {
            val arr = JSONObject(raw).getJSONArray("fields")
            ScannerController.VehicleDetails(vin, (0 until arr.length()).map { arr.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } })
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Remembers which modules a vehicle has, keyed by VIN, so the slow discovery sweep is not
     * repeated on every connect. Only the fixed topology is stored (bus, address, how to talk to
     * it, its identity labels) — never fault codes, which are read fresh. A module with no VIN is
     * not remembered.
     */
    fun saveModules(vin: String, modules: List<com.pathscan.core.ModuleScanner.Module>) {
        if (vin.isBlank()) return
        val arr = JSONArray()
        modules.forEach { m ->
            arr.put(JSONObject().apply {
                put("bus", m.bus.name)
                put("address", m.address)
                m.responseId?.let { put("resp", it) }
                put("init", m.initMethod)
                m.identification?.let { put("ident", it) }
                m.make?.let { put("make", it) }
                put("canBus", m.canBus.name)
                put("nissan", m.nissanSession)
                m.dtcService?.let { put("dtcSvc", it.name) }
                val ids = m.config?.identity.orEmpty()
                if (ids.isNotEmpty()) put("identity", JSONArray().apply {
                    ids.forEach { put(JSONObject().apply { put("did", it.did); put("name", it.name); put("decoded", it.decoded); put("std", it.standard) }) }
                })
            })
        }
        prefs.edit { putString("modules.$vin", arr.toString()) }
    }

    /** The remembered modules for [vin] (topology only, faults empty), or empty if none stored. */
    fun savedModules(vin: String): List<com.pathscan.core.ModuleScanner.Module> {
        val raw = prefs.getString("modules.$vin", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val bus = enumOrNull<com.pathscan.core.ModuleScanner.Bus>(o.optString("bus")) ?: return@mapNotNull null
                val identity = o.optJSONArray("identity")?.let { ia ->
                    (0 until ia.length()).map { j ->
                        val d = ia.getJSONObject(j)
                        com.pathscan.core.DidValue(d.getInt("did"), d.getString("name"), IntArray(0), d.getString("decoded"), d.optBoolean("std", true))
                    }
                }.orEmpty()
                com.pathscan.core.ModuleScanner.Module(
                    bus = bus,
                    address = o.getInt("address"),
                    responseId = if (o.has("resp")) o.getInt("resp") else null,
                    initMethod = o.optString("init", "ISO-TP"),
                    identification = o.optString("ident").ifBlank { null },
                    dtcs = emptyList(),
                    dtcNote = "not read yet (remembered module)",
                    dtcService = enumOrNull<com.pathscan.core.ModuleScanner.DtcService>(o.optString("dtcSvc")),
                    nissanSession = o.optBoolean("nissan", false),
                    make = o.optString("make").ifBlank { null },
                    canBus = enumOr(o.optString("canBus"), com.pathscan.core.CanBus.HS),
                    config = if (identity.isEmpty()) null else com.pathscan.core.VehicleConfig(identity, emptyMap()),
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun forgetModules(vin: String) = prefs.edit { remove("modules.$vin") }

    fun updatePages(transform: (List<DashPage>) -> List<DashPage>) {
        val next = transform(_pages.value)
        _pages.value = next
        prefs.edit { putString(KEY_PAGES, pagesToJson(next).toString()) }
    }

    // ---------------------------------------------------------------- style

    private fun loadStyle(): AppStyle {
        val raw = prefs.getString(KEY_STYLE, null) ?: return AppStyle()
        return try {
            val o = JSONObject(raw)
            val d = AppStyle()
            AppStyle(
                backdrop = enumOr(o.optString("backdrop"), d.backdrop),
                accentArgb = o.optLong("accent", d.accentArgb),
                gradient = enumOr(o.optString("gradient"), d.gradient),
                glow = o.optDouble("glow", d.glow.toDouble()).toFloat().coerceIn(0f, 1f),
                glass = o.optDouble("glass", d.glass.toDouble()).toFloat().coerceIn(0.3f, 1f),
                cornerRadius = o.optInt("corner", d.cornerRadius).coerceIn(0, 32),
                animations = o.optBoolean("animations", d.animations),
                needleSweep = o.optBoolean("needleSweep", d.needleSweep),
                showPeak = o.optBoolean("showPeak", d.showPeak),
                imperial = o.optBoolean("imperial", d.imperial),
                uiFont = enumOr(o.optString("uiFont"), d.uiFont),
                numberFont = enumOr(o.optString("numberFont"), d.numberFont),
            )
        } catch (e: Exception) {
            AppStyle()
        }
    }

    private fun styleToJson(s: AppStyle) = JSONObject().apply {
        put("backdrop", s.backdrop.name)
        put("accent", s.accentArgb)
        put("gradient", s.gradient.name)
        put("glow", s.glow.toDouble())
        put("glass", s.glass.toDouble())
        put("corner", s.cornerRadius)
        put("animations", s.animations)
        put("needleSweep", s.needleSweep)
        put("showPeak", s.showPeak)
        put("imperial", s.imperial)
        put("uiFont", s.uiFont.name)
        put("numberFont", s.numberFont.name)
    }

    // ---------------------------------------------------------------- behavior

    private fun loadBehavior(): Behavior {
        val raw = prefs.getString(KEY_BEHAVIOR, null) ?: return Behavior()
        return try {
            val o = JSONObject(raw)
            val d = Behavior()
            Behavior(
                autoConnect = o.optBoolean("autoConnect", d.autoConnect),
                autoReconnect = o.optBoolean("autoReconnect", d.autoReconnect),
                autoStartLive = o.optBoolean("autoStartLive", d.autoStartLive),
                vibrateOnCritical = o.optBoolean("vibrate", d.vibrateOnCritical),
                activeMode = o.optBoolean("activeMode", d.activeMode),
                rememberModules = o.optBoolean("rememberModules", d.rememberModules),
                advancedAsBuilt = o.optBoolean("advancedAsBuilt", d.advancedAsBuilt),
                lastAdapterAddress = o.optString("lastAddress").ifBlank { null },
                lastAdapterName = o.optString("lastName").ifBlank { null },
            )
        } catch (e: Exception) {
            Behavior()
        }
    }

    private fun behaviorToJson(b: Behavior) = JSONObject().apply {
        put("autoConnect", b.autoConnect)
        put("autoReconnect", b.autoReconnect)
        put("autoStartLive", b.autoStartLive)
        put("vibrate", b.vibrateOnCritical)
        put("activeMode", b.activeMode)
        put("rememberModules", b.rememberModules)
        put("advancedAsBuilt", b.advancedAsBuilt)
        b.lastAdapterAddress?.let { put("lastAddress", it) }
        b.lastAdapterName?.let { put("lastName", it) }
    }

    // ---------------------------------------------------------------- dashboards

    private fun loadPages(): List<DashPage> {
        val raw = prefs.getString(KEY_PAGES, null) ?: return DashPresets.defaults()
        return try {
            val arr = JSONArray(raw)
            val pages = (0 until arr.length()).mapNotNull { i -> pageFrom(arr.getJSONObject(i)) }
            pages.ifEmpty { DashPresets.defaults() }
        } catch (e: Exception) {
            DashPresets.defaults()
        }
    }

    private fun pageFrom(o: JSONObject): DashPage? {
        val widgets = o.optJSONArray("widgets") ?: JSONArray()
        return DashPage(
            id = o.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
            name = o.optString("name", "Page"),
            widgets = (0 until widgets.length()).mapNotNull { widgetFrom(widgets.optJSONObject(it)) },
        )
    }

    private fun widgetFrom(o: JSONObject?): WidgetSpec? {
        o ?: return null
        val type = enumOrNull<WidgetType>(o.optString("type")) ?: return null
        if (!o.has("key") || !o.has("min") || !o.has("max")) return null
        return WidgetSpec(
            id = o.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
            key = o.getInt("key"),
            type = type,
            wide = o.optBoolean("wide", false),
            min = o.getDouble("min"),
            max = o.getDouble("max"),
            warnHigh = o.optNullableDouble("warnHigh"),
            critHigh = o.optNullableDouble("critHigh"),
            warnLow = o.optNullableDouble("warnLow"),
            critLow = o.optNullableDouble("critLow"),
            label = o.optString("label").ifBlank { null },
            windowSec = o.optInt("window", 60).coerceIn(10, 600),
            gradient = o.optString("gradient").ifBlank { null },
        )
    }

    private fun pagesToJson(pages: List<DashPage>) = JSONArray().apply {
        pages.forEach { p ->
            put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put(
                        "widgets",
                        JSONArray().apply {
                            p.widgets.forEach { w ->
                                put(
                                    JSONObject().apply {
                                        put("id", w.id)
                                        put("key", w.key)
                                        put("type", w.type.name)
                                        put("wide", w.wide)
                                        put("min", w.min)
                                        put("max", w.max)
                                        w.warnHigh?.let { put("warnHigh", it) }
                                        w.critHigh?.let { put("critHigh", it) }
                                        w.warnLow?.let { put("warnLow", it) }
                                        w.critLow?.let { put("critLow", it) }
                                        w.label?.let { put("label", it) }
                                        put("window", w.windowSec)
                                        w.gradient?.let { put("gradient", it) }
                                    },
                                )
                            }
                        },
                    )
                },
            )
        }
    }

    companion object {
        private const val KEY_STYLE = "style.v1"
        private const val KEY_PAGES = "dash.v1"
        private const val KEY_BEHAVIOR = "behavior.v1"

        private inline fun <reified E : Enum<E>> enumOr(name: String?, fallback: E): E =
            enumOrNull<E>(name) ?: fallback

        private inline fun <reified E : Enum<E>> enumOrNull(name: String?): E? =
            enumValues<E>().firstOrNull { it.name == name }

        private fun JSONObject.optNullableDouble(key: String): Double? =
            if (has(key) && !isNull(key)) optDouble(key).takeIf { !it.isNaN() } else null
    }
}

/** How the app behaves (as opposed to how it looks). */
data class Behavior(
    /** Connect to the last adapter when the app opens. */
    val autoConnect: Boolean = true,
    /** Try to reconnect if the adapter link drops unexpectedly. */
    val autoReconnect: Boolean = true,
    /** Start live data when the Dash is shown and the vehicle is connected. */
    val autoStartLive: Boolean = true,
    /** Vibrate when a dashboard value enters its critical range. */
    val vibrateOnCritical: Boolean = true,
    /** Opt-in: allow bidirectional writes/actuation (config edits, output tests, routines). */
    val activeMode: Boolean = false,
    /** Remember each vehicle's module list by VIN and reload it on connect instead of rescanning. */
    val rememberModules: Boolean = true,
    /**
     * Show the advanced as-built decoding that only works after importing a JSON definition —
     * HVAC live, stored PATS status, and the "Decode configuration" block labeling. Off by default
     * so normal users aren't shown panes that stay empty until they source and import a definition.
     */
    val advancedAsBuilt: Boolean = false,
    val lastAdapterAddress: String? = null,
    val lastAdapterName: String? = null,
)
