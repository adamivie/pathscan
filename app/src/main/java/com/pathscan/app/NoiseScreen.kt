package com.pathscan.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pathscan.app.dash.GlowButton
import com.pathscan.app.ui.GlassCard
import com.pathscan.app.ui.LocalAppStyle
import com.pathscan.app.ui.Tokens
import com.pathscan.core.CanBus

/**
 * Noise capture: records cabin audio together with vehicle data on one timebase, and exports a ZIP
 * to analyze off-device. To stay under the Bluetooth link's bandwidth on a busy bus, the capture
 * pass-filters to the identifiers you choose (scan the bus to see them), so the adapter never
 * overflows. No analysis happens here — the phone only captures and packages.
 */
@Composable
fun NoiseCapturePane(controller: ScannerController, modifier: Modifier) {
    val state by controller.capture.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    val scan by controller.busScan.collectAsStateWithLifecycle()
    val accent = LocalAppStyle.current.accent
    val context = LocalContext.current
    var bus by rememberSaveable { mutableStateOf(CanBus.HS) }
    var note by rememberSaveable { mutableStateOf("") }
    val selectedIds = remember { mutableStateListOf<Int>() }

    fun hasMic() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    fun begin() = controller.startNoiseCapture(bus, selectedIds.toList().ifEmpty { null })

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) begin() else controller.toast("Microphone permission is needed to capture audio")
    }
    val canStart = busy == null && !state.scanning

    Column(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Spacer(Modifier.width(1.dp))
        GlassCard(Modifier.fillMaxWidth(), padding = 14.dp) {
            Text("Noise capture", style = MaterialTheme.typography.titleMedium)
            Text(
                "Records cabin audio together with the CAN messages you select, on one clock. On a busy bus the " +
                    "capture filters to just those IDs so the adapter doesn't overflow. Export the ZIP and send it for analysis.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )

            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CanBus.entries.forEach { b ->
                    FilterChip(
                        selected = bus == b, enabled = !state.running && !state.scanning,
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

            // Step 1: survey the bus to list the identifiers present.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = canStart && !state.running, onClick = { controller.scanBus(bus) }) {
                    Text(if (state.scanning) "Scanning…" else "Scan bus (4s)")
                }
                if (scan.isNotEmpty()) Text("${scan.size} IDs · ${selectedIds.size} selected", color = Tokens.TextSecondary, style = MaterialTheme.typography.labelMedium)
            }

            // Step 2: choose which IDs to capture. Filtering keeps the data under the BT link's rate.
            if (scan.isNotEmpty()) {
                val now = System.currentTimeMillis()
                val sorted = scan.sortedByDescending { it.ratePerSecond(now) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    sorted.forEach { e ->
                        val id = e.id
                        val label = "0x%03X · %.0f/s".format(id, e.ratePerSecond(now))
                        FilterChip(
                            selected = id in selectedIds, enabled = !state.running,
                            onClick = { if (id in selectedIds) selectedIds.remove(id) else selectedIds.add(id) },
                            label = { Text(label) },
                        )
                    }
                }
                Text(
                    "Pick the messages carrying your wheel speeds, RPM and steering. On your Edge, 0x215 is the four " +
                        "wheel speeds. Fewer IDs = no overflow and a lossless capture.",
                    style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted,
                )
            }

            // Step 3: record.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.running) {
                    GlowButton("Stop", enabled = true, onClick = { controller.stopNoiseCapture() })
                    Text("● REC  ${fmtDuration(state.seconds)}  ·  ${state.frames} frames", color = accent, style = MaterialTheme.typography.labelLarge)
                } else {
                    GlowButton("Record", enabled = canStart, onClick = { if (hasMic()) begin() else micLauncher.launch(Manifest.permission.RECORD_AUDIO) })
                }
            }
            if (!state.running && selectedIds.isEmpty() && scan.isNotEmpty()) {
                Text(
                    "No IDs selected: Record will capture the whole bus, which may overflow and give only a short " +
                        "burst on a busy 500k bus. Select the IDs above for a continuous capture.",
                    style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted,
                )
            }

            OutlinedTextField(
                value = note, onValueChange = { note = it; controller.setCaptureNote(it) },
                label = { Text("Note (what the noise is doing)") },
                enabled = !state.running, modifier = Modifier.fillMaxWidth(),
            )

            if (state.bundleReady && !state.running) {
                OutlinedButton(onClick = {
                    val bundle = controller.noiseBundle()
                    if (bundle == null) controller.toast("Nothing captured") else shareBytes(context, bundle.first, bundle.second, "application/zip")
                }) { Text("Export ZIP (email it to yourself)") }
            }
        }

        GlassCard(Modifier.fillMaxWidth(), padding = 14.dp) {
            Text("How to capture", style = MaterialTheme.typography.titleSmall)
            Text(
                "1. Plug the phone in and keep this screen open.\n" +
                    "2. Tap Scan bus, then select the IDs for wheel speeds (0x215), RPM and steering.\n" +
                    "3. Tap Record, then drive a clean pull from ~20 to ~60 mph, hold briefly, and coast back down in neutral.\n" +
                    "4. Work whatever makes the noise (speed, turns, braking). Gently weave left–right at the noisy speed.\n" +
                    "5. Tap Stop, then Export, and email the ZIP to yourself.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
        }
    }
}

private fun fmtDuration(seconds: Double): String {
    val s = seconds.toInt()
    return "%d:%02d".format(s / 60, s % 60)
}
