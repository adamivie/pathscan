@file:OptIn(ExperimentalLayoutApi::class)

package com.pathscan.app.dash

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pathscan.app.ScannerController
import com.pathscan.app.SettingsStore
import com.pathscan.app.ui.GaugeGradient
import com.pathscan.app.ui.GlassCard
import com.pathscan.app.ui.LocalAppStyle
import com.pathscan.app.ui.Tokens
import kotlinx.coroutines.launch

@Composable
fun DashboardScreen(
    controller: ScannerController,
    store: SettingsStore,
    connection: ScannerController.Connection,
    modifier: Modifier,
) {
    val pages by store.pages.collectAsStateWithLifecycle()
    val live by controller.live.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    var editing by rememberSaveable { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<Pair<String, WidgetSpec?>?>(null) } // pageId to widget (null = new)
    var showTemplates by remember { mutableStateOf(false) }
    var pageMenu by remember { mutableStateOf<DashPage?>(null) }
    var cockpit by rememberSaveable { mutableStateOf(false) }
    val pager = rememberPagerState { pages.size }
    val scope = rememberCoroutineScope()

    val currentPage = pages.getOrNull(pager.currentPage)
    LaunchedEffect(currentPage) {
        controller.liveKeys.value = currentPage?.widgets?.map { it.key }?.toSet() ?: emptySet()
    }

    fun updatePage(pageId: String, transform: (DashPage) -> DashPage) =
        store.updatePages { list -> list.map { if (it.id == pageId) transform(it) else it } }

    val vehicleReady = connection is ScannerController.Connection.Connected && connection.protocol != null
    val behavior by store.behavior.collectAsStateWithLifecycle()

    // Start live data on its own once the vehicle is connected (and again after a reconnect).
    LaunchedEffect(vehicleReady, behavior.autoStartLive) {
        if (vehicleReady && behavior.autoStartLive && !controller.live.value.running && controller.busy.value == null) {
            controller.startLive()
        }
    }

    // One buzz each time a widget on this page enters its critical range.
    val criticalIds = currentPage?.widgets.orEmpty().filter { spec ->
        val metric = Metrics.get(spec.key)
        val v = live.values[spec.key]
        metric != null && v != null && spec.status(v, metric).level == Level.CRITICAL
    }.map { it.id }.toSet()
    var lastCritical by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(criticalIds) {
        if (live.running && (criticalIds - lastCritical).isNotEmpty()) controller.vibrateAlert()
        lastCritical = criticalIds
    }

    Column(modifier) {
        ControlStrip(
            running = live.running,
            rateHz = live.rateHz,
            canStart = vehicleReady && (busy == null || live.running),
            editing = editing,
            onStart = { controller.startLive() },
            onStop = { controller.cancel() },
            onToggleEdit = { editing = !editing },
            onResetPeaks = { controller.resetPeaks() },
            onCockpit = { cockpit = true },
            hint = if (!vehicleReady) "Connect to the vehicle to see live values" else null,
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(pages, key = { _, p -> p.id }) { i, p ->
                FilterChip(
                    selected = i == pager.currentPage,
                    onClick = {
                        if (editing && i == pager.currentPage) pageMenu = p
                        else scope.launch { pager.animateScrollToPage(i) }
                    },
                    label = { Text(p.name) },
                    trailingIcon = if (editing && i == pager.currentPage) {
                        { Icon(Icons.Filled.Edit, contentDescription = "Page options", modifier = Modifier.size(16.dp)) }
                    } else null,
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = LocalAppStyle.current.accent.copy(alpha = 0.25f)),
                )
            }
            item {
                FilterChip(
                    selected = false,
                    onClick = { showTemplates = true },
                    label = { Text("Page") },
                    leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp)) },
                )
            }
        }
        HorizontalPager(state = pager, modifier = Modifier.weight(1f), key = { pages[it].id }) { index ->
            val page = pages[index]
            PageGrid(
                page = page,
                live = live,
                editing = editing,
                onEdit = { editTarget = page.id to it },
                onAdd = { editTarget = page.id to null },
                onMove = { spec, delta ->
                    updatePage(page.id) { p ->
                        val list = p.widgets.toMutableList()
                        val i = list.indexOfFirst { it.id == spec.id }
                        val j = (i + delta).coerceIn(0, list.lastIndex)
                        if (i >= 0 && i != j) list.add(j, list.removeAt(i))
                        p.copy(widgets = list)
                    }
                },
                onDelete = { spec -> updatePage(page.id) { p -> p.copy(widgets = p.widgets.filterNot { it.id == spec.id }) } },
            )
        }
    }

    if (cockpit) {
        CockpitHud(controller, canStart = vehicleReady && busy == null, onClose = { cockpit = false })
    }

    editTarget?.let { (pageId, spec) ->
        WidgetEditor(
            initial = spec,
            live = live,
            supported = controller.supportedMetricKeys(),
            onDismiss = { editTarget = null },
            onSave = { saved ->
                updatePage(pageId) { p ->
                    if (p.widgets.any { it.id == saved.id }) p.copy(widgets = p.widgets.map { if (it.id == saved.id) saved else it })
                    else p.copy(widgets = p.widgets + saved)
                }
                editTarget = null
            },
        )
    }

    if (showTemplates) {
        AlertDialog(
            onDismissRequest = { showTemplates = false },
            title = { Text("Add a page") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DashPresets.templates.forEach { (name, make) ->
                        TextButton(onClick = {
                            store.updatePages { it + make() }
                            showTemplates = false
                            scope.launch { pager.animateScrollToPage(pages.size) }
                        }) { Text(name) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showTemplates = false }) { Text("Cancel") } },
        )
    }

    pageMenu?.let { p ->
        var name by remember(p.id) { mutableStateOf(p.name) }
        AlertDialog(
            onDismissRequest = { pageMenu = null },
            title = { Text("Page") },
            text = {
                OutlinedTextField(value = name, onValueChange = { name = it.take(24) }, label = { Text("Name") }, singleLine = true)
            },
            confirmButton = {
                TextButton(onClick = {
                    updatePage(p.id) { it.copy(name = name.ifBlank { it.name }) }
                    pageMenu = null
                }) { Text("Save") }
            },
            dismissButton = {
                Row {
                    if (pages.size > 1) {
                        TextButton(onClick = {
                            store.updatePages { list -> list.filterNot { it.id == p.id } }
                            pageMenu = null
                        }) { Text("Delete page", color = Tokens.Critical) }
                    }
                    TextButton(onClick = { pageMenu = null }) { Text("Cancel") }
                }
            },
        )
    }
}

