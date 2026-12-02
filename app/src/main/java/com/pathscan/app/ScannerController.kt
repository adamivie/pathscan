package com.pathscan.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import com.pathscan.core.AdapterDisconnectedException
import com.pathscan.core.AdapterInfo
import com.pathscan.core.CodeReadResult
import com.pathscan.core.CommandPolicy
import com.pathscan.core.Dtc
import com.pathscan.core.DtcDatabase
import com.pathscan.core.ElmLink
import com.pathscan.core.ElmTimeoutException
import com.pathscan.core.FreezeFrame
import com.pathscan.core.LiveValue
import com.pathscan.core.ModuleScanner
import com.pathscan.core.MonitorStatus
import com.pathscan.core.ObdProtocol
import com.pathscan.core.ObdSession
import com.pathscan.core.ProtocolLog
import com.pathscan.core.VehicleNotConnectedException
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the adapter connection and runs one diagnostic operation at a time.
 * All state is exposed as flows for the Compose UI.
 */
class ScannerController(private val context: Context) {

    sealed interface Connection {
        data object Disconnected : Connection
        data class Connecting(val deviceName: String) : Connection
        data class Connected(
            val deviceName: String,
            val adapter: AdapterInfo,
            val protocol: ObdProtocol?,
            val vin: String?,
            val vehicleError: String?,
        ) : Connection
    }

    data class Busy(val label: String, val progress: ModuleScanner.Progress? = null)

    data class EngineState(
        val monitors: List<MonitorStatus> = emptyList(),
        val codes: CodeReadResult? = null,
        val freezeFrames: List<FreezeFrame> = emptyList(),
        val readAt: LocalDateTime? = null,
    )

    data class ModuleState(
        val modules: List<ModuleScanner.Module> = emptyList(),
        val notes: List<String> = emptyList(),
        val scannedAt: LocalDateTime? = null,
        val lastScanUsedSlowInit: Boolean = false,
    )

