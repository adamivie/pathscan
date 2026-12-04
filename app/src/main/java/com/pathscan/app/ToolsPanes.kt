package com.pathscan.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pathscan.app.ScannerController.BatteryPhase
import com.pathscan.app.dash.GlowButton
import com.pathscan.app.dash.Level
import com.pathscan.app.dash.Status
import com.pathscan.app.dash.StatusPill
import com.pathscan.app.ui.GlassCard
import com.pathscan.app.ui.LocalAppStyle
import com.pathscan.app.ui.Tokens
import com.pathscan.app.ui.numberStyle
import com.pathscan.core.J1939

// ------------------------------------------------------------------------------ battery

/** Verdict for one battery reading: level for the pill, word, and a sentence of advice. */
data class BatteryVerdict(val level: Level, val word: String, val advice: String)

object BatteryRules {
    fun resting(v: Double) = when {
        v >= 12.6 -> BatteryVerdict(Level.NORMAL, "FULL", "Fully charged.")
        v >= 12.4 -> BatteryVerdict(Level.NORMAL, "OK", "About 75% charged.")
        v >= 12.2 -> BatteryVerdict(Level.WARNING, "LOW", "About half charged. Charge it, then test again.")
        else -> BatteryVerdict(Level.CRITICAL, "FLAT", "Discharged. Charge it fully and retest before judging the battery.")
    }

    fun cranking(v: Double) = when {
        v >= 10.0 -> BatteryVerdict(Level.NORMAL, "GOOD", "Holds voltage well while cranking.")
        v >= 9.6 -> BatteryVerdict(Level.WARNING, "WEAK", "Borderline under load. Check terminals; the battery may be ageing.")
        else -> BatteryVerdict(Level.CRITICAL, "FAIL", "Drops too far while cranking: weak battery or poor cable connections.")
    }

    fun charging(v: Double) = when {
        v > 14.8 -> BatteryVerdict(Level.CRITICAL, "HIGH", "Overcharging. Have the alternator's regulator checked.")
        v >= 13.5 -> BatteryVerdict(Level.NORMAL, "GOOD", "Alternator is charging normally.")
        v >= 13.0 -> BatteryVerdict(Level.WARNING, "LOW", "On the low side. Some cars with smart charging idle here; retest with headlights and blower on.")
        else -> BatteryVerdict(Level.CRITICAL, "NONE", "Not charging. Check the alternator, its belt and connections.")
    }
}

@Composable
fun BatteryPane(controller: ScannerController, modifier: Modifier) {
    val state by controller.battery.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    BatteryContent(state, busy == null || busy?.label == "Live data", controller::batteryStep, controller::resetBatteryTest, modifier)
}

@Composable
internal fun BatteryContent(
    state: ScannerController.BatteryState,
    idle: Boolean,
    onStep: (BatteryPhase) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier,
) {
    val measuring = state.phase != BatteryPhase.IDLE
    val canRun = !measuring && idle
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassCard(Modifier.fillMaxWidth()) {
            Text("Battery and charging test", style = MaterialTheme.typography.titleMedium)
            Text(
                "Measured by the adapter at the diagnostic connector, which reads slightly lower than the battery posts. " +
                    "Do the steps in order.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
            Text(
                state.current?.let { "%.2f V".format(it) } ?: "— V",
                style = numberStyle().copy(fontSize = 48.sp, color = Tokens.TextPrimary),
            )
            if (state.trace.size > 1) VoltageTrace(state.trace)
        }
        BatteryStep(
            "1. Resting voltage", "Engine off for a few minutes, lights off. Measures for 3 seconds.",
            state.resting?.let { it to BatteryRules.resting(it) },
            running = state.phase == BatteryPhase.RESTING, enabled = canRun,
        ) { onStep(BatteryPhase.RESTING) }
        BatteryStep(
            "2. Cranking voltage", "Tap Measure, then start the engine within 15 seconds. Keeps the lowest reading.",
            state.crankMin?.let { it to BatteryRules.cranking(it) },
            running = state.phase == BatteryPhase.CRANKING, enabled = canRun,
        ) { onStep(BatteryPhase.CRANKING) }
        BatteryStep(
            "3. Charging voltage", "Engine idling. Measures for 5 seconds.",
            state.charging?.let { it to BatteryRules.charging(it) },
            running = state.phase == BatteryPhase.CHARGING, enabled = canRun,
        ) { onStep(BatteryPhase.CHARGING) }
        OutlinedButton(onClick = onReset, enabled = !measuring) { Text("Start over") }
    }
}

