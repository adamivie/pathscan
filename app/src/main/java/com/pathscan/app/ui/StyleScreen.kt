@file:OptIn(ExperimentalLayoutApi::class)

package com.pathscan.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pathscan.app.Behavior
import com.pathscan.app.dash.DashWidget
import com.pathscan.app.dash.LiveState
import com.pathscan.app.dash.Metrics
import com.pathscan.app.dash.Series
import com.pathscan.app.dash.WidgetSpec
import com.pathscan.app.dash.WidgetType
import kotlin.math.sin

/** Everything about the look, with a live animated preview at the top. */
@Composable
fun StyleScreen(
    style: AppStyle,
    onChange: ((AppStyle) -> AppStyle) -> Unit,
    behavior: Behavior,
    onBehaviorChange: ((Behavior) -> Behavior) -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        StylePreview()

        GlassCard(Modifier.fillMaxWidth()) {
            Heading("Behavior")
            Toggle("Connect automatically", "Reconnect to ${behavior.lastAdapterName ?: "the last adapter"} when the app opens", behavior.autoConnect) { v ->
                onBehaviorChange { it.copy(autoConnect = v) }
            }
            Toggle("Reconnect if the link drops", "Retry a few times and resume live data", behavior.autoReconnect) { v ->
                onBehaviorChange { it.copy(autoReconnect = v) }
            }
            Toggle("Start live data on the Dash", "Begins as soon as the vehicle is connected", behavior.autoStartLive) { v ->
                onBehaviorChange { it.copy(autoStartLive = v) }
            }
            Toggle("Vibrate on critical", "A short buzz when a dashboard value enters its critical range", behavior.vibrateOnCritical) { v ->
                onBehaviorChange { it.copy(vibrateOnCritical = v) }
            }
            Toggle(
                "Remember modules per vehicle",
                "Save each vehicle's module list by VIN and reload it on connect instead of rescanning; codes are re-read fresh",
                behavior.rememberModules,
            ) { v -> onBehaviorChange { it.copy(rememberModules = v) } }
        }

        GlassCard(Modifier.fillMaxWidth()) {
            Heading("Advanced as-built decoding")
            Text(
                "Off by default. The one-tap Ford .ab import, live PATS from the bus, the standard odometer and CAN " +
                    "decoding all work without this. Turning it on adds the parts that only work after you import a " +
                    "verified JSON \"definition\" (a byte-meaning decode map): the HVAC tab, the stored-PATS read, and " +
                    "\"Decode configuration\" on the Modules screen. Leave it off unless you have a definition to import.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
            Toggle(
                "Show advanced as-built features",
                if (behavior.advancedAsBuilt) "On — HVAC, stored PATS and config decode are shown" else "Off — hidden until you have a definition",
                behavior.advancedAsBuilt,
            ) { v -> onBehaviorChange { it.copy(advancedAsBuilt = v) } }
        }

        GlassCard(Modifier.fillMaxWidth()) {
            Heading("Active mode (advanced)")
            Text(
                "Off by default, PathScan only reads and clears codes. Active mode allows bidirectional " +
                    "writes: editing module configuration, output self-tests and service routines. Writes change how " +
                    "your vehicle behaves. PathScan backs up the original, changes only the bits you select, and reads " +
                    "back to confirm, but a wrong value or an interrupted write can still misconfigure a module. " +
                    "Use verified data, keep the engine off with a healthy battery, and know how to restore the backup.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
            Toggle(
                "Enable active mode",
                if (behavior.activeMode) "On — bidirectional writes are allowed" else "Off — read-only",
                behavior.activeMode,
            ) { v -> onBehaviorChange { it.copy(activeMode = v) } }
        }

        GlassCard(Modifier.fillMaxWidth()) {
            Heading("Backdrop")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Backdrop.entries.forEach { b ->
                    val selected = style.backdrop == b
                    Column(
                        Modifier.width(96.dp).clickable { onChange { it.copy(backdrop = b) } },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        BackdropSwatch(
                            b, style.accent,
                            Modifier.size(96.dp, 60.dp).clip(RoundedCornerShape(12.dp))
                                .border(if (selected) 2.dp else 1.dp, if (selected) style.accent else Color.White.copy(alpha = 0.15f), RoundedCornerShape(12.dp)),
                        )
                        Text(b.label, style = MaterialTheme.typography.labelSmall, color = if (selected) Tokens.TextPrimary else Tokens.TextSecondary)
                    }
                }
            }
        }

        GlassCard(Modifier.fillMaxWidth()) {
            Heading("Accent color")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AccentPreset.entries.forEach { p ->
                    val c = Color(p.argb.toInt())
                    val selected = style.accentArgb == p.argb
                    Box(
                        Modifier.size(40.dp).clip(CircleShape)
                            .background(c)
                            .background(Brush.linearGradient(listOf(Color.White.copy(alpha = 0.35f), Color.Transparent, Color.Black.copy(alpha = 0.25f))))
                            .border(if (selected) 3.dp else 1.dp, if (selected) Color.White else Color.White.copy(alpha = 0.2f), CircleShape)
                            .clickable { onChange { it.copy(accentArgb = p.argb) } },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("Custom hue", style = MaterialTheme.typography.labelMedium, color = Tokens.TextSecondary)
            val hsv = FloatArray(3).also { android.graphics.Color.colorToHSV(style.accent.toArgb(), it) }
            Box(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(50)).background(Brush.horizontalGradient(hueStops())))
            Slider(
                value = hsv[0],
                onValueChange = { h ->
                    val argb = android.graphics.Color.HSVToColor(floatArrayOf(h, 0.85f, 1f)).toLong() and 0xFFFFFFFFL
                    onChange { it.copy(accentArgb = argb) }
                },
                valueRange = 0f..359f,
            )
        }

        GlassCard(Modifier.fillMaxWidth()) {
            Heading("Gauge gradient")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GaugeGradient.entries.forEach { g ->
                    FilterChip(
                        selected = style.gradient == g,
                        onClick = { onChange { it.copy(gradient = g) } },
                        label = { Text(g.label) },
                        leadingIcon = {
                            Box(Modifier.size(22.dp, 10.dp).clip(RoundedCornerShape(50)).background(Brush.horizontalGradient(g.colors(style.accent))))
                        },
                    )
                }
            }
        }

        GlassCard(Modifier.fillMaxWidth()) {
            Heading("Fonts")
            Text("Interface", style = MaterialTheme.typography.labelMedium, color = Tokens.TextSecondary)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FontChoice.entries.forEach { f ->
                    FilterChip(
                        selected = style.uiFont == f,
                        onClick = { onChange { it.copy(uiFont = f) } },
                        label = { Text(f.label, fontFamily = f.family) },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("Gauge numbers", style = MaterialTheme.typography.labelMedium, color = Tokens.TextSecondary)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FontChoice.entries.forEach { f ->
                    FilterChip(
                        selected = style.numberFont == f,
                        onClick = { onChange { it.copy(numberFont = f) } },
                        label = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("128", fontFamily = f.family, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                                Spacer(Modifier.width(6.dp))
                                Text(f.label, style = MaterialTheme.typography.labelSmall)
                            }
                        },
                    )
                }
            }
        }

        GlassCard(Modifier.fillMaxWidth()) {
            Heading("Effects")
            LabeledSlider("Glow", style.glow, 0f..1f) { v -> onChange { it.copy(glow = v) } }
            LabeledSlider("Glass opacity", style.glass, 0.3f..1f) { v -> onChange { it.copy(glass = v) } }
            LabeledSlider("Corner radius", style.cornerRadius.toFloat(), 0f..32f, "${style.cornerRadius} dp") { v -> onChange { it.copy(cornerRadius = v.toInt()) } }
            Toggle("Animations", "Needle motion, pulsing alerts, moving backdrops", style.animations) { v -> onChange { it.copy(animations = v) } }
            Toggle("Needle sweep on start", "Gauges sweep to full scale and back when live data starts", style.needleSweep) { v -> onChange { it.copy(needleSweep = v) } }
            Toggle("Peak markers", "Show the highest value since live data started", style.showPeak) { v -> onChange { it.copy(showPeak = v) } }
        }

        GlassCard(Modifier.fillMaxWidth()) {
            Heading("Units")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = style.imperial, onClick = { onChange { it.copy(imperial = true) } }, label = { Text("US (°F, mph, psi)") })
                FilterChip(selected = !style.imperial, onClick = { onChange { it.copy(imperial = false) } }, label = { Text("Metric (°C, km/h, kPa)") })
            }
        }

        TextButton(onClick = { onChange { AppStyle() } }) { Text("Reset look to defaults") }
        Text("Fonts: Inter, Orbitron, Rajdhani, Exo 2, Audiowide and Share Tech Mono are used under the SIL Open Font License.", style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
}

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, valueText: String? = null, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(valueText ?: "${(value * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = Tokens.TextSecondary)
    }
    Slider(value = value, onValueChange = onChange, valueRange = range, colors = SliderDefaults.colors())
}

