package com.pathscan.app

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pathscan.app.dash.GlowButton
import com.pathscan.app.ui.GlassCard
import com.pathscan.app.ui.LocalAppStyle
import com.pathscan.app.ui.Tokens
import com.pathscan.core.CanBus
import com.pathscan.core.CanMonitor

/**
 * Passive CAN monitor: lists every identifier seen on the chosen bus with its latest bytes.
 * Bytes that changed glow in the accent color and fade over a few seconds; "Mark" resets the
 * highlights so the next button press or knob turn stands out.
 */
@Composable
fun CanMonitorScreen(controller: ScannerController, modifier: Modifier) {
    val state by controller.monitor.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    var bus by rememberSaveable { mutableStateOf(CanBus.HS) }
    var changedOnly by rememberSaveable { mutableStateOf(false) }
    val accent = LocalAppStyle.current.accent

    Column(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Spacer(Modifier.width(1.dp))
        GlassCard(Modifier.fillMaxWidth(), padding = 14.dp) {
            Text("CAN monitor (listen only)", style = MaterialTheme.typography.titleMedium)
            Text(
                "Shows the messages modules send to each other. The adapter only listens: it does not acknowledge or " +
                    "transmit anything while monitoring. Tap Mark, then press a button or turn a knob, and watch which bytes change.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CanBus.entries.forEach { b ->
                    FilterChip(
                        selected = bus == b, enabled = !state.running,
                        onClick = { bus = b },
                        label = {
                            Text(
                                when (b) {
                                    CanBus.HS -> "High-speed (6/14)"
                                    CanBus.MS -> "Ford MS-CAN (3/11)"
                                    CanBus.SW -> "GM single-wire (1)"
                                },
                            )
                        },
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.running) {
                    GlowButton("Stop", enabled = true, onClick = { controller.stopMonitor() })
                    OutlinedButton(onClick = { controller.markMonitor() }) { Text("Mark") }
                } else {
                    GlowButton("Start", enabled = busy == null || busy?.label == "Live data", onClick = { controller.startMonitor(bus) })
                }
                FilterChip(selected = changedOnly, onClick = { changedOnly = !changedOnly }, label = { Text("Changed only") })
            }
            if (state.frames > 0 || state.running) {
                Text(
                    "${state.bus.label}: ${state.entries.size} IDs · ${state.frames} frames" +
                        if (state.badLines > 0) " · ${state.badLines} unreadable lines" else "",
                    style = MaterialTheme.typography.labelMedium, color = Tokens.TextSecondary,
                )
            }
        }
        val rows = if (changedOnly) state.entries.filter { it.changedSinceMark } else state.entries
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
            items(rows, key = { it.id }) { e -> MonitorRow(e, state.now, accent) }
        }
    }
}

@Composable
private fun MonitorRow(e: CanMonitor.Entry, now: Long, accent: Color) {
    Row(
        Modifier.fillMaxWidth().background(Tokens.Panel.copy(alpha = 0.6f), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            ScannerController.hex(e.id), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
            fontSize = 13.sp, color = Tokens.TextPrimary, modifier = Modifier.width(if (e.id > 0x7FF) 84.dp else 44.dp),
        )
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            e.data.forEachIndexed { i, b ->
                val changed = e.changedAt.getOrElse(i) { 0L }
                val age = if (changed == 0L) Long.MAX_VALUE else now - changed
                // Fresh change: bright accent; changed since Mark: dim accent; unchanged: plain.
                val bg = when {
                    age < 600 -> accent
                    age < 3000 -> accent.copy(alpha = 0.45f)
                    changed != 0L -> accent.copy(alpha = 0.18f)
                    else -> Color.Transparent
                }
                val fg = if (age < 600) Color(0xFF041016) else Tokens.TextPrimary
                Text(
                    "%02X".format(b), fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = fg,
                    modifier = Modifier.background(bg, RoundedCornerShape(4.dp)).padding(horizontal = 3.dp),
                )
            }
        }
        Text("%.0f/s".format(e.ratePerSecond(now)), fontSize = 11.sp, color = Tokens.TextMuted)
    }
}

/** Test hook so screenshots can render rows without a live monitor. */
@Composable
internal fun MonitorRowPreview(e: CanMonitor.Entry, now: Long) = MonitorRow(e, now, LocalAppStyle.current.accent)