@Composable
private fun BatteryStep(
    title: String,
    how: String,
    result: Pair<Double, BatteryVerdict>?,
    running: Boolean,
    enabled: Boolean,
    onMeasure: () -> Unit,
) {
    GlassCard(Modifier.fillMaxWidth(), highlight = result?.second?.level?.takeIf { it != Level.NORMAL }?.let { if (it == Level.WARNING) Tokens.Warning else Tokens.Critical }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(how, style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary)
            }
            GlowButton(if (running) "Measuring…" else if (result != null) "Again" else "Measure", enabled = enabled, onClick = onMeasure)
        }
        if (result != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("%.2f V".format(result.first), style = numberStyle().copy(fontSize = 26.sp, color = Tokens.TextPrimary))
                StatusPill(Status(result.second.level, result.second.word))
            }
            Text(result.second.advice, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun VoltageTrace(trace: List<Pair<Long, Double>>) {
    val accent = LocalAppStyle.current.accent
    Canvas(Modifier.fillMaxWidth().height(60.dp)) {
        val lo = trace.minOf { it.second } - 0.2
        val hi = trace.maxOf { it.second } + 0.2
        val t1 = trace.last().first.coerceAtLeast(1)
        val path = Path()
        trace.forEachIndexed { i, (t, v) ->
            val x = t.toFloat() / t1 * size.width
            val y = (size.height - (v - lo) / (hi - lo) * size.height).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawLine(Tokens.Grid, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f)
        drawPath(path, accent, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
    }
}

// ------------------------------------------------------------------------------ J1939

@Composable
fun HeavyDutyPane(controller: ScannerController, modifier: Modifier) {
    val results by controller.j1939.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassCard(Modifier.fillMaxWidth()) {
            Text("Heavy-duty (SAE J1939)", style = MaterialTheme.typography.titleMedium)
            Text(
                "For trucks, buses, RVs and equipment that use J1939. Listens for the active-fault messages (DM1) " +
                    "that controllers broadcast on their own; nothing is sent. Most trucks use a 9-pin round connector, " +
                    "which needs a 9-pin to OBD adapter cable.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
            GlowButton("Listen for faults (10 s)", enabled = busy == null || busy?.label == "Live data", onClick = { controller.listenJ1939() })
        }
        results?.let { list ->
            if (list.isEmpty()) Text("No fault messages heard.", style = MaterialTheme.typography.bodyMedium)
            list.forEach { d ->
                GlassCard(Modifier.fillMaxWidth(), highlight = if (d.faults.isNotEmpty()) Tokens.Warning else null) {
                    Text(J1939.sourceName(d.source).replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (d.lampsOn.isEmpty()) "No warning lamps requested" else "Lamps on: " + d.lampsOn.joinToString { it.label },
                        style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
                    )
                    if (d.faults.isEmpty()) Text("No active faults")
                    d.faults.forEach { f ->
                        Column(Modifier.padding(vertical = 4.dp)) {
                            Text(f.code, fontWeight = FontWeight.Bold)
                            Text("${f.fmiText} · seen ${f.occurrences} time(s)", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------ HVAC live

@Composable
fun HvacPane(controller: ScannerController, modifier: Modifier) {
    val state by controller.hvac.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    val canStart = state.running || busy == null || busy?.label == "Live data"
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassCard(Modifier.fillMaxWidth()) {
            Text("Climate / HVAC live", style = MaterialTheme.typography.titleMedium)
            Text(
                "Streams the climate module's live values — cabin and vent temperatures, blower, blend-door and mode " +
                    "positions — reading only the fields your imported definition marks for the HVAC module. Read-only. " +
                    "There's no standard PID for these, so a definition is required: scan modules first, then on the " +
                    "Modules screen import a definition — a small JSON decode map (.json), not the .ab and not a service " +
                    "manual — that marks the climate module's live fields.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
            GlowButton(
                if (state.running) "Stop" else "Start live",
                enabled = canStart,
                onClick = { if (state.running) controller.stopHvac() else controller.startHvac() },
            )
        }
        if (state.moduleLabel != null) {
            GlassCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(state.moduleLabel!!, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    if (state.running) StatusPill(Status(Level.NORMAL, "LIVE"))
                }
                if (state.fields.isEmpty()) {
                    Text(
                        if (state.running) "Waiting for the first response…" else "No HVAC fields answered.",
                        style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
                    )
                }
                state.fields.forEach { ReadFieldRow(it) }
            }
        }
    }
}

// ------------------------------------------------------------------------------ PATS / immobilizer status

@Composable
fun PatsPane(controller: ScannerController, modifier: Modifier) {
    val state by controller.pats.collectAsStateWithLifecycle()
    val live by controller.patsLive.collectAsStateWithLifecycle()
    val monitor by controller.monitor.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    val behavior by controller.behavior.collectAsStateWithLifecycle()
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "Read-only. PathScan does not program keys or defeat the immobilizer; to add or erase keys use a licensed " +
                "tool (e.g. FORScan) or a locksmith.",
            style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted,
        )

        // Live PATS from the bus — works on Ford without a definition.
        GlassCard(Modifier.fillMaxWidth()) {
            Text("Live PATS (from the bus)", style = MaterialTheme.typography.titleMedium)
            Text(
                "Listens to the immobilizer's own broadcast on HS-CAN and decodes it with the bundled Ford DBC — no " +
                    "definition needed. Confirms the PATS system is present and shows its live handshake state. It does " +
                    "not report the programmed-key count — that's a stored module value. Ignition on.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
            if (monitor.running) {
                GlowButton("Stop", enabled = true, onClick = { controller.stopMonitor() })
            } else {
                GlowButton("Read live from bus", enabled = busy == null || busy?.label == "Live data", onClick = { controller.startPatsLive() })
            }
            live?.let { l ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusPill(Status(if (l.detected) Level.NORMAL else Level.WARNING, if (l.detected) "PATS ACTIVE" else "NOT SEEN"))
                    if (!l.detected && monitor.running) Text("listening…", style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary)
                }
                l.fields.forEach { (k, v) ->
                    Row(Modifier.fillMaxWidth()) {
                        Text(k, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        Text(v, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = Tokens.TextPrimary)
                    }
                }
            }
        }

        // Definition-driven read of stored PATS values (e.g. keys programmed). Advanced only: it is
        // empty until the owner imports a verified definition, so it's hidden by default.
        if (behavior.advancedAsBuilt) {
            GlassCard(Modifier.fillMaxWidth()) {
                Text("Stored PATS status (definition)", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Reads the values the immobilizer module stores — typically how many keys are programmed and whether the " +
                        "system is armed — but only the fields your imported definition marks as PATS. Read-only (UDS 0x22). " +
                        "Scan modules first, then on the Modules screen import a definition — a small JSON decode map (.json), " +
                        "not the .ab and not a service manual — that marks the PATS fields.",
                    style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
                )
                GlowButton("Read PATS status", enabled = busy == null || busy?.label == "Live data", onClick = { controller.readPats() })
                if (state.moduleLabel != null) {
                    state.moduleLabel?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                    state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary) }
                    state.fields.forEach { ReadFieldRow(it) }
                }
            }
        }
    }
}

/** One labelled value row shared by the HVAC and PATS read-outs. */
@Composable
private fun ReadFieldRow(field: ScannerController.ReadField) {
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(field.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(field.value, style = numberStyle().copy(fontSize = 18.sp, color = Tokens.TextPrimary))
        }
        field.notes?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted) }
    }
}

// ------------------------------------------------------------------------------ GPS

@Composable
fun GpsPane(controller: ScannerController, modifier: Modifier) {
    val fix by controller.gps.collectAsStateWithLifecycle()
    val monitor by controller.monitor.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    // GPS lives on the MS-CAN (infotainment) bus and that link stays stable; HS-CAN is busier.
    var bus by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(com.pathscan.core.CanBus.MS) }
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassCard(Modifier.fillMaxWidth()) {
            Text("GPS from the bus", style = MaterialTheme.typography.titleMedium)
            Text(
                "Reads the navigation GPS broadcast (messages 0x465/0x466) straight off the CAN bus using the bundled " +
                    "Ford DBC, validated against a known location. Needs a navigation-equipped vehicle — base trims may " +
                    "broadcast nothing. Receive-only; the position stays on the phone and is never sent anywhere. The GPS " +
                    "clock's date can be wrong on older modules (time-of-day is fine).",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(com.pathscan.core.CanBus.HS to "High-speed (6/14)", com.pathscan.core.CanBus.MS to "Ford MS-CAN (3/11)").forEach { (b, label) ->
                    androidx.compose.material3.FilterChip(selected = bus == b, enabled = !monitor.running, onClick = { bus = b }, label = { Text(label) })
                }
            }
            if (monitor.running) {
                GlowButton("Stop", enabled = true, onClick = { controller.stopMonitor() })
            } else {
                GlowButton("Start", enabled = busy == null || busy?.label == "Live data", onClick = { controller.startGps(bus) })
            }
        }
        fix?.let { f ->
            GlassCard(Modifier.fillMaxWidth(), highlight = if (f.fault) Tokens.Warning else null) {
                if (f.hasPosition) {
                    // Always format with Locale.US so the decimal point is "." (a locale comma breaks map URLs).
                    val coords = String.format(java.util.Locale.US, "%.6f, %.6f", f.latitude, f.longitude)
                    val query = String.format(java.util.Locale.US, "%.6f,%.6f", f.latitude, f.longitude)
                    Text(coords, style = numberStyle().copy(fontSize = 24.sp, color = Tokens.TextPrimary))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("coordinates", coords))
                            controller.toast("Coordinates copied")
                        }) { Text("Copy") }
                        OutlinedButton(onClick = {
                            // Google's documented universal maps URL drops a pin exactly at the coordinates.
                            val uri = android.net.Uri.parse("https://www.google.com/maps/search/?api=1&query=$query")
                            runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri)) }
                                .onFailure { controller.toast("No maps app installed") }
                        }) { Text("Open in Maps") }
                    }
                } else {
                    Text(
                        if (monitor.running) "Waiting for a GPS fix on 0x465…" else "No position decoded.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    f.compass?.let { Text("Heading: $it", style = MaterialTheme.typography.bodySmall) }
                    f.pdop?.let {
                        val q = when { it < 2 -> "excellent"; it < 5 -> "good"; it < 10 -> "fair"; else -> "poor" }
                        Text("Fix quality: ${"%.1f".format(it)} ($q)", style = MaterialTheme.typography.bodySmall)
                    }
                }
                f.utc?.let { Text("GPS time (UTC): $it", style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary) }
                if (f.fault) Text("GPS fault flag is set — fix may be unreliable.", style = MaterialTheme.typography.bodySmall, color = Tokens.Critical)
            }
            if (f.raw.isNotEmpty()) {
                GlassCard(Modifier.fillMaxWidth()) {
                    Text("Raw GPS fields", style = MaterialTheme.typography.titleSmall)
                    f.raw.forEach { (k, v) ->
                        Row(Modifier.fillMaxWidth()) {
                            Text(k, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            Text(v, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = Tokens.TextPrimary)
                        }
                    }
                }
            }
        } ?: if (monitor.running) {
            Text(
                "Listening… no GPS message (0x465) seen yet. If nothing appears, your vehicle may not have navigation — try the other bus.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
        } else Unit
    }
}