@Composable
private fun Toggle(label: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = Tokens.TextSecondary)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun hueStops(): List<Color> = (0..6).map { Color(android.graphics.Color.HSVToColor(floatArrayOf(it * 60f % 360f, 0.85f, 1f))) }

/** Two demo gauges driven by a slow synthetic signal so every style change is visible at once. */
@Composable
private fun StylePreview() {
    val t = rememberInfiniteTransition(label = "preview")
    val phase by t.animateFloat(0f, 6.283f, infiniteRepeatable(tween(6000, easing = LinearEasing), RepeatMode.Restart), label = "ph")
    val rpm = 2200 + 2600 * (0.5 + 0.5 * sin(phase.toDouble()))
    val coolant = 88 + 26 * (0.5 + 0.5 * sin(phase.toDouble() * 0.5))
    val now = System.currentTimeMillis()
    val live = LiveState(
        running = true,
        values = mapOf(0x0C to rpm, 0x05 to coolant),
        peaks = mapOf(0x0C to 4800.0, 0x05 to 114.0),
        series = mapOf(0x0C to Series(LongArray(1) { now }, FloatArray(1) { rpm.toFloat() })),
    )
    val dial = Metrics.get(0x0C)?.let { WidgetSpec.forMetric(it, WidgetType.DIAL) }
    val ring = Metrics.get(0x05)?.let { WidgetSpec.forMetric(it, WidgetType.RING) }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (dial != null) GlassCard(Modifier.weight(1f), padding = 12.dp) { DashWidget(dial, live) }
        if (ring != null) GlassCard(Modifier.weight(1f), padding = 12.dp) { DashWidget(ring, live) }
    }
}