    val log = ProtocolLog()
    val dtcDb: DtcDatabase by lazy { DtcDatabase.load() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _connection = MutableStateFlow<Connection>(Connection.Disconnected)
    val connection: StateFlow<Connection> = _connection.asStateFlow()

    private val _busy = MutableStateFlow<Busy?>(null)
    val busy: StateFlow<Busy?> = _busy.asStateFlow()

    private val _engine = MutableStateFlow(EngineState())
    val engine: StateFlow<EngineState> = _engine.asStateFlow()

    private val _modules = MutableStateFlow(ModuleState())
    val modules: StateFlow<ModuleState> = _modules.asStateFlow()

    private val _live = MutableStateFlow<List<LiveValue>>(emptyList())
    val live: StateFlow<List<LiveValue>> = _live.asStateFlow()

    private val _liveRunning = MutableStateFlow(false)
    val liveRunning: StateFlow<Boolean> = _liveRunning.asStateFlow()

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    private var link: ElmLink? = null
    private var obd: ObdSession? = null
    private var scanner: ModuleScanner? = null
    private var job: Job? = null
    private var connectJob: Job? = null

    // ------------------------------------------------------------------ connection

    @SuppressLint("MissingPermission") // the UI only calls this after the permission is granted
    fun connect(device: BluetoothDevice) {
        if (_connection.value !is Connection.Disconnected) return
        val name = deviceName(device)
        _connection.value = Connection.Connecting(name)
        log.info("connecting to $name (${device.address})")
        connectJob = scope.launch {
            try {
                val transport = withContext(Dispatchers.IO) { BluetoothTransport.connect(device) }
                val l = ElmLink(transport, log, scope)
                val session = ObdSession(l)
                link = l
                obd = session
                scanner = ModuleScanner(session)
                val info = session.initializeAdapter()
                _connection.value = Connection.Connected(name, info, null, null, null)
                attachVehicle()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("connect failed: ${e.message}")
                teardown()
                say("Could not connect to $name: ${e.message}")
            }
        }
    }

    /** (Re)tries talking to the vehicle; the adapter stays connected if this fails. */
    fun retryVehicle() = runSimple("Connecting to vehicle") { attachVehicle() }

    private suspend fun attachVehicle() {
        val session = obd ?: return
        val current = _connection.value as? Connection.Connected ?: return
        _busy.value = Busy("Detecting vehicle protocol (ignition must be on)")
        try {
            val protocol = session.connectVehicle()
            val vin = try {
                session.readVin()
            } catch (e: ElmTimeoutException) {
                null
            }
            _connection.value = current.copy(protocol = protocol, vin = vin, vehicleError = null)
            say("Connected: ${protocol.label}")
        } catch (e: VehicleNotConnectedException) {
            _connection.value = current.copy(protocol = null, vehicleError = e.message)
        } finally {
            _busy.value = null
        }
    }

    fun disconnect() {
        connectJob?.cancel()
        job?.cancel()
        teardown()
        log.info("disconnected")
    }

    private fun teardown() {
        _liveRunning.value = false
        link?.close()
        link = null
        obd = null
        scanner = null
        _busy.value = null
        _connection.value = Connection.Disconnected
    }

    // ------------------------------------------------------------------ operations

    fun cancel() {
        job?.cancel()
    }

    fun readEngine() = runOp("Reading engine codes") { session, _ ->
        val monitors = session.readMonitorStatus()
        val codes = session.readCodes()
        _busy.value = Busy("Reading freeze frame")
        val ff = session.readFreezeFrames()
        _engine.value = EngineState(monitors, codes, ff, LocalDateTime.now())
        val n = codes.stored.values.sumOf { it.size }
        say(if (n == 0) "No stored engine codes" else "$n stored engine code(s)")
    }

    fun clearEngine() = runOp("Clearing engine codes") { session, _ ->
        val ok = session.clearCodes()
        say(if (ok) "Engine codes cleared" else "The ECM did not confirm the clear (engine running?)")
        _engine.value = EngineState()
        val monitors = session.readMonitorStatus()
        val codes = session.readCodes()
        _engine.value = EngineState(monitors, codes, emptyList(), LocalDateTime.now())
    }

    /**
     * CAN first: it only talks to modules that answer and cannot disturb the K-line. The K-line
     * scan is opt-in because a wake-up aimed at the wrong address can leave the line busy until
     * the ignition is cycled.
     */
    fun scanModules(includeCan: Boolean, includeKLine: Boolean, fullKLine: Boolean, slowInit: Boolean) =
        runOp("Scanning modules") { _, sc ->
            if (!includeCan && !includeKLine) {
                say("Pick CAN, K-line, or both")
                return@runOp
            }
            val onProgress: (ModuleScanner.Progress) -> Unit = { p -> _busy.update { Busy("Scanning modules", p) } }
            _modules.value = ModuleState(scannedAt = LocalDateTime.now(), lastScanUsedSlowInit = slowInit)
            if (includeCan) {
                val can = sc.scanCan(ModuleScanner.canRequestIds, onProgress)
                _modules.update { it.copy(modules = it.modules + can.modules, notes = it.notes + can.notes) }
            }
            if (includeKLine) {
                val addresses = if (fullKLine) ModuleScanner.fullKLineAddresses else ModuleScanner.quickKLineAddresses
                val kline = sc.scanKLine(addresses, slowInit, onProgress)
                _modules.update { it.copy(modules = it.modules + kline.modules, notes = it.notes + kline.notes) }
            }
            say("Found ${_modules.value.modules.size} module(s)")
        }

    fun clearModule(module: ModuleScanner.Module) = runOp("Clearing ${module.label}") { _, sc ->
        val ok = when (module.bus) {
            ModuleScanner.Bus.KLINE -> sc.clearKLineModule(module.address, _modules.value.lastScanUsedSlowInit)
            ModuleScanner.Bus.CAN -> sc.clearCanModule(module)
        }
        say(if (ok) "Codes cleared in ${module.label}. Rescan to confirm." else "${module.label} did not confirm the clear (see log)")
    }

    fun startLive() {
        if (_liveRunning.value) return
        runOp("Live data") { session, _ ->
            val pids = session.livePidsFor()
            if (pids.isEmpty()) {
                say("The ECU reported no supported live-data parameters")
                return@runOp
            }
            _liveRunning.value = true
            try {
                while (isActive) {
                    _live.value = session.readLive(pids)
                    delay(250)
                }
            } finally {
                _liveRunning.value = false
            }
        }
    }

    fun stopLive() = cancel()

    fun console(input: String, allowClear: Boolean) {
        val l = link ?: return say("Not connected")
        if (job?.isActive == true) return say("Wait for the current operation to finish")
        job = scope.launch {
            try {
                l.console(input, allowClear)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun runOp(label: String, block: suspend CoroutineScope.(ObdSession, ModuleScanner) -> Unit) {
        val session = obd
        val sc = scanner
        if (session == null || sc == null) return say("Connect to the adapter first")
        if (job?.isActive == true) return say("Busy: ${_busy.value?.label ?: "working"}")
        job = scope.launch {
            _busy.value = Busy(label)
            try {
                block(session, sc)
            } catch (e: CancellationException) {
                log.info("$label cancelled")
            } catch (e: AdapterDisconnectedException) {
                log.error("adapter connection lost")
                teardown()
                say("Adapter connection lost")
            } catch (e: CommandPolicy.Violation) {
                say(e.message ?: "Request refused by safety policy")
            } catch (e: VehicleNotConnectedException) {
                say(e.message ?: "Vehicle not connected")
            } catch (e: IOException) {
                log.error("$label failed: ${e.message}")
                say("$label failed: ${e.message}")
            } finally {
                _busy.value = null
            }
        }
    }

    private fun runSimple(label: String, block: suspend () -> Unit) = runOp(label) { _, _ -> block() }

    private fun say(text: String) {
        _messages.trySend(text)
    }

    // ------------------------------------------------------------------ reports

    fun describe(dtc: Dtc): String = dtcDb.describe(dtc)

    fun reportText(): String = buildString {
        appendLine("PathScan report — ${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))}")
        appendLine(sessionHeader())
        appendLine()
        val e = _engine.value
        appendLine("ENGINE (generic OBD-II)")
        if (e.readAt == null) appendLine("  not read")
        e.monitors.forEach { m ->
            appendLine("  ECU ${hex(m.source)}: check-engine light ${if (m.milOn) "ON" else "off"}, ${m.storedCodeCount} code(s) reported")
            m.monitors.forEach { appendLine("    ${it.name}: ${if (it.complete) "ready" else "NOT READY"}") }
        }
        e.codes?.let { c ->
            appendCodes("Stored", c.stored)
            appendCodes("Pending", c.pending)
            c.permanent?.let { appendCodes("Permanent", it) }
        }
        e.freezeFrames.forEach { f ->
            appendLine("  Freeze frame for ${f.trigger.code}:")
            f.values.forEach { (pid, v) -> appendLine("    ${pid.name}: ${pid.format(v)}") }
        }
        appendLine()
        val m = _modules.value
        appendLine("MODULES (experimental Nissan scan)")
        if (m.scannedAt == null) appendLine("  not scanned")
        m.modules.forEach { mod ->
            appendLine("  ${mod.label} — ${mod.roleGuess} — ${mod.initMethod}")
            appendLine("    Nissan session (10 C0): ${if (mod.nissanSession) "accepted" else "not accepted"}")
            mod.identification?.let { appendLine("    id: $it") }
            appendLine("    ${mod.dtcNote}")
            mod.exchanges.forEach { appendLine("    $it") }
            mod.dtcs.forEach { d -> appendLine("    ${d.displayCode}  ${describe(d)}${d.status?.let { s -> "  [status ${hex(s)}]" } ?: ""}") }
        }
        m.notes.forEach { appendLine("  note: $it") }
    }

    private fun StringBuilder.appendCodes(title: String, codes: Map<Int, List<Dtc>>) {
        val all = codes.flatMap { (src, list) -> list.map { src to it } }
        appendLine("  $title codes: ${if (all.isEmpty()) "none" else ""}")
        all.forEach { (src, d) -> appendLine("    ${d.code}  ${describe(d)}  (ECU ${hex(src)})") }
    }

    fun sessionHeader(): String {
        val c = _connection.value
        val adapter = (c as? Connection.Connected)?.let { "${it.adapter.deviceDescription ?: it.adapter.elmVersion}, battery ${it.adapter.batteryVoltage}" }
        return listOf(
            "App: PathScan ${BuildConfig.VERSION_NAME}",
            "Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}",
            "Adapter: ${adapter ?: "not connected"}",
            "Protocol: ${(c as? Connection.Connected)?.protocol?.label ?: "unknown"}",
            "VIN: ${(c as? Connection.Connected)?.vin ?: "unknown"}",
        ).joinToString("\n")
    }

    companion object {
        fun hex(v: Int): String = if (v > 0xFF) "%03X".format(v) else "%02X".format(v)

        @SuppressLint("MissingPermission")
        fun deviceName(device: BluetoothDevice): String = try {
            device.name ?: device.address
        } catch (e: SecurityException) {
            device.address
        }
    }
}
