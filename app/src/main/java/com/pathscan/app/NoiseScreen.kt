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
import com.pathscan.core.NoiseSignals

/**
 * Noise capture: records cabin audio together with vehicle data (RPM, speed, per-wheel speed and
 * steering angle, decoded from the loaded DBC) on one timebase, and exports a ZIP to analyze
 * off-device. No analysis happens here — the phone only captures and packages.
 */
@Composable
fun NoiseCapturePane(controller: ScannerController, modifier: Modifier) {
    val state by controller.capture.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    val dbc by controller.dbc.collectAsStateWithLifecycle()
    val accent = LocalAppStyle.current.accent
    val context = LocalContext.current
    var bus by rememberSaveable { mutableStateOf(CanBus.HS) }
    var note by rememberSaveable { mutableStateOf("") }

    fun hasMic() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) controller.startNoiseCapture(bus) else controller.toast("Microphone permission is needed to capture audio")
    }

    Column(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Spacer(Modifier.width(1.dp))
        GlassCard(Modifier.fillMaxWidth(), padding = 14.dp) {
            Text("Noise capture", style = MaterialTheme.typography.titleMedium)
            Text(
                "Records cabin audio together with RPM, vehicle speed, each wheel's speed and steering angle, all " +
                    "on one clock. Export the ZIP and send it for analysis — the app only captures, it doesn't analyze.",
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
                    GlowButton("Stop", enabled = true, onClick = { controller.stopNoiseCapture() })
                } else {
                    GlowButton(
                        "Record",
                        enabled = busy == null,
                        onClick = { if (hasMic()) controller.startNoiseCapture(bus) else micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    )
                }
                if (state.running) {
                    Text("● REC  ${fmtDuration(state.seconds)}  ·  ${state.frames} frames", color = accent, style = MaterialTheme.typography.labelLarge)
                }
            }

            // Which data channels are actually flowing (named via the DBC).
            if (state.running || state.channelCounts.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    CHANNEL_LABELS.forEach { (key, label) ->
                        val n = state.channelCounts[key] ?: 0
                        FilterChip(
                            selected = n > 0, enabled = false, onClick = {},
                            label = { Text(if (n > 0) "$label ✓" else label) },
                        )
                    }
                }
            }

            if (!state.haveDbc) {
                Text(
                    "No DBC loaded: audio and raw CAN are still captured (I can decode the wheels/steering from the raw " +
                        "frames later), but loading a DBC below names them live so you can see them flowing.",
                    style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    com.pathscan.core.DbcPresets.all.forEach { preset ->
                        FilterChip(
                            selected = dbc?.source == preset.label, enabled = !state.running,
                            onClick = { controller.importDbcPreset(preset.id)?.let { controller.toast(it) } ?: controller.toast("Loaded ${preset.label}") },
                            label = { Text(preset.label) },
                        )
                    }
                }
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
                    "2. Load a DBC above (Ford/Nissan preset) so the wheels and steering are named.\n" +
                    "3. Tap Record, then drive a clean pull from ~20 to ~60 mph, hold briefly, and coast back down in neutral.\n" +
                    "4. Work whatever makes the noise (speed, turns, braking). Gently weave left–right at the noisy speed.\n" +
                    "5. Tap Stop, then Export, and email the ZIP to yourself.",
                style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
            )
        }
    }
}

private val CHANNEL_LABELS: List<Pair<String, String>> = listOf(
    NoiseSignals.RPM to "RPM",
    NoiseSignals.VEHICLE_SPEED to "Speed",
    NoiseSignals.WHEEL_FL to "Whl FL",
    NoiseSignals.WHEEL_FR to "Whl FR",
    NoiseSignals.WHEEL_RL to "Whl RL",
    NoiseSignals.WHEEL_RR to "Whl RR",
    NoiseSignals.STEERING_ANGLE to "Steering",
)

private fun fmtDuration(seconds: Double): String {
    val s = seconds.toInt()
    return "%d:%02d".format(s / 60, s % 60)
}