// ------------------------------------------------------------------------------------- strip

@Composable
private fun ControlStrip(
    running: Boolean,
    rateHz: Double,
    canStart: Boolean,
    editing: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onToggleEdit: () -> Unit,
    onResetPeaks: () -> Unit,
    onCockpit: () -> Unit,
    hint: String?,
) {
    val style = LocalAppStyle.current
    val pulse = if (running && style.animations) {
        val t = rememberInfiniteTransition(label = "live")
        val v by t.animateFloat(0.35f, 1f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "dot")
        v
    } else {
        1f
    }
    GlassCard(Modifier.fillMaxWidth().padding(12.dp), padding = 12.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(14.dp)) {
                val c = if (running) style.accent else Tokens.TextMuted
                if (running) drawCircle(c.copy(alpha = 0.35f * pulse), size.minDimension / 2)
                drawCircle(c.copy(alpha = if (running) pulse else 0.8f), size.minDimension / 4)
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(if (running) "LIVE" else "STOPPED", style = MaterialTheme.typography.labelLarge, color = Tokens.TextPrimary)
                Text(
                    hint ?: if (running && rateHz > 0) "%.1f refreshes/s".format(rateHz) else "Shows the values on this page",
                    style = MaterialTheme.typography.labelSmall,
                    color = Tokens.TextSecondary,
                )
            }
            IconButton(onClick = onResetPeaks) { Icon(Icons.Filled.Refresh, contentDescription = "Reset peaks", tint = Tokens.TextSecondary) }
            TextButton(onClick = onCockpit) { Text("HUD") }
            TextButton(onClick = onToggleEdit) { Text(if (editing) "Done" else "Edit") }
            GlowButton(
                text = if (running) "Stop" else "Start",
                enabled = running || canStart,
                onClick = if (running) onStop else onStart,
            )
        }
    }
}