// ------------------------------------------------------------------------------ odometer

@androidx.compose.runtime.Composable
fun OdometerPane(controller: ScannerController, imperial: Boolean, modifier: Modifier) {
    val report by controller.odometer.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassCard(Modifier.fillMaxWidth()) {
            Text("Odometer cross-check", style = MaterialTheme.typography.titleMedium)
            Text(
                "Reads the mileage each module stores and compares them. On an honest vehicle they agree; a rolled-back " +
                    "cluster disagrees with modules that were not reset. It also remembers each reading, so a value that " +
                    "ever drops between checks is flagged. The standard odometer (PID A6) needs no import — just tap " +
                    "below. Importing a definition (a JSON decode map) only adds extra module sources for the cross-check. " +
                    "Read-only.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
            GlowButton("Check odometer", enabled = busy == null || busy?.label == "Live data", onClick = { controller.checkOdometer() })
        }
        report?.let { r ->
            val level = when (r.verdict) {
                com.pathscan.core.OdometerVerdict.CONSISTENT -> Level.NORMAL
                com.pathscan.core.OdometerVerdict.DISCREPANCY -> Level.WARNING
                com.pathscan.core.OdometerVerdict.LIKELY_TAMPERED -> Level.CRITICAL
                com.pathscan.core.OdometerVerdict.NO_DATA -> Level.NORMAL
            }
            val highlight = when (level) {
                Level.NORMAL -> null
                Level.WARNING -> Tokens.Warning
                Level.CRITICAL -> Tokens.Critical
            }
            GlassCard(Modifier.fillMaxWidth(), highlight = highlight) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val word = when (r.verdict) {
                        com.pathscan.core.OdometerVerdict.CONSISTENT -> "CONSISTENT"
                        com.pathscan.core.OdometerVerdict.DISCREPANCY -> "DISCREPANCY"
                        com.pathscan.core.OdometerVerdict.LIKELY_TAMPERED -> "LIKELY TAMPERED"
                        com.pathscan.core.OdometerVerdict.NO_DATA -> "NO DATA"
                    }
                    StatusPill(Status(level, word))
                }
                Text(r.summary, style = MaterialTheme.typography.bodyMedium)
                r.readings.forEach { reading ->
                    Row(Modifier.fillMaxWidth()) {
                        Text(reading.source, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        val value = if (imperial) "%,.0f mi".format(reading.miles()) else "%,.0f km".format(reading.km)
                        Text(
                            value, style = MaterialTheme.typography.bodySmall,
                            color = if (reading.source in r.lowSources || reading.source in r.decreasedSources) Tokens.Critical else Tokens.TextPrimary,
                        )
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------ bus health

@androidx.compose.runtime.Composable
fun BusHealthPane(controller: ScannerController, modifier: Modifier) {
    val state by controller.busDebug.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassCard(Modifier.fillMaxWidth()) {
            Text("CAN bus health", style = MaterialTheme.typography.titleMedium)
            Text(
                "Listens to each CAN bus and reads the adapter's error counters to spot corruption: a healthy bus " +
                    "shows no flagged frames and zero errors, while flagged frames or rising receive errors point to " +
                    "wiring, a loose connector, bad termination, or a failing module. Also lists the network (U-) codes " +
                    "from your last scan so you can see which module can't hear which. Read-only. Scan modules first.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
            GlowButton("Check bus health (~15 s)", enabled = busy == null || busy?.label == "Live data", onClick = { controller.checkBusHealth() })
        }
        state.buses.forEach { h ->
            val level = when (h.status?.health) {
                com.pathscan.core.CanStatus.Health.OK, null -> if (h.errorFrames > 0) Level.WARNING else Level.NORMAL
                com.pathscan.core.CanStatus.Health.MINOR -> Level.WARNING
                com.pathscan.core.CanStatus.Health.NOISY, com.pathscan.core.CanStatus.Health.BUS_OFF -> Level.CRITICAL
            }
            val highlight = when (level) { Level.NORMAL -> null; Level.WARNING -> Tokens.Warning; else -> Tokens.Critical }
            GlassCard(Modifier.fillMaxWidth(), highlight = highlight) {
                Text(h.bus.label, style = MaterialTheme.typography.titleSmall)
                val note = h.note
                if (note != null) {
                    Text(note, style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary)
                } else {
                    val word = when (h.status?.health) {
                        com.pathscan.core.CanStatus.Health.BUS_OFF -> "BUS OFF"
                        com.pathscan.core.CanStatus.Health.NOISY -> "NOISY"
                        com.pathscan.core.CanStatus.Health.MINOR -> "MINOR ERRORS"
                        else -> if (h.errorFrames > 0) "FRAMES FLAGGED" else "HEALTHY"
                    }
                    StatusPill(Status(level, word))
                    Text("Frames seen: ${h.totalFrames} in ${h.sampleSeconds}s", style = MaterialTheme.typography.bodySmall)
                    Text("Corrupt frames flagged: ${h.errorFrames}", style = MaterialTheme.typography.bodySmall, color = if (h.errorFrames > 0) Tokens.Critical else Tokens.TextSecondary)
                    h.status?.let { Text("Adapter error counters — Tx: ${it.tec ?: "?"}  Rx: ${it.rec ?: "?"}${if (it.busOff) "  (BUS OFF)" else ""}", style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        if (state.networkFaults.isNotEmpty()) {
            GlassCard(Modifier.fillMaxWidth()) {
                Text("Network faults from last scan", style = MaterialTheme.typography.titleSmall)
                Text("Which module reports a problem talking to another. A pattern (many modules blaming one) points at that module or its bus segment.", style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary)
                state.networkFaults.forEach { f ->
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Row {
                            Text(f.code, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, modifier = Modifier.width(96.dp))
                            Text(f.description, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            if (f.active) StatusPill(Status(Level.WARNING, "ACTIVE"))
                        }
                        Text(f.moduleLabel, style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted)
                    }
                }
                Text(
                    "Next steps: check power, ground and the connector at the module named in each code; for intermittent " +
                        "faults suspect a past low-voltage event; with the battery disconnected, CAN H-to-L should measure about 60 ohms (two 120-ohm terminators).",
                    style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
                )
            }
        }
    }
}
