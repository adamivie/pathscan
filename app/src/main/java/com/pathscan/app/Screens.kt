package com.pathscan.app

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import android.content.ClipData
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.clickable
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import com.pathscan.app.dash.GlowButton
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pathscan.app.ui.GlassCard
import com.pathscan.app.ui.Tokens
import com.pathscan.core.Dtc
import com.pathscan.core.VinInfo
import com.pathscan.core.ModuleScanner
import com.pathscan.core.ProtocolLog
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

private typealias Conn = ScannerController.Connection

// ------------------------------------------------------------------------------ shared bits

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun NeedsVehicle(connection: Conn, modifier: Modifier, content: @Composable () -> Unit) {
    val ready = connection is ScannerController.Connection.Connected && connection.protocol != null
    if (ready) {
        content()
    } else {
        Column(modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Not connected to the vehicle", style = MaterialTheme.typography.titleMedium)
            Text("Plug the OBDLink into the connector under the dash, turn the ignition ON (engine can be off), then connect on the Connect tab.")
        }
    }
}

/** Test hook so screenshots can render a codes list without a live scan. */
@Composable
internal fun DtcRowPreview(dtc: Dtc, description: String, make: String?, extra: String? = null) =
    DtcRow(dtc, description, make, extra)

@Composable
private fun DtcRow(dtc: Dtc, description: String, make: String?, extra: String? = null) {
    var open by remember { mutableStateOf(false) }
    if (open) DtcActions(dtc, description, make) { open = false }
    Column(Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(dtc.displayCode, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.width(12.dp))
            Text(description, style = MaterialTheme.typography.bodyMedium)
        }
        val detail = listOfNotNull(dtc.failureText, dtc.statusText, extra)
        if (detail.isNotEmpty()) {
            Text(detail.joinToString(" · ").replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary)
        }
    }
}

/** Tap a code: copy it, or look it up on the web (the search sends only the code and the make). */
@Composable
private fun DtcActions(dtc: Dtc, description: String, make: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(dtc.displayCode) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(description)
                Text("${dtc.system} code" + if (dtc.isGeneric) " (standard SAE meaning)" else " (manufacturer-specific)", style = MaterialTheme.typography.bodySmall)
                dtc.failureText?.let { Text("Failure type: $it", style = MaterialTheme.typography.bodySmall) }
                dtc.statusText?.let { Text("Status: $it", style = MaterialTheme.typography.bodySmall) }
                dtc.status?.let { Text("Status byte ${ScannerController.hex(it)}", style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val q = Uri.encode(listOfNotNull(dtc.displayCode, make).joinToString(" "))
                context.startActivity(Intent(Intent.ACTION_VIEW, "https://www.google.com/search?q=$q".toUri()))
                onDismiss()
            }) { Text("Search the web") }
        },
        dismissButton = {
            TextButton(onClick = {
                val text = "${dtc.displayCode} $description"
                scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(dtc.displayCode, text))) }
                onDismiss()
            }) { Text("Copy") }
        },
    )
}

@Composable
private fun ConfirmDialog(title: String, body: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private val stamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

/** Writes [text] to the app cache and opens the Android share sheet for it. */
fun shareText(context: Context, baseName: String, text: String) {
    val dir = File(context.cacheDir, "exports").apply { mkdirs() }
    val file = File(dir, "$baseName-${LocalDateTime.now().format(stamp)}.txt")
    file.writeText(text)
    val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, file.name)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "Share ${file.name}"))
}

/** Writes raw [bytes] to the app cache under [fileName] and opens the share sheet (e.g. to email). */
fun shareBytes(context: Context, fileName: String, bytes: ByteArray, mimeType: String) {
    val dir = File(context.cacheDir, "exports").apply { mkdirs() }
    val file = File(dir, fileName)
    file.writeBytes(bytes)
    val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, file.name)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "Share ${file.name}"))
}

// ------------------------------------------------------------------------------ connect