/** Pill button with an accent gradient and a soft glow. */
@Composable
fun GlowButton(text: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val style = LocalAppStyle.current
    val a = style.accent
    val shape = RoundedCornerShape(50)
    Box(
        modifier
            .clip(shape)
            .background(
                if (enabled) Brush.horizontalGradient(listOf(a, lerp(a, Color.White, 0.35f)))
                else Brush.horizontalGradient(listOf(Tokens.Grid, Tokens.Grid)),
            )
            .border(1.dp, Color.White.copy(alpha = if (enabled) 0.35f else 0.08f), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (enabled) Color(0xFF041016) else Tokens.TextMuted, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
    }
}

// ------------------------------------------------------------------------------------- grid

@Composable
private fun PageGrid(
    page: DashPage,
    live: LiveState,
    editing: Boolean,
    onEdit: (WidgetSpec) -> Unit,
    onAdd: () -> Unit,
    onMove: (WidgetSpec, Int) -> Unit,
    onDelete: (WidgetSpec) -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(page.widgets, key = { it.id }, span = { GridItemSpan(if (it.wide) 2 else 1) }) { spec ->
            val metric = Metrics.get(spec.key)
            val value = live.values[spec.key]
            val level = if (metric != null && value != null) spec.status(value, metric).level else Level.NORMAL
            val highlight = when (level) {
                Level.NORMAL -> null
                Level.WARNING -> Tokens.Warning
                Level.CRITICAL -> Tokens.Critical
            }
            GlassCard(Modifier.animateItem(), highlight = highlight, padding = 14.dp) {
                if (editing) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { onMove(spec, -1) }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Move earlier")
                        }
                        IconButton(onClick = { onMove(spec, 1) }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Move later")
                        }
                        Spacer(Modifier.weight(1f))
                        IconButton(onClick = { onEdit(spec) }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Filled.Edit, contentDescription = "Edit widget")
                        }
                        IconButton(onClick = { onDelete(spec) }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Filled.Delete, contentDescription = "Remove widget", tint = Tokens.Critical)
                        }
                    }
                }
                DashWidget(spec, live, Modifier.fillMaxWidth())
            }
        }
        if (editing || page.widgets.isEmpty()) {
            item(span = { GridItemSpan(2) }) {
                GlassCard(Modifier.clickable(onClick = onAdd), padding = 18.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Add, contentDescription = null, tint = LocalAppStyle.current.accent)
                        Spacer(Modifier.width(8.dp))
                        Text("Add widget", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------- editor

@Composable
private fun WidgetEditor(
    initial: WidgetSpec?,
    live: LiveState,
    supported: Set<Int>,
    onDismiss: () -> Unit,
    onSave: (WidgetSpec) -> Unit,
) {
    val style = LocalAppStyle.current
    val imperial = style.imperial
    val firstMetric = Metrics.get(initial?.key ?: 0x0C) ?: Metrics.all.first()
    var metric by remember { mutableStateOf(firstMetric) }
    var type by remember { mutableStateOf(initial?.type ?: WidgetType.RING) }
    var wide by remember { mutableStateOf(initial?.wide ?: false) }
    var gradient by remember { mutableStateOf(initial?.gradient) }
    var window by remember { mutableIntStateOf(initial?.windowSec ?: 60) }
    var label by remember { mutableStateOf(initial?.label ?: "") }
    val base = initial ?: WidgetSpec.forMetric(firstMetric, type)

    fun shown(v: Double?) = v?.let { fmt(metric.display(it, imperial), 2).trimEnd('0').trimEnd('.') } ?: ""
    var minT by remember { mutableStateOf(shown(base.min)) }
    var maxT by remember { mutableStateOf(shown(base.max)) }
    var warnHT by remember { mutableStateOf(shown(base.warnHigh)) }
    var critHT by remember { mutableStateOf(shown(base.critHigh)) }
    var warnLT by remember { mutableStateOf(shown(base.warnLow)) }
    var critLT by remember { mutableStateOf(shown(base.critLow)) }
    var pickingMetric by remember { mutableStateOf(initial == null) }

    fun parse(t: String): Double? = t.trim().replace(',', '.').toDoubleOrNull()?.let { metric.fromDisplay(it, imperial) }

    fun selectMetric(m: Metric) {
        metric = m
        val r = m.defaults
        minT = shown(r.min); maxT = shown(r.max)
        warnHT = shown(r.warnHigh); critHT = shown(r.critHigh); warnLT = shown(r.warnLow); critLT = shown(r.critLow)
        if (m.isLamp) type = WidgetType.LAMP
        pickingMetric = false
    }

    val minV = parse(minT)
    val maxV = parse(maxT)
    val rangeOk = minV != null && maxV != null && maxV > minV
    val draft = WidgetSpec(
        id = base.id, key = metric.key, type = type, wide = wide,
        min = minV ?: metric.defaults.min, max = if (rangeOk) maxV!! else metric.defaults.max,
        warnHigh = parse(warnHT), critHigh = parse(critHT), warnLow = parse(warnLT), critLow = parse(critLT),
        label = label.ifBlank { null }, windowSec = window, gradient = gradient,
    )

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassCard(Modifier.fillMaxWidth(0.94f).heightIn(max = 760.dp), padding = 18.dp) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (initial == null) "New widget" else "Edit widget", style = MaterialTheme.typography.titleLarge)

                // Live preview.
                Box(
                    Modifier.fillMaxWidth().clip(style.shape).background(Color.Black.copy(alpha = 0.35f)).padding(12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(Modifier.fillMaxWidth(if (wide || type in setOf(WidgetType.BAR, WidgetType.LED, WidgetType.LAMP, WidgetType.CHART)) 1f else 0.6f)) {
                        DashWidget(draft, live)
                    }
                }

                SectionLabel("Value")
                if (pickingMetric) {
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
                    ) {
                        val ordered = Metrics.all.sortedByDescending { it.key in supported || it.pid == null }
                        ordered.forEach { m ->
                            val ok = m.key in supported || m.pid == null
                            Row(
                                Modifier.fillMaxWidth().clickable { selectMetric(m) }.padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(8.dp).clip(RoundedCornerShape(50)).background(if (ok) style.accent else Tokens.Grid))
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(m.name, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        if (supported.isEmpty()) m.short else if (ok) "${m.short} · reported by this vehicle" else "${m.short} · not reported",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Tokens.TextSecondary,
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(metric.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        TextButton(onClick = { pickingMetric = true }) { Text("Change") }
                    }
                }

                SectionLabel("Style")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WidgetType.entries.filter { !metric.isLamp || it == WidgetType.LAMP }.forEach { t ->
                        FilterChip(selected = type == t, onClick = { type = t }, label = { Text(t.label) })
                    }
                }
                SectionLabel("Size")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !wide, onClick = { wide = false }, label = { Text("Half width") })
                    FilterChip(selected = wide, onClick = { wide = true }, label = { Text("Full width") })
                }
                if (type in setOf(WidgetType.RING, WidgetType.BAR, WidgetType.LED)) {
                    SectionLabel("Gradient")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = gradient == null, onClick = { gradient = null }, label = { Text("Theme") })
                        GaugeGradient.entries.forEach { g ->
                            FilterChip(
                                selected = gradient == g.name,
                                onClick = { gradient = g.name },
                                label = { Text(g.label) },
                                leadingIcon = {
                                    Box(Modifier.size(width = 18.dp, height = 10.dp).clip(RoundedCornerShape(50)).background(Brush.horizontalGradient(g.colors(style.accent))))
                                },
                            )
                        }
                    }
                }
                if (type == WidgetType.CHART) {
                    SectionLabel("Time window")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(30 to "30s", 60 to "1m", 120 to "2m", 300 to "5m", 600 to "10m").forEach { (s, l) ->
                            FilterChip(selected = window == s, onClick = { window = s }, label = { Text(l) })
                        }
                    }
                }
                if (!metric.isLamp) {
                    SectionLabel("Range (${metric.unit(imperial).ifBlank { "value" }})")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumberField("Min", minT, Modifier.weight(1f)) { minT = it }
                        NumberField("Max", maxT, Modifier.weight(1f)) { maxT = it }
                    }
                    if (!rangeOk) Text("Max must be greater than min", color = Tokens.Critical, style = MaterialTheme.typography.labelSmall)
                    SectionLabel("Alerts (leave blank to turn off)")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumberField("Warn above", warnHT, Modifier.weight(1f)) { warnHT = it }
                        NumberField("Critical above", critHT, Modifier.weight(1f)) { critHT = it }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NumberField("Warn below", warnLT, Modifier.weight(1f)) { warnLT = it }
                        NumberField("Critical below", critLT, Modifier.weight(1f)) { critLT = it }
                    }
                }
                OutlinedTextField(
                    value = label, onValueChange = { label = it.take(18) },
                    label = { Text("Label (optional, default ${metric.short})") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Spacer(Modifier.width(8.dp))
                    GlowButton("Save", enabled = rangeOk || metric.isLamp, onClick = { onSave(draft) })
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text.uppercase(), style = MaterialTheme.typography.labelMedium, color = Tokens.TextSecondary)
}

@Composable
private fun NumberField(label: String, value: String, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { t -> onChange(t.filter { it.isDigit() || it == '.' || it == '-' || it == ',' }) },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = modifier,
    )
}