@Composable
fun ConnectScreen(
    controller: ScannerController,
    connection: Conn,
    permissionGranted: Boolean,
    requestPermission: () -> Unit,
    openBluetoothSettings: () -> Unit,
    bondedDevices: () -> List<BluetoothDevice>,
    bluetoothOn: Boolean,
    requestBluetoothOn: () -> Unit,
    lastAdapter: Behavior,
    modifier: Modifier,
) {
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when (connection) {
            is ScannerController.Connection.Connected -> {
                Section("Adapter") {
                    val details by controller.adapterDetails.collectAsStateWithLifecycle()
                    Text(connection.deviceName)
                    Text(connection.adapter.deviceDescription ?: connection.adapter.elmVersion)
                    connection.adapter.batteryVoltage?.let { Text("Battery: $it") }
                    if (details.isEmpty()) {
                        TextButton(onClick = { controller.loadAdapterDetails() }) { Text("Show adapter details") }
                    } else {
                        details.forEach { (k, v) ->
                            Text(k, style = MaterialTheme.typography.labelMedium, color = Tokens.TextSecondary)
                            Text(v, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
                Section("Vehicle") {
                    if (connection.protocol != null) {
                        val details by controller.vehicleDetails.collectAsStateWithLifecycle()
                        val info = VinInfo.decode(connection.vin)
                        var confirmLookup by remember { mutableStateOf(false) }
                        controller.vehicleDescription()?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                        Text("Protocol: ${connection.protocol.label}")
                        Text("VIN: ${connection.vin ?: "not reported"}")
                        if (info != null && !info.checkDigitValid) {
                            Text("VIN check digit does not match (normal for some non-US vehicles)", style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary)
                        }
                        val d = details?.takeIf { it.vin == connection.vin }
                        if (d != null) {
                            d.fields.forEach { (k, v) ->
                                Row {
                                    Text(k, style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary, modifier = Modifier.width(96.dp))
                                    Text(v, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            Text("Source: NHTSA vPIC", style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted)
                        } else if (connection.vin != null) {
                            OutlinedButton(onClick = { confirmLookup = true }) { Text("Look up model, trim and engine") }
                        }
                        if (confirmLookup) {
                            ConfirmDialog(
                                title = "Look up this VIN online?",
                                body = "PathScan will send the VIN (${connection.vin}) to NHTSA's public vehicle database " +
                                    "(vpic.nhtsa.dot.gov) to get the model, trim and engine. Nothing else is sent. " +
                                    "The result is saved on this phone so it is only looked up once.",
                                confirm = "Look up",
                                onConfirm = { controller.lookupVinOnline() },
                                onDismiss = { confirmLookup = false },
                            )
                        }
                    } else {
                        Text(connection.vehicleError ?: "Vehicle not detected yet")
                        Button(onClick = { controller.retryVehicle() }) { Text("Try vehicle again") }
                    }
                }
                OutlinedButton(onClick = { controller.disconnect() }) { Text("Disconnect") }
            }
            is ScannerController.Connection.Connecting -> Text("Connecting to ${connection.deviceName}…")
            ScannerController.Connection.Disconnected -> {
                if (permissionGranted && !bluetoothOn) {
                    Section("Bluetooth is off") {
                        Text("Turn Bluetooth on to reach the OBDLink.")
                        GlowButton("Turn on Bluetooth", enabled = true, onClick = requestBluetoothOn)
                    }
                }
                val remembered = lastAdapter.lastAdapterAddress?.let { addr ->
                    if (permissionGranted && bluetoothOn) bondedDevices().firstOrNull { it.address == addr } else null
                }
                if (remembered != null) {
                    Section("Last adapter") {
                        Text(lastAdapter.lastAdapterName ?: remembered.address, style = MaterialTheme.typography.bodyLarge)
                        GlowButton("Reconnect", enabled = true, onClick = { controller.connect(remembered) })
                    }
                }
                if (!permissionGranted) {
                    Section("Bluetooth permission needed") {
                        Text("PathScan needs permission to talk to your paired OBDLink. It does not scan for or locate other devices.")
                        Button(onClick = requestPermission) { Text("Grant permission") }
                    }
                } else {
                    var refresh by remember { mutableIntStateOf(0) }
                    val devices = remember(refresh, permissionGranted) { bondedDevices() }
                    val sorted = devices.sortedByDescending { ScannerController.deviceName(it).contains("OBD", ignoreCase = true) }
                    Section("Paired adapters") {
                        if (sorted.isEmpty()) {
                            Text("No paired Bluetooth devices. Pair the OBDLink MX+ first: press its connect button, then pair it in Android Bluetooth settings.")
                        }
                        sorted.forEach { d ->
                            val name = ScannerController.deviceName(d)
                            OutlinedButton(onClick = { controller.connect(d) }, modifier = Modifier.fillMaxWidth()) {
                                Text("$name  (${d.address})")
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = openBluetoothSettings) { Text("Bluetooth settings") }
                            TextButton(onClick = { refresh++ }) { Text("Refresh") }
                        }
                    }
                }
                Section("Before you connect") {
                    Text("1. Plug the OBDLink into the diagnostic connector under the dash.")
                    Text("2. Turn the ignition ON. The engine can be off for reading codes.")
                    Text("3. Tap your adapter above. The first connection to a K-line vehicle can take 10-20 seconds while the protocol is detected.")
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------ engine

@Composable
fun EngineScreen(controller: ScannerController, connection: Conn, modifier: Modifier) {
    NeedsVehicle(connection, modifier) {
        val state by controller.engine.collectAsStateWithLifecycle()
        val busy by controller.busy.collectAsStateWithLifecycle()
        val context = LocalContext.current
        var confirmClear by remember { mutableStateOf(false) }

        Column(
            modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { controller.readEngine() }, enabled = busy == null) { Text("Read codes") }
                OutlinedButton(onClick = { confirmClear = true }, enabled = busy == null && state.readAt != null) { Text("Clear codes") }
                OutlinedButton(onClick = { shareText(context, "pathscan-report", controller.reportText()) }, enabled = state.readAt != null) { Text("Share") }
            }
            if (state.readAt == null) {
                Text("Tap Read codes to read stored, pending and permanent codes, the check-engine light status, readiness monitors and the freeze frame.")
            }
            state.monitors.forEach { m ->
                Section("Check-engine light: ${if (m.milOn) "ON" else "off"}") {
                    Text("${m.storedCodeCount} code(s) reported by ECU ${ScannerController.hex(m.source)}")
                    Spacer(Modifier.height(4.dp))
                    Text("Readiness monitors", fontWeight = FontWeight.SemiBold)
                    m.monitors.forEach {
                        Row {
                            Text(it.name, Modifier.weight(1f))
                            Text(
                                if (it.complete) "ready" else "not ready",
                                color = if (it.complete) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
            state.codes?.let { c ->
                CodeSection("Stored codes", c.stored, controller)
                CodeSection("Pending codes", c.pending, controller)
                c.permanent?.let { CodeSection("Permanent codes", it, controller) }
            }
            state.freezeFrames.forEach { f ->
                Section("Freeze frame (${f.trigger.code})") {
                    if (f.values.isEmpty()) Text("No freeze-frame values returned")
                    f.values.forEach { (pid, v) ->
                        Row {
                            Text(pid.name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text(pid.format(v), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        if (confirmClear) {
            ConfirmDialog(
                title = "Clear engine codes?",
                body = "This turns off the check-engine light and also erases the freeze frame and resets every readiness monitor to \"not ready\". " +
                    "The vehicle will fail an emissions inspection until it has been driven enough to complete them again. " +
                    "The ignition should be ON with the engine OFF. If the fault is still present the code will come back.",
                confirm = "Clear codes",
                onConfirm = { controller.clearEngine() },
                onDismiss = { confirmClear = false },
            )
        }
    }
}

@Composable
private fun CodeSection(title: String, codes: Map<Int, List<Dtc>>, controller: ScannerController) {
    val all = codes.flatMap { (src, list) -> list.map { src to it } }
    Section("$title (${all.size})") {
        if (all.isEmpty()) Text("None")
        all.forEach { (src, d) ->
            DtcRow(d, controller.describe(d), controller.make, if (codes.size > 1) "ECU ${ScannerController.hex(src)}" else null)
        }
    }
}

// ------------------------------------------------------------------------------ modules

@Composable
fun ModulesScreen(controller: ScannerController, connection: Conn, modifier: Modifier) {
    var mode by rememberSaveable { mutableIntStateOf(0) }
    NeedsVehicle(connection, modifier) {
        val behavior by controller.behavior.collectAsStateWithLifecycle()
        val imperial = com.pathscan.app.ui.LocalAppStyle.current.imperial
        // Data-driven tabs so hiding a tab (HVAC, which is useless without an imported definition)
        // doesn't shift the others' indices. HVAC appears only in advanced as-built mode.
        val tabs: List<Pair<String, @Composable (Modifier) -> Unit>> = buildList {
            add("Modules" to @Composable { m: Modifier -> ModuleScanPane(controller, m) })
            add("CAN monitor" to @Composable { m: Modifier -> CanMonitorScreen(controller, m) })
            add("Noise" to @Composable { m: Modifier -> NoiseCapturePane(controller, m) })
            add("Battery" to @Composable { m: Modifier -> BatteryPane(controller, m) })
            add("Odometer" to @Composable { m: Modifier -> OdometerPane(controller, imperial, m) })
            add("Bus health" to @Composable { m: Modifier -> BusHealthPane(controller, m) })
            if (behavior.advancedAsBuilt) add("HVAC" to @Composable { m: Modifier -> HvacPane(controller, m) })
            add("PATS" to @Composable { m: Modifier -> PatsPane(controller, m) })
            add("GPS" to @Composable { m: Modifier -> GpsPane(controller, m) })
            add("Heavy-duty" to @Composable { m: Modifier -> HeavyDutyPane(controller, m) })
        }
        val sel = mode.coerceIn(0, tabs.size - 1)
        Column(modifier) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                tabs.forEachIndexed { i, (label, _) ->
                    FilterChip(selected = sel == i, onClick = { mode = i }, label = { Text(label) })
                }
            }
            tabs[sel].second(Modifier.weight(1f))
        }
    }
}

@Composable
private fun ModuleScanPane(controller: ScannerController, modifier: Modifier) {
    run {
        val state by controller.modules.collectAsStateWithLifecycle()
        val busy by controller.busy.collectAsStateWithLifecycle()
        val behavior by controller.behavior.collectAsStateWithLifecycle()
        val context = LocalContext.current
        var includeCan by rememberSaveable { mutableStateOf(true) }
        var includeKLine by rememberSaveable { mutableStateOf(false) }
        var includeMsCan by rememberSaveable { mutableStateOf(false) }
        var includeSwCan by rememberSaveable { mutableStateOf(false) }
        var full by rememberSaveable { mutableStateOf(false) }
        var slowInit by rememberSaveable { mutableStateOf(false) }
        var clearTarget by remember { mutableStateOf<ModuleScanner.Module?>(null) }
        var confirmClearAll by remember { mutableStateOf(false) }

        Column(
            modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Section("Module scan (experimental)") {
                Text(
                    "Finds the vehicle's other control modules (ABS, airbags, body, cluster…) and reads their trouble codes. " +
                        "Makers do not publish their module maps, so the scan tries each likely address and records exactly what answers. " +
                        "Only read requests are sent. After a scan, share the log so the module map can be refined.",
                    style = MaterialTheme.typography.bodySmall,
                )
                CheckRow("CAN bus modules (recommended, ~1 min)", includeCan) { includeCan = it }
                CheckRow("Ford medium-speed CAN modules (pins 3/11, OBDLink MX+/EX)", includeMsCan) { includeMsCan = it }
                CheckRow("GM single-wire CAN modules (pin 1, experimental)", includeSwCan) { includeSwCan = it }
                CheckRow("K-line modules", includeKLine) { includeKLine = it }
                if (includeKLine) {
                    Text(
                        "K-line probing can leave the engine's K-line busy until you turn the ignition off for 10 seconds and back on.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    CheckRow("Full K-line address sweep (slow, ~5-10 min)", full) { full = it }
                    CheckRow("Also try 5-baud init (slower)", slowInit) { slowInit = it }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { controller.scanModules(includeCan, includeKLine, full, slowInit, includeMsCan, includeSwCan) },
                        enabled = busy == null && (includeCan || includeKLine || includeMsCan || includeSwCan),
                    ) { Text("Scan modules") }
                    OutlinedButton(onClick = { shareText(context, "pathscan-report", controller.reportText()) }, enabled = state.scannedAt != null) { Text("Share") }
                }
            }
            if (state.modules.isNotEmpty()) {
                Section("Remembered modules") {
                    Text(
                        "This vehicle's module list is saved by VIN, so you don't rescan every time — on connect it loads " +
                            "from memory and the codes are re-read automatically. Topology is remembered; fault codes are " +
                            "always read fresh.",
                        style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
                    )
                    if (state.cached) {
                        Text("Loaded from memory — refreshing codes…", style = MaterialTheme.typography.bodySmall, color = Tokens.Warning)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlowButton("Rescan known modules", enabled = busy == null, onClick = { controller.refreshModuleCodes() })
                        OutlinedButton(onClick = { controller.forgetRememberedModules() }, enabled = busy == null) { Text("Forget") }
                    }
                    Text(
                        "Rescan re-reads every known module's codes without the slow discovery sweep.",
                        style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted,
                    )
                    OutlinedButton(
                        onClick = { confirmClearAll = true },
                        enabled = busy == null && state.modules.isNotEmpty(),
                    ) { Text("Clear all fault codes") }
                }
            }
            state.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            val configState by controller.config.collectAsStateWithLifecycle()
            val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                if (uri != null) {
                    val json = runCatching { context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } }.getOrNull()
                    if (json == null) controller.toast("Could not read that file")
                    else controller.importDefinition(json)?.let { controller.toast(it) }
                }
            }
            val abFile by controller.abFile.collectAsStateWithLifecycle()
            val abLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                if (uri != null) {
                    val text = runCatching { context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } }.getOrNull()
                    if (text == null) controller.toast("Could not read that file")
                    else controller.importAsBuiltFile(text)?.let { controller.toast(it) } ?: controller.toast("As-built file loaded")
                }
            }
            Section("Ford as-built file (.ab)") {
                Text(
                    "Import Ford's official as-built file for your VIN — the factory configuration straight from Ford. " +
                        "Tap \"Get from Ford\" to open the Motorcraft As-Built page with your VIN copied ready to paste; " +
                        "download the file and open it (it opens straight into PathScan). Every row's checksum is verified " +
                        "on import, and with a definition loaded the settings are decoded. Works offline once downloaded.",
                    style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val vin = controller.vin()
                    GlowButton("Get from Ford", enabled = true, onClick = {
                        if (vin != null) {
                            val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("VIN", vin))
                        }
                        runCatching {
                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://www.motorcraftservice.com/AsBuilt")))
                        }.onFailure { controller.toast("Couldn't open a browser") }
                        controller.toast(
                            if (vin != null) "VIN copied — paste it on the Ford page, download, then open the .ab"
                            else "Connect to the vehicle first to copy your VIN",
                        )
                    })
                    OutlinedButton(onClick = { abLauncher.launch("*/*") }) { Text(if (abFile == null) "Import .ab file" else "Replace .ab file") }
                }
                abFile?.let { f ->
                    val ok = f.checksumFailures == 0
                    GlassCard(Modifier.fillMaxWidth(), highlight = if (ok) null else Tokens.Warning) {
                        f.vin?.let { Text("VIN: $it", style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace) }
                        Text("${f.modules} modules · ${f.rows} rows", style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary)
                        Text(
                            if (ok) "✓ all ${f.rows} row checksums verified"
                            else "${f.checksumFailures} of ${f.rows} rows don't match the standard checksum — common with Ford as-built (FORScan shows these too); still imported",
                            style = MaterialTheme.typography.bodySmall, color = if (ok) Tokens.TextSecondary else Tokens.Warning,
                        )
                        if (f.partNumbers.isNotEmpty()) {
                            HorizontalDivider()
                            Text("Part numbers", style = MaterialTheme.typography.labelMedium)
                            f.partNumbers.take(12).forEach { (code, value) ->
                                Row {
                                    Text(code, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.width(56.dp))
                                    Text(value, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Tokens.TextSecondary)
                                }
                            }
                        }
                        if (f.decoded.isEmpty()) {
                            Text(
                                if (behavior.advancedAsBuilt) "Blocks imported. To label them, import a definition below — a small JSON decode map (.json), not another .ab."
                                else "Blocks imported (VIN, part numbers and checksums above). Labeling the individual settings needs an imported definition; turn on \"Advanced as-built decoding\" in Settings if you have one.",
                                style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted,
                            )
                        } else {
                            HorizontalDivider()
                            f.decoded.forEach { (label, blocks) ->
                                Text(label, style = MaterialTheme.typography.labelMedium)
                                blocks.forEach { blk ->
                                    blk.fields.forEach { fld ->
                                        Row(Modifier.fillMaxWidth()) {
                                            Text(fld.field.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                            Text(fld.label, style = MaterialTheme.typography.bodySmall, color = Tokens.TextPrimary)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (state.modules.isNotEmpty() && behavior.advancedAsBuilt) {
                Section("Decode configuration (as-built)") {
                    Text(
                        "The .ab above holds the raw bytes. To turn them into named settings you also import a " +
                            "\"definition\" — a small JSON file (.json) that lists what each byte means. It is NOT another " +
                            ".ab and NOT a service-manual PDF. PathScan ships no bit meanings, so import one from a source " +
                            "you trust (a FORScan as-built export or a verified community table). Tap \"Format example\" to " +
                            "see the exact JSON layout. Read-only; nothing is written.",
                        style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
                    )
                    configState.definitionName?.let { Text("Loaded: $it", style = MaterialTheme.typography.bodySmall) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { importLauncher.launch("application/json") }) { Text("Import definition (.json)") }
                        OutlinedButton(onClick = { shareText(context, "pathscan-definition-template", com.pathscan.app.AsBuiltDefParser.template) }) { Text("Format example") }
                    }
                    if (configState.definitionName != null) {
                        GlowButton("Decode configuration", enabled = busy == null, onClick = { controller.readConfiguration() })
                    }
                }
            }
            if (state.modules.isNotEmpty()) {
                val withFaults = state.modules.count { it.faults.isNotEmpty() }
                Text(
                    "${state.modules.size} modules answered · $withFaults with fault codes",
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            state.modules.sortedByDescending { it.faults.size }.forEach { m ->
                Section(m.label) {
                    Text("Likely role: ${m.roleGuess}", style = MaterialTheme.typography.bodySmall)
                    Text("Connected by: ${m.initMethod}", style = MaterialTheme.typography.bodySmall)
                    if (m.nissanSession) {
                        Text("Nissan diagnostic session: accepted", style = MaterialTheme.typography.bodySmall)
                    }
                    m.identification?.let { Text("Identification: $it", style = MaterialTheme.typography.bodySmall) }
                    m.config?.identity?.takeIf { it.isNotEmpty() }?.let { cfg ->
                        HorizontalDivider()
                        Text("Configuration", style = MaterialTheme.typography.labelLarge, color = Tokens.TextSecondary)
                        cfg.forEach { v ->
                            Row {
                                Text(v.name, style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary, modifier = Modifier.width(132.dp))
                                Text(v.decoded, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                    Text(m.dtcNote, style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider()
                    var showAll by remember(m.label) { mutableStateOf(false) }
                    if (m.dtcService != null && m.faults.isEmpty()) Text("No fault codes")
                    (if (showAll) m.dtcs else m.faults).forEach { d ->
                        DtcRow(d, controller.describe(d), controller.make, d.status?.let { "status byte ${ScannerController.hex(it)}" })
                    }
                    if (m.notRunCount > 0) {
                        TextButton(onClick = { showAll = !showAll }) {
                            Text(if (showAll) "Hide entries that are not faults" else "${m.notRunCount} more listed whose test has not run yet (not faults)")
                        }
                    }
                    if (m.dtcService != null && m.faults.isNotEmpty()) {
                        OutlinedButton(onClick = { clearTarget = m }, enabled = busy == null) { Text("Clear this module's codes") }
                    }
                    configState.decoded[m.label]?.forEach { blk ->
                        HorizontalDivider()
                        ConfigBlockEditor(controller, m, blk)
                    }
                    if (m.exchanges.isNotEmpty()) {
                        var open by remember(m.label) { mutableStateOf(false) }
                        TextButton(onClick = { open = !open }) { Text(if (open) "Hide exchanges" else "Show exchanges") }
                        if (open) {
                            m.exchanges.forEach {
                                Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }

        clearTarget?.let { m ->
            ConfirmDialog(
                title = "Clear codes in ${m.label}?",
                body = "Sends the standard clear-diagnostic-information request to this one module only. " +
                    "Ignition ON, engine OFF. If the fault is still present the code (and any warning light) will return. " +
                    "Write the codes down or share the report first.",
                confirm = "Clear",
                onConfirm = { controller.clearModule(m) },
                onDismiss = { clearTarget = null },
            )
        }

        if (confirmClearAll) {
            ConfirmDialog(
                title = "Clear all fault codes?",
                body = "Sends the clear request to the engine and every discovered module, then re-reads them. " +
                    "Ignition ON, engine OFF. Codes for faults that are still present (like an active airbag circuit) " +
                    "will come straight back — that is expected and tells you which faults are real. Share the report first " +
                    "so you keep a record.",
                confirm = "Clear all",
                onConfirm = { controller.clearAllCodes() },
                onDismiss = { confirmClearAll = false },
            )
        }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

// ------------------------------------------------------------------------------ log + console

@Composable
fun LogScreen(controller: ScannerController, connection: Conn, modifier: Modifier) {
    val entries by controller.log.entries.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var input by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) listState.scrollToItem(entries.size - 1)
    }

    Column(modifier.padding(horizontal = 8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
            Button(onClick = {
                shareText(context, "pathscan-log", controller.log.export(controller.sessionHeader() + "\n\n" + controller.reportText()))
            }) { Text("Share log") }
            OutlinedButton(onClick = { controller.log.clear() }) { Text("Clear") }
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f), contentPadding = PaddingValues(bottom = 8.dp)) {
            items(entries.size) { i ->
                val e = entries[i]
                Text(
                    ProtocolLog.format(e),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = when (e.kind) {
                        ProtocolLog.Kind.TX -> MaterialTheme.colorScheme.primary
                        ProtocolLog.Kind.ERROR -> MaterialTheme.colorScheme.error
                        ProtocolLog.Kind.WARN -> Color(0xFFC77700)
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
            }
        }
        if (connection is ScannerController.Connection.Connected) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it.uppercase() },
                label = { Text("Console (AT command or read request, e.g. 0100)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    if (input.isNotBlank()) controller.console(input, allowClear = false)
                    input = ""
                }),
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
        }
    }
}

/**
 * Shows one decoded configuration block. In active mode, fields that have labelled options can be
 * changed (tap to cycle) and written back through the guided read-modify-write-verify flow, after
 * a confirmation that shows the exact old -> new change. Read-only otherwise.
 */
@Composable
private fun ConfigBlockEditor(controller: ScannerController, module: com.pathscan.core.ModuleScanner.Module, blk: com.pathscan.core.DecodedBlock) {
    val active = controller.activeMode
    var edits by remember(blk.block.did, module.label) { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var confirm by remember { mutableStateOf(false) }
    val busy by controller.busy.collectAsStateWithLifecycle()

    Text("${blk.block.name}  (DID ${blk.block.didHex})", style = MaterialTheme.typography.labelLarge, color = Tokens.TextSecondary)
    if (blk.fields.isEmpty()) Text("No decodable fields in this block", style = MaterialTheme.typography.bodySmall)
    blk.fields.forEach { fld ->
        val options = fld.field.values
        val pending = edits[fld.field.name]
        val shownValue = pending ?: fld.value
        val shownLabel = options[shownValue] ?: shownValue.toString()
        val editable = active && options.size > 1
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(fld.field.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            if (editable) {
                OutlinedButton(onClick = {
                    val keys = options.keys.sorted()
                    val next = keys[(keys.indexOf(shownValue).coerceAtLeast(0) + 1) % keys.size]
                    edits = if (next == fld.value) edits - fld.field.name else edits + (fld.field.name to next)
                }) {
                    Text(shownLabel, color = if (pending != null) Tokens.Warning else Tokens.TextPrimary)
                }
            } else {
                Text(shownLabel, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = Tokens.TextPrimary)
            }
        }
    }
    if (active && edits.isNotEmpty()) {
        com.pathscan.app.dash.GlowButton("Write changes", enabled = busy == null, onClick = { confirm = true })
    } else if (!active && blk.fields.any { it.field.values.size > 1 }) {
        Text("Turn on Active mode in Settings to change these.", style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted)
    }

    if (confirm) {
        val lines = edits.entries.joinToString("\n") { (name, v) ->
            val fld = blk.fields.first { it.field.name == name }
            val oldLabel = fld.field.values[fld.value] ?: fld.value.toString()
            val newLabel = fld.field.values[v] ?: v.toString()
            "• $name: $oldLabel -> $newLabel"
        }
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Write to ${module.label}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("This writes to ${blk.block.name} (DID ${blk.block.didHex}):")
                    Text(lines, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    Text("The original bytes are saved to a backup file first. Only the bits for these settings change; the module is read back to confirm.", style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary)
                    Text("Make sure the ignition is on and the battery is healthy. Do not interrupt the write.", style = MaterialTheme.typography.bodySmall, color = Tokens.Warning)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    controller.writeConfigField(module, blk.block, edits)
                    edits = emptyMap()
                }) { Text("Write") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }

    val writeState by controller.write.collectAsStateWithLifecycle()
    writeState.last?.let { outcome ->
        if (writeState.backupPath != null) {
            val context = LocalContext.current
            TextButton(onClick = {
                runCatching { java.io.File(writeState.backupPath!!).readText() }.getOrNull()?.let {
                    shareText(context, "pathscan-backup", it)
                }
            }) { Text("Share last backup") }
        }
    }
}
