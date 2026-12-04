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
import com.pathscan.app.dash.LiveState
import com.pathscan.app.dash.Metrics
import com.pathscan.app.dash.SeriesBuffer
import com.pathscan.core.ModuleScanner
import com.pathscan.core.MonitorStatus
import com.pathscan.core.ObdProtocol
import com.pathscan.core.ObdSession
import com.pathscan.core.ProtocolLog
import com.pathscan.core.VehicleNotConnectedException
import com.pathscan.core.CanBus
import com.pathscan.core.CanMonitor
import com.pathscan.core.VinInfo
import com.pathscan.core.VinMake
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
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
class ScannerController(private val context: Context, private val settings: SettingsStore) {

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
        /** True when the modules were reloaded from memory and their codes have not been re-read. */
        val cached: Boolean = false,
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

    private val _live = MutableStateFlow(LiveState())
    val live: StateFlow<LiveState> = _live.asStateFlow()

    /** Metric keys the visible dashboard page shows; only these are polled. */
    val liveKeys = MutableStateFlow<Set<Int>>(emptySet())

    private val buffers = HashMap<Int, SeriesBuffer>()

    // ------------------------------------------------------------------ CAN monitor state

    data class MonitorState(
        val running: Boolean = false,
        val bus: CanBus = CanBus.HS,
        val entries: List<CanMonitor.Entry> = emptyList(),
        val frames: Long = 0,
        val badLines: Long = 0,
        val now: Long = 0,
        /** Raw-frame capture is on for this session. */
        val recording: Boolean = false,
        /** How many raw frames are captured so far (available to export). */
        val captured: Int = 0,
    )

    private val canMonitor = CanMonitor()
    private val _monitor = MutableStateFlow(MonitorState())
    val monitor: StateFlow<MonitorState> = _monitor.asStateFlow()

    // ------------------------------------------------------------------ Noise capture state

    data class CaptureState(
        val running: Boolean = false,
        val bus: CanBus = CanBus.HS,
        val seconds: Double = 0.0,
        val frames: Long = 0,
        /** How many samples each vehicle-data channel has captured so far. */
        val channelCounts: Map<String, Int> = emptyMap(),
        /** A finished bundle is ready to export. */
        val bundleReady: Boolean = false,
        /** Whether a DBC is loaded; without one, only raw CAN (no named channels) is captured. */
        val haveDbc: Boolean = false,
        /** A short bus survey is in progress (to list IDs before choosing what to capture). */
        val scanning: Boolean = false,
        val note: String = "",
    )

    /** Result of a bus survey: the identifiers seen and how often, so the user can pick what to capture. */
    private val _busScan = MutableStateFlow<List<CanMonitor.Entry>>(emptyList())
    val busScan: StateFlow<List<CanMonitor.Entry>> = _busScan.asStateFlow()

    private val audio = AudioRecorder()
    private var captureLog: com.pathscan.core.CaptureLog? = null
    private var captureFilterIds: List<Int>? = null
    private var captureStartMs = 0L
    private var lastBundle: ByteArray? = null
    private var lastBundleName: String? = null
    private val _capture = MutableStateFlow(CaptureState())
    val capture: StateFlow<CaptureState> = _capture.asStateFlow()

    private val _gps = MutableStateFlow<com.pathscan.core.GpsFix?>(null)
    val gps: StateFlow<com.pathscan.core.GpsFix?> = _gps.asStateFlow()

    /** Live PATS/immobilizer broadcast decoded off the bus (read-only). */
    data class PatsLive(val detected: Boolean, val fields: List<Pair<String, String>>)

    private val _patsLive = MutableStateFlow<PatsLive?>(null)
    val patsLive: StateFlow<PatsLive?> = _patsLive.asStateFlow()

    // ------------------------------------------------------------------ VIN details

    data class VehicleDetails(val vin: String, val fields: List<Pair<String, String>>)

    private val _vehicleDetails = MutableStateFlow<VehicleDetails?>(null)
    val vehicleDetails: StateFlow<VehicleDetails?> = _vehicleDetails.asStateFlow()

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    private var link: ElmLink? = null
    private var obd: ObdSession? = null
    private var scanner: ModuleScanner? = null
    private var job: Job? = null
    private var connectJob: Job? = null

    // ------------------------------------------------------------------ connection

    /** The adapter connected most recently in this process, for automatic reconnects. */
    private var lastDevice: BluetoothDevice? = null
    /** Set when the user disconnects on purpose, so a closed link is not "reconnected". */
    private var userDisconnected = false
    private var autoConnectTried = false
    private var reconnectJob: Job? = null

    fun connect(device: BluetoothDevice) {
        if (_connection.value !is Connection.Disconnected) return
        reconnectJob?.cancel()
        connectJob = scope.launch { doConnect(device, announceFailure = true) }
    }

    /**
     * Connects to the remembered adapter once per app start, if the user allows it and the
     * adapter is still paired.
     */
    fun autoConnect(bonded: List<BluetoothDevice>) {
        if (autoConnectTried) return
        autoConnectTried = true
        val b = settings.behavior.value
        val address = b.lastAdapterAddress ?: return
        if (!b.autoConnect || _connection.value !is Connection.Disconnected) return
        val device = bonded.firstOrNull { it.address == address } ?: return
        log.info("auto-connecting to the last adapter")
        connect(device)
    }

    @SuppressLint("MissingPermission") // only reached after the UI has the permission
    private suspend fun doConnect(device: BluetoothDevice, announceFailure: Boolean): Boolean {
        val name = deviceName(device)
        _connection.value = Connection.Connecting(name)
        log.info("connecting to $name (${device.address})")
        userDisconnected = false
        return try {
            val transport = withContext(Dispatchers.IO) { BluetoothTransport.connect(device) }
            val l = ElmLink(transport, log, scope, onLost = { scope.launch { onLinkLost() } })
            val session = ObdSession(l)
            link = l
            obd = session
            scanner = ModuleScanner(session)
            val info = session.initializeAdapter()
            _connection.value = Connection.Connected(name, info, null, null, null)
            lastDevice = device
            settings.updateBehavior { it.copy(lastAdapterAddress = device.address, lastAdapterName = name) }
            attachVehicle()
            true
        } catch (e: CancellationException) {
            teardown()
            throw e
        } catch (e: Exception) {
            log.error("connect failed: ${e.message}")
            teardown()
            if (announceFailure) say("Could not connect to $name: ${e.message}")
            false
        }
    }

    /** The Bluetooth link ended without the user asking (adapter unplugged, out of range...). */
    private fun onLinkLost(wasLive: Boolean = _live.value.running) {
        if (userDisconnected || link == null) return
        log.error("adapter connection lost")
        job?.cancel()
        teardown()
        say("Adapter connection lost")
        val device = lastDevice ?: return
        if (!settings.behavior.value.autoReconnect) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            for (wait in longArrayOf(2_000, 5_000, 10_000)) {
                delay(wait)
                if (userDisconnected || _connection.value !is Connection.Disconnected) return@launch
                log.info("reconnecting…")
                if (doConnect(device, announceFailure = false)) {
                    say("Reconnected")
                    if (wasLive) startLive()
                    return@launch
                }
            }
            say("Could not reconnect. Check the adapter and tap it on the Connect tab.")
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
            scanner?.make = VinMake.fromVin(vin)
            _vehicleDetails.value = vin?.let { settings.vehicleDetails(it) }
            say("Connected: ${protocol.label}")
            loadRememberedModules(vin)
        } catch (e: VehicleNotConnectedException) {
            _connection.value = current.copy(protocol = null, vehicleError = e.message)
        } finally {
            _busy.value = null
        }
    }

    fun disconnect() {
        userDisconnected = true
        reconnectJob?.cancel()
        connectJob?.cancel()
        job?.cancel()
        teardown()
        log.info("disconnected")
    }

    private fun teardown() {
        _live.update { it.copy(running = false) }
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
    fun scanModules(
        includeCan: Boolean,
        includeKLine: Boolean,
        fullKLine: Boolean,
        slowInit: Boolean,
        includeMsCan: Boolean = false,
        includeSwCan: Boolean = false,
    ) =
        runOp("Scanning modules") { _, sc ->
            if (!includeCan && !includeKLine && !includeMsCan && !includeSwCan) {
                say("Pick at least one bus to scan")
                return@runOp
            }
            val onProgress: (ModuleScanner.Progress) -> Unit = { p -> _busy.update { Busy("Scanning modules", p) } }
            _modules.value = ModuleState(scannedAt = LocalDateTime.now(), lastScanUsedSlowInit = slowInit)
            if (includeCan) {
                val can = sc.scanCan(ModuleScanner.canRequestIds, onProgress = onProgress)
                _modules.update { it.copy(modules = it.modules + can.modules, notes = it.notes + can.notes) }
            }
            if (includeMsCan) {
                val ms = sc.scanCan(ModuleScanner.canRequestIds, CanBus.MS, onProgress)
                _modules.update { it.copy(modules = it.modules + ms.modules, notes = it.notes + ms.notes) }
            }
            if (includeSwCan) {
                val sw = sc.scanCan(ModuleScanner.gmlanRequestIds, CanBus.SW, onProgress)
                _modules.update { it.copy(modules = it.modules + sw.modules, notes = it.notes + sw.notes) }
            }
            if (includeKLine) {
                val addresses = if (fullKLine) ModuleScanner.fullKLineAddresses else ModuleScanner.quickKLineAddresses
                val kline = sc.scanKLine(addresses, slowInit, onProgress)
                _modules.update { it.copy(modules = it.modules + kline.modules, notes = it.notes + kline.notes) }
            }
            _modules.update { it.copy(cached = false) }
            rememberCurrentModules()
            say("Found ${_modules.value.modules.size} module(s)")
        }

    private fun vinNow(): String? = (_connection.value as? Connection.Connected)?.vin

    /** Persists the current module topology for this VIN, if remembering is on. */
    private fun rememberCurrentModules() {
        if (!settings.behavior.value.rememberModules) return
        val vin = vinNow() ?: return
        val modules = _modules.value.modules
        if (modules.isNotEmpty()) settings.saveModules(vin, modules)
    }

    /**
     * On connect, reloads this vehicle's remembered modules (topology only) so the user does not
     * have to run the discovery sweep again, then re-reads their codes in the background (fresh
     * faults, no probing). Does nothing if remembering is off, no VIN, nothing stored, or modules
     * were already found this session.
     */
    private fun loadRememberedModules(vin: String?) {
        if (!settings.behavior.value.rememberModules || vin == null) return
        if (_modules.value.modules.isNotEmpty()) return
        val saved = settings.savedModules(vin)
        if (saved.isEmpty()) return
        _modules.value = ModuleState(modules = saved, scannedAt = null, cached = true)
        log.info("loaded ${saved.size} remembered module(s) for $vin; refreshing codes")
        refreshModuleCodes()
    }

    /**
     * Re-reads the trouble codes of every remembered/known module without the discovery sweep.
     * Fast (talks only to known addresses) and read-only. Updates and re-saves the set.
     */
    fun refreshModuleCodes() = runOp("Refreshing codes") { _, sc ->
        val known = _modules.value.modules
        if (known.isEmpty()) { say("No modules yet — scan once, then codes refresh on their own."); return@runOp }
        val out = ArrayList<ModuleScanner.Module>()
        try {
            for ((i, m) in known.withIndex()) {
                _busy.update { Busy("Refreshing codes", ModuleScanner.Progress(i, known.size, m.label, i)) }
                out += sc.refreshDtcs(m)
                _modules.update { it.copy(modules = out + known.drop(out.size)) }
            }
        } finally {
            _modules.update { it.copy(modules = out.toList(), cached = false, scannedAt = LocalDateTime.now()) }
            rememberCurrentModules()
        }
        val faults = out.sumOf { it.faults.size }
        say(if (faults == 0) "No fault codes in ${out.size} module(s)" else "$faults fault code(s) across ${out.size} module(s)")
    }

    /**
     * Clears trouble codes everywhere: the generic engine codes and every discovered module, in
     * one pass, then re-reads each so you can see what actually cleared versus what came straight
     * back (an active fault returns immediately). Ignition on, engine off is best. Read-back and
     * re-save included.
     */
    fun clearAllCodes() = runOp("Clearing all codes") { session, sc ->
        val known = _modules.value.modules
        var cleared = 0
        var failed = 0
        // Generic engine (OBD-II mode 04) first.
        runCatching { session.clearCodes() }
        for ((i, m) in known.withIndex()) {
            _busy.update { Busy("Clearing ${m.label}", ModuleScanner.Progress(i, known.size, m.label, cleared)) }
            val ok = runCatching {
                when (m.bus) {
                    ModuleScanner.Bus.KLINE -> sc.clearKLineModule(m.address, _modules.value.lastScanUsedSlowInit)
                    ModuleScanner.Bus.CAN -> sc.clearCanModule(m)
                }
            }.getOrDefault(false)
            if (ok) cleared++ else failed++
        }
        // Re-read engine and modules to confirm.
        runCatching {
            val monitors = session.readMonitorStatus()
            val codes = session.readCodes()
            _engine.value = EngineState(monitors, codes, emptyList(), LocalDateTime.now())
        }
        val out = ArrayList<ModuleScanner.Module>()
        for ((i, m) in known.withIndex()) {
            _busy.update { Busy("Re-reading ${m.label}", ModuleScanner.Progress(i, known.size, m.label, i)) }
            out += sc.refreshDtcs(m)
        }
        if (out.isNotEmpty()) {
            _modules.update { it.copy(modules = out, cached = false, scannedAt = LocalDateTime.now()) }
            rememberCurrentModules()
        }
        val returned = out.sumOf { it.faults.size }
        say(
            "Cleared $cleared module(s)" +
                (if (failed > 0) ", $failed did not confirm" else "") +
                (if (returned > 0) " · $returned fault(s) returned (still active)" else " · all clear"),
        )
    }

    /** Forgets the remembered module list for the connected vehicle. */
    fun forgetRememberedModules() {
        vinNow()?.let { settings.forgetModules(it) }
        say("This vehicle's remembered modules were cleared. Scan to rebuild.")
    }

    fun clearModule(module: ModuleScanner.Module) = runOp("Clearing ${module.label}") { _, sc ->
        val ok = when (module.bus) {
            ModuleScanner.Bus.KLINE -> sc.clearKLineModule(module.address, _modules.value.lastScanUsedSlowInit)
            ModuleScanner.Bus.CAN -> sc.clearCanModule(module)
        }
        say(if (ok) "Codes cleared in ${module.label}. Rescan to confirm." else "${module.label} did not confirm the clear (see log)")
    }

    /**
     * Polls the values on the visible dashboard page until stopped. K-line answers one request
     * at a time (~200 ms each), so only what is on screen is read; battery voltage and the
     * check-engine light are refreshed every few seconds when shown.
     */
    fun startLive() {
        if (_live.value.running) return
        runOp(LIVE_LABEL) { session, _ ->
            val supported = session.primaryEcu?.let { session.supportedPids[it] }.orEmpty()
            _live.update { it.copy(running = true, sweepToken = System.currentTimeMillis(), rateHz = 0.0) }
            var lastVoltage = 0L
            var lastMil = 0L
            try {
                while (isActive) {
                    val keys = liveKeys.value
                    val cycleStart = System.currentTimeMillis()
                    val unsupported = HashSet<Int>()
                    var reads = 0
                    // PIDs are read together (batched on CAN); adapter voltage and MIL on a timer.
                    val pidKeys = ArrayList<com.pathscan.core.Pid>()
                    for (key in keys) {
                        val metric = Metrics.get(key) ?: continue
                        val pid = metric.pid
                        val now = System.currentTimeMillis()
                        when {
                            pid != null && supported.isNotEmpty() && pid.id !in supported -> unsupported += key
                            pid != null -> pidKeys += pid
                            key == Metrics.ADAPTER_VOLTAGE && now - lastVoltage > 2_000 -> {
                                lastVoltage = now
                                session.readAdapterVoltage()?.let { record(key, it, now) }
                            }
                            key == Metrics.MIL && now - lastMil > 5_000 -> {
                                lastMil = now
                                val status = session.readMonitorStatus()
                                if (status.isNotEmpty()) record(key, if (status.any { it.milOn }) 1.0 else 0.0, now)
                            }
                        }
                    }
                    if (pidKeys.isNotEmpty()) {
                        val values = session.readPids(pidKeys)
                        val now = System.currentTimeMillis()
                        values.forEach { (id, v) -> record(id, v, now) }
                        reads += pidKeys.size
                    }
                    val elapsed = System.currentTimeMillis() - cycleStart
                    _live.update {
                        it.copy(
                            unsupported = unsupported,
                            rateHz = if (reads > 0 && elapsed > 0) 1000.0 / elapsed else it.rateHz,
                        )
                    }
                    if (reads == 0) delay(250) // nothing pollable on this page; don't spin
                }
            } finally {
                _live.update { it.copy(running = false) }
            }
        }
    }

    private fun record(key: Int, value: Double, time: Long) {
        val buffer = buffers.getOrPut(key) { SeriesBuffer() }
        buffer.add(time, value.toFloat())
        val snapshot = buffer.snapshot()
        _live.update { s ->
            val peak = maxOf(s.peaks[key] ?: value, value)
            s.copy(values = s.values + (key to value), series = s.series + (key to snapshot), peaks = s.peaks + (key to peak))
        }
    }

    /** Metric keys the connected vehicle reports (PIDs) plus adapter-side values; empty if unknown. */
    fun supportedMetricKeys(): Set<Int> {
        val session = obd ?: return emptySet()
        val pids = session.primaryEcu?.let { session.supportedPids[it] } ?: return emptySet()
        return pids + setOf(Metrics.ADAPTER_VOLTAGE, Metrics.MIL)
    }

    fun resetPeaks() = _live.update { it.copy(peaks = it.values) }

    fun clearHistory() {
        buffers.clear()
        _live.update { it.copy(series = emptyMap(), peaks = emptyMap()) }
    }

    fun stopLive() = cancel()

    fun console(input: String, allowClear: Boolean) {
        val l = link ?: return say("Not connected")
        if (job?.isActive == true) return say("Wait for the current operation to finish")
        job = scope.launch {
            try {
                l.console(input, allowClear, allowWrite = activeMode)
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
        val running = job
        // Live data yields to any other operation instead of reporting "busy".
        val preempt = running?.isActive == true && _live.value.running && label != LIVE_LABEL
        if (running?.isActive == true && !preempt) return say("Busy: ${_busy.value?.label ?: "working"}")
        job = scope.launch {
            if (preempt) {
                log.info("stopping live data for: $label")
                running?.cancelAndJoin()
            }
            _busy.value = Busy(label)
            try {
                block(session, sc)
            } catch (e: CancellationException) {
                log.info("$label cancelled")
            } catch (e: AdapterDisconnectedException) {
                onLinkLost(wasLive = label == LIVE_LABEL)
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

    /** Surface a message to the UI (same channel as internal status messages). */
    fun toast(text: String) = say(text)

    private fun say(text: String) {
        _messages.trySend(text)
    }

    // ------------------------------------------------------------------ reports

    /** "2013 Ford Edge SEL 3.5 L V6" when looked up, else "2013 Ford" from the VIN itself. */
    fun vehicleDescription(): String? {
        val vin = (_connection.value as? Connection.Connected)?.vin
        val d = _vehicleDetails.value?.takeIf { it.vin == vin }
        if (d != null) {
            val f = d.fields.toMap()
            return listOfNotNull(f["Year"], f["Make"], f["Model"], f["Trim"], f["Engine"]).joinToString(" ").ifBlank { null }
        }
        return VinInfo.decode(vin)?.summary
    }

    /** Vehicle make from the VIN, or null when unknown. */
    val make: String? get() = VinMake.fromVin((_connection.value as? Connection.Connected)?.vin)

    /** The VIN read from the connected vehicle, or null. */
    fun vin(): String? = (_connection.value as? Connection.Connected)?.vin

    fun describe(dtc: Dtc): String = dtcDb.describe(dtc, make)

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
        appendLine("MODULES")
        if (m.scannedAt == null) appendLine("  not scanned")
        if (m.modules.isNotEmpty()) appendLine("  ${m.modules.size} modules answered, ${m.modules.count { it.faults.isNotEmpty() }} with fault codes")
        m.modules.sortedByDescending { it.faults.size }.forEach { mod ->
            appendLine("  ${mod.label} — ${mod.roleGuess} — ${mod.initMethod}")
            if (mod.nissanSession) appendLine("    Nissan diagnostic session (10 C0): accepted")
            mod.identification?.let { appendLine("    id: $it") }
            mod.config?.identity?.forEach { appendLine("    ${it.name}: ${it.decoded}") }
            appendLine("    ${mod.dtcNote}")
            mod.exchanges.forEach { appendLine("    $it") }
            if (mod.dtcService != null && mod.faults.isEmpty()) appendLine("    No fault codes")
            mod.faults.forEach { d ->
                appendLine("    ${d.displayCode}  ${describe(d)}")
                val detail = listOfNotNull(d.failureText, d.statusText, d.status?.let { s -> "status ${hex(s)}" })
                if (detail.isNotEmpty()) appendLine("      ${detail.joinToString(" · ")}")
            }
            if (mod.notRunCount > 0) appendLine("    (${mod.notRunCount} more listed whose test has not run yet; not faults)")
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
            "Vehicle: ${vehicleDescription() ?: "unknown"}",
        ).joinToString("\n")
    }

    /**
     * Passively listens to one CAN bus. The adapter is put in receive-only mode (no ACKs, no
     * transmissions) and every frame is grouped by identifier with changed bytes tracked.
     */
    /**
     * Passively monitors a CAN bus. When [passIds] is given, a hardware pass-filter forwards only
     * those identifiers — essential on the busy 500k HS-CAN, where listening to everything can
     * overflow the adapter and drop the link. Null listens to all identifiers.
     */
    fun startMonitor(bus: CanBus, passIds: List<Int>? = null, record: Boolean = false) = runOp("CAN monitor") { session, _ ->
        canMonitor.clear()
        if (record) canMonitor.startRaw()
        _monitor.value = MonitorState(running = true, bus = bus, recording = record)
        try {
            streamBus(session, bus, passIds, onLine = { _, _ -> }, onTick = { publishMonitor(bus, running = true) })
        } finally {
            canMonitor.stopRaw() // keep what was captured; just stop adding
            publishMonitor(bus, running = false)
            logMonitorSummary(bus)
            withContext(kotlinx.coroutines.NonCancellable) { session.restoreGeneric() }
        }
    }

    /**
     * Shared receive-only setup and streaming loop for the CAN monitor and the noise capture.
     * Configures the adapter for [bus], then streams frames: each line goes to [canMonitor] and to
     * [onLine] (with its receive timestamp); [onTick] fires ~4×/s for UI refresh. Returns false if
     * the adapter cannot select the bus.
     */
    private suspend fun CoroutineScope.streamBus(
        session: ObdSession,
        bus: CanBus,
        passIds: List<Int>?,
        onLine: (String, Long) -> Unit,
        onTick: () -> Unit,
    ): Boolean {
        val elm = session.elm
        elm.at("PC")
        val preset = elm.st("P${bus.rawPreset}")
        if (preset.error == com.pathscan.core.ElmError.UNKNOWN_COMMAND) {
            say("This adapter cannot select ${bus.label} (needs an OBDLink MX+ or EX)")
            return false
        }
        elm.at("H1")
        elm.at("S1")
        elm.at("CAF0")
        elm.st("CMM0") // receive only: no ACKs, nothing transmitted
        elm.st("FAC")
        if (passIds.isNullOrEmpty()) {
            elm.st("FPA 0000,0000") // pass every 11-bit identifier
        } else {
            passIds.forEach { elm.st("FPA ${"%03X".format(it)},7FF") } // pass only these ids
        }
        log.info("monitoring ${bus.label} (${bus.pins}), receive-only${if (!passIds.isNullOrEmpty()) ", filtered to ${passIds.joinToString { "%03X".format(it) }}" else ""}")
        coroutineScope {
            val ticker = launch {
                while (isActive) {
                    onTick()
                    delay(250)
                }
            }
            try {
                // On a busy bus (500k HS-CAN over Bluetooth) the adapter's buffer can fill faster
                // than it drains, so it drops out of monitoring on its own after a short burst and
                // returns a prompt. Re-arm so capture stays continuous — frames keep accumulating
                // across re-arms. A real Stop cancels this coroutine, which breaks the loop.
                var rearms = 0
                while (isActive) {
                    val framesBefore = canMonitor.framesSeen
                    elm.monitor("M") { line ->
                        val t = System.currentTimeMillis()
                        canMonitor.addLine(line, t)
                        onLine(line, t)
                    }
                    if (!isActive) break
                    // If it ended without delivering anything, back off a little so a persistent
                    // adapter error (vs. a normal buffer-full) can't spin us in a tight loop.
                    if (canMonitor.framesSeen == framesBefore) {
                        rearms++
                        if (rearms >= 20) {
                            say("The adapter keeps dropping out of monitoring on ${bus.label} — check the connection")
                            break
                        }
                        delay(100)
                    } else {
                        rearms = 0
                        delay(15)
                    }
                }
            } finally {
                ticker.cancel()
            }
        }
        return true
    }

    fun stopMonitor() = cancel()

    // ------------------------------------------------------------------ Noise capture

    /** The vehicle-data channels a noise capture fills from the loaded DBC. */
    private fun defineCaptureChannels(log: com.pathscan.core.CaptureLog) {
        val ns = com.pathscan.core.NoiseSignals
        val defs = listOf(
            Triple(ns.RPM, "rpm", "engine"),
            Triple(ns.VEHICLE_SPEED, "", "vehicle"),
            Triple(ns.WHEEL_FL, "", "wheel_speed"),
            Triple(ns.WHEEL_FR, "", "wheel_speed"),
            Triple(ns.WHEEL_RL, "", "wheel_speed"),
            Triple(ns.WHEEL_RR, "", "wheel_speed"),
            Triple(ns.STEERING_ANGLE, "", "steering"),
        )
        defs.forEach { (key, unit, role) ->
            log.defineChannel(com.pathscan.core.CaptureChannel(key, unit, role, "CAN broadcast via loaded DBC"))
        }
    }

    /**
     * Records synchronized audio + vehicle data for noise diagnosis. Passively monitors [bus]
     * (raw frames always saved), decodes RPM/speed/wheel-speeds/steering from the loaded DBC where
     * present, and captures mic audio — all on one timebase — then packages a ZIP to export.
     */
    fun startNoiseCapture(bus: CanBus, passIds: List<Int>? = null) = runOp("Noise capture") { session, _ ->
        captureFilterIds = passIds?.ifEmpty { null }
        canMonitor.clear()
        canMonitor.startRaw()
        val cl = com.pathscan.core.CaptureLog(System.currentTimeMillis())
        defineCaptureChannels(cl)
        captureLog = cl
        lastBundle = null
        lastBundleName = null
        if (!audio.start()) {
            say("Microphone unavailable — grant the mic permission and try again")
            canMonitor.stopRaw()
            return@runOp
        }
        captureStartMs = audio.startEpochMs
        _capture.value = CaptureState(running = true, bus = bus, haveDbc = dbcDb != null)
        try {
            streamBus(session, bus, passIds, onLine = ::onCaptureLine, onTick = { publishCapture(bus, running = true) })
        } finally {
            val result = audio.stop()
            canMonitor.stopRaw()
            buildBundle(bus, result)
            publishCapture(bus, running = false)
            logMonitorSummary(bus)
            withContext(kotlinx.coroutines.NonCancellable) { session.restoreGeneric() }
        }
    }

    fun stopNoiseCapture() = cancel()

    /**
     * Briefly listens to [bus] (unfiltered) to enumerate the identifiers present and their rates,
     * so the capture can then pass-filter to just the messages that matter — keeping the data under
     * the Bluetooth link's bandwidth instead of overflowing the adapter.
     */
    fun scanBus(bus: CanBus, seconds: Int = 4) = runOp("Bus scan") { session, _ ->
        canMonitor.clear()
        _busScan.value = emptyList()
        _capture.value = _capture.value.copy(scanning = true)
        try {
            kotlinx.coroutines.withTimeoutOrNull(seconds * 1000L) {
                streamBus(session, bus, passIds = null, onLine = { _, _ -> }, onTick = { })
            }
        } finally {
            _busScan.value = canMonitor.snapshot()
            _capture.value = _capture.value.copy(scanning = false)
            logMonitorSummary(bus)
            withContext(kotlinx.coroutines.NonCancellable) { session.restoreGeneric() }
        }
    }

    /** Updates the free-text note attached to the next capture bundle. */
    fun setCaptureNote(note: String) {
        _capture.value = _capture.value.copy(note = note)
    }

    private fun onCaptureLine(line: String, timeMs: Long) {
        val db = dbcDb ?: return
        val log = captureLog ?: return
        val frame = CanMonitor.parseLine(line, timeMs) ?: return
        val decoded = com.pathscan.core.DbcDecode.decode(db, frame.id, frame.data)
        if (decoded.isEmpty()) return
        val t = (timeMs - captureStartMs) / 1000.0
        for (sig in decoded) {
            val key = com.pathscan.core.NoiseSignals.channelForAny(sig.name) ?: continue
            log.add(key, t, sig.value)
        }
    }

    private fun publishCapture(bus: CanBus, running: Boolean) {
        val log = captureLog
        val counts = log?.channelDefs?.associate { it.key to log.countFor(it.key) }?.filterValues { it > 0 }.orEmpty()
        _capture.value = _capture.value.copy(
            running = running,
            bus = bus,
            seconds = audio.capturedSamples.toDouble() / audio.sampleRate,
            frames = canMonitor.framesSeen,
            channelCounts = counts,
            bundleReady = lastBundle != null,
            haveDbc = dbcDb != null,
        )
    }

    private fun buildBundle(bus: CanBus, result: AudioRecorder.Result?) {
        val log = captureLog ?: return
        val entries = ArrayList<Pair<String, ByteArray>>()
        val sampleRate = result?.sampleRate ?: audio.sampleRate
        val audioDur = result?.let { it.samples.size.toDouble() / it.sampleRate } ?: 0.0
        if (result != null && result.samples.isNotEmpty()) {
            entries.add("audio.wav" to com.pathscan.core.Wav.encodePcm16(result.samples, result.sampleRate))
        }
        entries.add("channels.csv" to log.toCsv().toByteArray(Charsets.UTF_8))
        entries.add(
            "can_raw.txt" to canMonitor.exportRaw(sessionHeader() + "\n\nCAN raw capture — ${bus.label}").toByteArray(Charsets.UTF_8),
        )
        val c = _connection.value as? Connection.Connected
        val manifest = com.pathscan.core.CaptureManifest(
            appVersion = BuildConfig.VERSION_NAME,
            createdEpochMs = log.startEpochMs,
            vehicle = vehicleDescription(),
            vin = c?.vin,
            protocol = c?.protocol?.label,
            dbc = _dbc.value?.source,
            audioFile = if (entries.any { it.first == "audio.wav" }) "audio.wav" else "",
            audioSampleRate = sampleRate,
            audioChannels = 1,
            durationSeconds = maxOf(audioDur, log.lastTime() ?: 0.0),
            channels = log.channelDefs.filter { log.countFor(it.key) > 0 },
            notes = _capture.value.note.ifBlank { null },
            files = listOf("manifest.json") + entries.map { it.first },
            filteredIds = captureFilterIds,
        )
        entries.add(0, "manifest.json" to manifest.toJson().toByteArray(Charsets.UTF_8))
        lastBundle = com.pathscan.core.CaptureBundle.zip(entries)
        lastBundleName = "pathscan-noise-${java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now())}.zip"
    }

    /** The finished capture bundle (filename to bytes), or null if none is ready. */
    fun noiseBundle(): Pair<String, ByteArray>? {
        val name = lastBundleName ?: return null
        val bytes = lastBundle ?: return null
        return name to bytes
    }

    /** The recorded raw CAN frames as shareable text, or null when nothing was captured. */
    fun monitorCapture(): String? {
        if (canMonitor.rawCount() == 0) return null
        return canMonitor.exportRaw(sessionHeader() + "\n\nCAN raw capture — ${_monitor.value.bus.label}")
    }

    /** Forget earlier changes so only what changes from now on is highlighted. */
    fun markMonitor() {
        canMonitor.mark()
        publishMonitor(_monitor.value.bus, _monitor.value.running)
    }

    private fun publishMonitor(bus: CanBus, running: Boolean) {
        val entries = canMonitor.snapshot()
        _monitor.value = MonitorState(running, bus, entries, canMonitor.framesSeen, canMonitor.badLines, System.currentTimeMillis(), canMonitor.recording, canMonitor.rawCount())
        _gps.value = computeGps(entries)
        _patsLive.value = computePatsLive(entries)
    }

    /** DBC messages whose name mentions PATS (the immobilizer broadcast), decoded from the bus. */
    private fun patsMessages(): List<com.pathscan.core.DbcMessage> =
        dbcDb?.messages?.values?.filter { it.name.contains("PATS", ignoreCase = true) }.orEmpty()

    private fun computePatsLive(entries: List<CanMonitor.Entry>): PatsLive? {
        val db = dbcDb ?: return null
        val msgs = patsMessages()
        if (msgs.isEmpty()) return null
        val fields = ArrayList<Pair<String, String>>()
        var detected = false
        for (m in msgs) {
            val e = entries.firstOrNull { it.id == m.id } ?: continue
            detected = true
            com.pathscan.core.DbcDecode.decode(db, m.id, e.data).forEach { fields += it.name to it.formatValue() }
        }
        return PatsLive(detected, fields)
    }

    /**
     * Passively reads the live PATS/immobilizer broadcast off HS-CAN using the bundled Ford DBC,
     * filtered to the PATS message ids. Read-only — it only observes the immobilizer handshake the
     * vehicle already sends; it does not program keys or touch the immobilizer.
     */
    fun startPatsLive() {
        importDbcPreset("ford_cgea12_pt")
        val ids = patsMessages().map { it.id }
        _patsLive.value = null
        startMonitor(CanBus.HS, passIds = ids.ifEmpty { null })
    }

    /** Decodes the Ford GPS broadcast (0x465/0x466) from monitor frames, when a DBC is loaded. */
    private fun computeGps(entries: List<CanMonitor.Entry>): com.pathscan.core.GpsFix? {
        val db = dbcDb ?: return null
        fun decode(id: Int): Map<String, Double>? =
            entries.firstOrNull { it.id == id }?.let { e -> com.pathscan.core.DbcDecode.decode(db, id, e.data).associate { it.name to it.value } }
        return com.pathscan.core.Gps.combine(decode(com.pathscan.core.Gps.NAV1), decode(com.pathscan.core.Gps.NAV2))
    }

    /**
     * Starts the passive monitor on [bus] with the matching bundled Ford DBC loaded, filtered to
     * the GPS messages only (keeps the busy HS-CAN link stable), for the GPS read-out.
     */
    fun startGps(bus: CanBus) {
        importDbcPreset(if (bus == CanBus.MS) "ford_cgea12_body" else "ford_cgea12_pt")
        _gps.value = null
        startMonitor(bus, passIds = listOf(com.pathscan.core.Gps.NAV1, com.pathscan.core.Gps.NAV2))
    }

    private fun logMonitorSummary(bus: CanBus) {
        val entries = canMonitor.snapshot()
        log.info("monitor summary (${bus.label}): ${canMonitor.framesSeen} frames, ${entries.size} identifiers")
        val now = System.currentTimeMillis()
        entries.forEach { e ->
            val changed = e.changedAt.indices.filter { e.changedAt[it] != 0L }
            log.info(
                "  ${hex(e.id)}  ${com.pathscan.core.Hex.bytes(e.data)}  x${e.count}  ${"%.1f".format(e.ratePerSecond(now))}/s" +
                    if (changed.isNotEmpty()) "  changed bytes ${changed.joinToString(",")}" else "",
            )
        }
    }

    /**
     * Looks the VIN up in NHTSA's public vPIC decoder. Only called after the user agrees, because
     * it sends the VIN to that service. Results are kept for this VIN.
     */
    fun lookupVinOnline() {
        val vin = (_connection.value as? Connection.Connected)?.vin ?: return say("No VIN read from the vehicle yet")
        scope.launch {
            try {
                val details = withContext(Dispatchers.IO) { VinLookup.nhtsa(vin) }
                _vehicleDetails.value = details
                settings.saveVehicleDetails(details)
                log.info("NHTSA decode: " + details.fields.joinToString { "${it.first}=${it.second}" })
            } catch (e: Exception) {
                say("Lookup failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    // ------------------------------------------------------------------ DBC signal decoding

    data class DbcSummary(val source: String, val messages: Int, val signals: Int)

    private var dbcDb: com.pathscan.core.DbcDatabase? = null
    private val _dbc = MutableStateFlow<DbcSummary?>(null)
    val dbc: StateFlow<DbcSummary?> = _dbc.asStateFlow()

    /**
     * Loads a DBC file so the passive CAN monitor can translate raw broadcast frames into named,
     * engineering-unit signals (read-only; nothing is transmitted). Returns null on success, else
     * an error message. DBCs come from sources like comma.ai's opendbc or a tool like cabana.
     */
    fun importDbc(text: String, source: String = "imported .dbc"): String? {
        return try {
            val db = com.pathscan.core.DbcParser.parse(text)
            if (db.size == 0) return "No CAN messages (BO_ entries) found in that .dbc file"
            dbcDb = db
            _dbc.value = DbcSummary(source, db.size, db.signalCount)
            log.info("DBC loaded ($source): ${db.size} messages, ${db.signalCount} signals")
            null
        } catch (e: Exception) {
            log.warn("DBC import failed: ${e.message}")
            e.message ?: "Could not read the .dbc file"
        }
    }

    /** Loads one of the bundled DBC presets (see [com.pathscan.core.DbcPresets]). */
    fun importDbcPreset(id: String): String? {
        val preset = com.pathscan.core.DbcPresets.find(id) ?: return "Unknown preset"
        val text = com.pathscan.core.DbcPresets.text(id) ?: return "Preset '${preset.label}' is missing from the build"
        return importDbc(text, source = preset.label)
    }

    /** Decodes one monitored frame's signals using the loaded DBC, or empty if none/unknown id. */
    fun decodeFrame(id: Int, data: IntArray): List<com.pathscan.core.DecodedSignal> =
        dbcDb?.let { com.pathscan.core.DbcDecode.decode(it, id, data) } ?: emptyList()

    fun clearDbc() {
        dbcDb = null
        _dbc.value = null
    }

    // ------------------------------------------------------------------ battery test

    enum class BatteryPhase { IDLE, RESTING, CRANKING, CHARGING }

    data class BatteryState(
        val phase: BatteryPhase = BatteryPhase.IDLE,
        val current: Double? = null,
        val resting: Double? = null,
        val crankMin: Double? = null,
        val charging: Double? = null,
        val trace: List<Pair<Long, Double>> = emptyList(),
    )

    private val _battery = MutableStateFlow(BatteryState())
    val battery: StateFlow<BatteryState> = _battery.asStateFlow()

    /**
     * One step of the guided battery test, measured at the diagnostic connector:
     * resting (engine off, 3 s average), cranking (fast sampling for up to 15 s, minimum kept),
     * charging (engine idling, 5 s average).
     */
    fun batteryStep(phase: BatteryPhase) = runOp("Battery test") { session, _ ->
        _battery.update { it.copy(phase = phase, trace = emptyList()) }
        val start = System.currentTimeMillis()
        val samples = ArrayList<Pair<Long, Double>>()
        val duration = when (phase) {
            BatteryPhase.RESTING -> 3_000L
            BatteryPhase.CRANKING -> 15_000L
            BatteryPhase.CHARGING -> 5_000L
            BatteryPhase.IDLE -> 0L
        }
        try {
            while (isActive && System.currentTimeMillis() - start < duration) {
                val v = session.readVoltagePrecise() ?: continue
                val t = System.currentTimeMillis() - start
                samples += t to v
                _battery.update { it.copy(current = v, trace = samples.toList()) }
                if (phase != BatteryPhase.CRANKING) delay(150)
            }
        } finally {
            if (samples.isNotEmpty()) {
                val avg = samples.map { it.second }.average()
                val min = samples.minOf { it.second }
                _battery.update {
                    when (phase) {
                        BatteryPhase.RESTING -> it.copy(resting = avg)
                        BatteryPhase.CRANKING -> it.copy(crankMin = min)
                        BatteryPhase.CHARGING -> it.copy(charging = avg)
                        BatteryPhase.IDLE -> it
                    }.copy(phase = BatteryPhase.IDLE)
                }
                log.info("battery $phase: avg ${"%.2f".format(avg)} V, min ${"%.2f".format(min)} V over ${samples.size} samples")
            } else {
                _battery.update { it.copy(phase = BatteryPhase.IDLE) }
            }
        }
    }

    fun resetBatteryTest() {
        _battery.value = BatteryState()
    }

    // ------------------------------------------------------------------ J1939

    private val _j1939 = MutableStateFlow<List<com.pathscan.core.J1939.Dm1>?>(null)
    val j1939: StateFlow<List<com.pathscan.core.J1939.Dm1>?> = _j1939.asStateFlow()

    /**
     * Listens for J1939 DM1 broadcasts (active faults) for [seconds]. Receive-only: nothing is
     * transmitted. The adapter reassembles multi-frame DM1s because a PGN filter is set.
     */
    fun listenJ1939(seconds: Int = 10) = runOp("Listening for J1939 faults") { session, _ ->
        val elm = session.elm
        val found = LinkedHashMap<Int, com.pathscan.core.J1939.Dm1>()
        var frames = 0
        try {
            elm.at("PC")
            if (elm.st("P42").error == com.pathscan.core.ElmError.UNKNOWN_COMMAND) {
                say("This adapter does not support J1939")
                return@runOp
            }
            elm.at("H1")
            elm.at("S1")
            elm.st("CMM0")
            elm.st("FAC")
            elm.st("FPGA FECA")
            log.info("listening for J1939 DM1 for $seconds s (receive-only)")
            kotlinx.coroutines.withTimeoutOrNull(seconds * 1000L) {
                elm.monitor("M") { line ->
                    frames++
                    val m = com.pathscan.core.J1939.parseLine(line) ?: return@monitor
                    if (m.pgn == com.pathscan.core.J1939.PGN_DM1) {
                        com.pathscan.core.J1939.parseDm1(m.source, m.data)?.let { found[m.source] = it }
                    }
                }
            }
        } finally {
            _j1939.value = found.values.toList()
            log.info("J1939: $frames lines, DM1 from ${found.size} controllers")
            found.values.forEach { d ->
                log.info("  ${com.pathscan.core.J1939.sourceName(d.source)}: lamps ${d.lampsOn}, faults " + d.faults.joinToString { "${it.code} x${it.occurrences}" })
            }
            withContext(kotlinx.coroutines.NonCancellable) { session.restoreGeneric() }
        }
        if (found.isEmpty()) say("No J1939 fault messages heard ($frames lines). Is this a J1939 vehicle?")
    }

    // ------------------------------------------------------------------ as-built configuration

    data class ConfigState(
        val definitionName: String? = null,
        val reading: Boolean = false,
        /** module id -> decoded blocks for that module. */
        val decoded: Map<String, List<com.pathscan.core.DecodedBlock>> = emptyMap(),
        val message: String? = null,
    )

    private var definition: com.pathscan.core.AsBuiltDefinition? = null
    private val _config = MutableStateFlow(ConfigState())
    val config: StateFlow<ConfigState> = _config.asStateFlow()

    /** Imports a verified as-built definition (JSON). Returns null on success, else the error. */
    fun importDefinition(json: String): String? {
        return try {
            val def = AsBuiltDefParser.parse(json)
            definition = def
            _config.update { it.copy(definitionName = def.name, decoded = emptyMap(), message = "Loaded ${def.name}") }
            log.info("as-built definition loaded: ${def.name} (${def.modules.size} module rules)")
            null
        } catch (e: Exception) {
            e.message ?: "Could not read the definition"
        }
    }

    /**
     * Reads and decodes the as-built blocks named in the loaded definition from each scanned
     * module. Read-only (UDS 0x22); no unlock, no writes.
     */
    data class WriteState(val writing: Boolean = false, val last: com.pathscan.core.ModuleScanner.WriteOutcome? = null, val backupPath: String? = null)

    private val _write = MutableStateFlow(WriteState())
    val write: StateFlow<WriteState> = _write.asStateFlow()

    val activeMode: Boolean get() = settings.behavior.value.activeMode

    /** The behavior settings, observed so the UI can react (e.g. show/hide advanced as-built). */
    val behavior: StateFlow<Behavior> get() = settings.behavior

    /**
     * Writes one configuration block's edited fields to a module, with the full safety net:
     * read current, back up the original to a file, write only the masked bits, read back and
     * verify. Requires active mode (opt-in). The caller must have confirmed the old->new change.
     */
    fun writeConfigField(module: com.pathscan.core.ModuleScanner.Module, block: com.pathscan.core.BlockDef, edits: Map<String, Long>) =
        runOp("Writing configuration") { _, sc ->
            if (!activeMode) { say("Turn on Active mode in Settings first"); return@runOp }
            _write.update { it.copy(writing = true) }
            val outcome = sc.writeField(module, block, edits)
            val backupPath = outcome.before?.let { saveConfigBackup(module, block, it) }
            _write.update { WriteState(writing = false, last = outcome, backupPath = backupPath) }
            log.info("config write ${module.label} ${block.didHex}: ${outcome.message}")
            outcome.before?.let { log.info("  before: ${com.pathscan.core.Hex.bytes(it)}") }
            outcome.after?.let { log.info("  after:  ${com.pathscan.core.Hex.bytes(it)}") }
            say(outcome.message)
            if (outcome.ok) readConfiguration()
        }

    /** Saves the original block bytes to a timestamped file so the change can be reverted. */
    private fun saveConfigBackup(module: com.pathscan.core.ModuleScanner.Module, block: com.pathscan.core.BlockDef, before: IntArray): String? {
        return try {
            val dir = java.io.File(context.cacheDir, "exports").apply { mkdirs() }
            val stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
            val file = java.io.File(dir, "pathscan-backup-${block.didHex}-$stamp.txt")
            file.writeText(
                buildString {
                    appendLine("PathScan configuration backup")
                    appendLine("Module: ${module.label}")
                    appendLine("Block DID: ${block.didHex}")
                    appendLine("Time: $stamp")
                    appendLine("Original bytes: ${com.pathscan.core.Hex.bytes(before)}")
                    appendLine()
                    appendLine("To restore: write this exact byte string back to DID ${block.didHex} on this module.")
                },
            )
            file.absolutePath
        } catch (e: Exception) {
            log.warn("could not save config backup: ${e.message}")
            null
        }
    }

    fun readConfiguration() = runOp("Reading configuration") { _, sc ->
        val def = definition ?: run { say("Import a definition first — a small JSON decode map (.json), not the .ab. See \"Format example\" on the Modules screen."); return@runOp }
        val modules = _modules.value.modules
        if (modules.isEmpty()) { say("Scan modules first"); return@runOp }
        _config.update { it.copy(reading = true, message = null) }
        val out = LinkedHashMap<String, List<com.pathscan.core.DecodedBlock>>()
        try {
            for (module in modules) {
                val dids = def.didsFor(module)
                if (dids.isEmpty()) continue
                val raw = sc.readBlocks(module, dids)
                val blocks = def.blocksFor(module).mapNotNull { b -> raw[b.did]?.let { com.pathscan.core.AsBuilt.decodeBlock(b, it) } }
                if (blocks.isNotEmpty()) out[module.label] = blocks
            }
        } finally {
            _config.update { it.copy(reading = false, decoded = out, message = "Decoded ${out.values.sumOf { b -> b.size }} block(s)") }
        }
        say(if (out.isEmpty()) "No matching configuration blocks answered" else "Decoded configuration for ${out.size} module(s)")
    }

    // ------------------------------------------------------------------ Ford as-built (.ab) file

    data class AsBuiltFileState(
        val vin: String? = null,
        val modules: Int = 0,
        val partNumbers: List<Pair<String, String>> = emptyList(),
        val rows: Int = 0,
        val checksumFailures: Int = 0,
        /** module label -> decoded blocks (when a definition is loaded). */
        val decoded: Map<String, List<com.pathscan.core.DecodedBlock>> = emptyMap(),
    )

    private val _abFile = MutableStateFlow<AsBuiltFileState?>(null)
    val abFile: StateFlow<AsBuiltFileState?> = _abFile.asStateFlow()

    /**
     * Imports Ford's official as-built file (`<VIN>.ab`, downloaded free per-VIN from
     * motorcraftservice.com) and decodes it with the loaded definition. Works offline — it parses
     * a file, no vehicle connection needed. Each row's Ford checksum is verified. Returns null on
     * success, else an error.
     */
    fun importAsBuiltFile(text: String): String? {
        val file = try {
            com.pathscan.core.AsBuiltFileParser.parse(text)
        } catch (e: Exception) {
            return e.message ?: "Could not read the .ab file"
        }
        val decoded = decodeAsBuiltFile(file)
        _abFile.value = AsBuiltFileState(
            vin = file.vin, modules = file.modules.size, partNumbers = file.partNumbers,
            rows = file.rowsParsed, checksumFailures = file.checksumFailures, decoded = decoded,
        )
        log.info("as-built file: VIN ${file.vin}, ${file.modules.size} modules, ${file.rowsParsed} rows, ${file.checksumFailures} checksum failures")
        if (file.checksumFailures > 0) {
            return "Imported. ${file.checksumFailures} of ${file.rowsParsed} rows don't match the standard Ford checksum — common with as-built data (FORScan shows these too); the configuration still imported."
        }
        return null
    }

    /** Decodes an as-built file's blocks with the loaded definition (block N -> DID 0xDE00+N-1). */
    private fun decodeAsBuiltFile(file: com.pathscan.core.AsBuiltFile): Map<String, List<com.pathscan.core.DecodedBlock>> {
        val def = definition ?: return emptyMap()
        val make = this.make ?: "Ford"
        val out = LinkedHashMap<String, List<com.pathscan.core.DecodedBlock>>()
        for (m in file.modules) {
            val module = ModuleScanner.Module(
                bus = ModuleScanner.Bus.CAN, address = m.address, responseId = m.address + 8,
                initMethod = "as-built file", identification = null, dtcs = emptyList(),
                dtcNote = "", dtcService = null, make = make,
            )
            val didBytes = m.didBlocks()
            val blocks = def.blocksFor(module).mapNotNull { b -> didBytes[b.did]?.let { com.pathscan.core.AsBuilt.decodeBlock(b, it) } }
            if (blocks.isNotEmpty()) out[module.label] = blocks
        }
        return out
    }

    fun clearAsBuiltFile() { _abFile.value = null }

    // ------------------------------------------------------------------ bus health

    data class NetworkFault(val moduleLabel: String, val code: String, val description: String, val active: Boolean)

    data class BusDebugState(
        val running: Boolean = false,
        val buses: List<com.pathscan.core.ModuleScanner.BusHealth> = emptyList(),
        val networkFaults: List<NetworkFault> = emptyList(),
    )

    private val _busDebug = MutableStateFlow(BusDebugState())
    val busDebug: StateFlow<BusDebugState> = _busDebug.asStateFlow()

    /** Communication (U-code) faults from the last module scan, which modules can't hear whom. */
    fun networkFaultsFromScan(): List<NetworkFault> =
        _modules.value.modules.flatMap { m ->
            m.faults.filter { it.isCommunication }.map {
                NetworkFault(m.label, it.displayCode, dtcDb.describe(it, make), it.statusText?.contains("Active", ignoreCase = true) == true)
            }
        }

    /**
     * Samples each CAN bus for corruption (error counters + flagged frames) and gathers the
     * communication faults from the last scan. All read-only.
     */
    fun checkBusHealth(buses: List<CanBus> = listOf(CanBus.HS, CanBus.MS)) = runOp("Checking bus health") { _, sc ->
        _busDebug.update { it.copy(running = true, networkFaults = networkFaultsFromScan()) }
        val results = ArrayList<com.pathscan.core.ModuleScanner.BusHealth>()
        try {
            for (bus in buses) {
                _busy.value = Busy("Sampling ${bus.label}")
                results += sc.busHealth(bus)
                _busDebug.update { it.copy(buses = results.toList()) }
            }
        } finally {
            _busDebug.update { it.copy(running = false, buses = results.toList(), networkFaults = networkFaultsFromScan()) }
        }
        val worst = results.mapNotNull { it.status?.health }.maxByOrNull { it.ordinal }
        say("Bus health checked" + (worst?.let { ": worst ${it.name.lowercase().replace('_', ' ')}" } ?: ""))
    }

    // ------------------------------------------------------------------ odometer check

    private val _odometer = MutableStateFlow<com.pathscan.core.OdometerReport?>(null)
    val odometer: StateFlow<com.pathscan.core.OdometerReport?> = _odometer.asStateFlow()

    /**
     * Gathers odometer readings from the standardized OBD PID and from any module whose imported
     * definition marks a field with role "odometer", compares them, and checks them against this
     * VIN's stored history (a value that dropped since last time is a hard rollback flag). All
     * read-only. Stores the new readings to history.
     */
    fun checkOdometer() = runOp("Checking odometer") { session, sc ->
        val readings = ArrayList<com.pathscan.core.OdometerReading>()
        session.readOdometer()?.let { readings += com.pathscan.core.OdometerReading("OBD standard (PID A6)", it, "standard") }
        val def = definition
        if (def != null) {
            for (module in _modules.value.modules) {
                for (block in def.blocksFor(module)) {
                    val odoFields = block.fields.filter { it.role.equals("odometer", ignoreCase = true) }
                    if (odoFields.isEmpty()) continue
                    val raw = sc.readBlocks(module, listOf(block.did))[block.did] ?: continue
                    for (field in odoFields) {
                        val v = com.pathscan.core.AsBuilt.extract(raw, field) ?: continue
                        val inUnit = v * field.scale
                        val km = if (field.unit.equals("mi", ignoreCase = true)) inUnit * 1.609344 else inUnit
                        readings += com.pathscan.core.OdometerReading(module.label, km, "${block.didHex}/${field.name}")
                    }
                }
            }
        }
        val vin = (_connection.value as? Connection.Connected)?.vin
        val history = vin?.let { settings.odometerHistory(it) } ?: emptyList()
        val report = com.pathscan.core.Odometer.compare(readings, history)
        _odometer.value = report
        vin?.let { settings.addOdometerHistory(it, readings) }
        log.info("odometer: ${report.verdict} — ${report.summary}")
        readings.forEach { log.info("  ${it.source}: ${"%,.0f".format(it.km)} km (${it.origin})") }
        if (readings.isEmpty()) say("No odometer source responded. The vehicle may not support the standard odometer PID (A6); to add a module source, import a definition (a JSON decode map) that marks an odometer field.")
        else say(report.summary)
    }

    // ------------------------------------------------------------------ live module read-out (HVAC) and PATS status

    /** One decoded value for a live/status read-out: the field name, its formatted value, a note. */
    data class ReadField(val name: String, val value: String, val notes: String? = null)

    data class LiveRead(
        val running: Boolean = false,
        val moduleLabel: String? = null,
        val title: String = "",
        val fields: List<ReadField> = emptyList(),
        val updatedAt: Long = 0,
    )

    data class PatsState(
        val reading: Boolean = false,
        val moduleLabel: String? = null,
        val fields: List<ReadField> = emptyList(),
        val readAt: LocalDateTime? = null,
        val message: String? = null,
    )

    private val _hvac = MutableStateFlow(LiveRead(title = "Climate / HVAC"))
    val hvac: StateFlow<LiveRead> = _hvac.asStateFlow()

    private val _pats = MutableStateFlow(PatsState())
    val pats: StateFlow<PatsState> = _pats.asStateFlow()

    /** Formats one field's raw value using its definition (label map, else scaled value + unit). */
    private fun decodeReadFields(
        def: com.pathscan.core.AsBuiltDefinition,
        module: ModuleScanner.Module,
        raw: Map<Int, IntArray>,
        roles: Set<String>,
    ): List<ReadField> = def.fieldsWithRole(module, roles).mapNotNull { (block, field) ->
        val bytes = raw[block.did] ?: return@mapNotNull null
        val v = com.pathscan.core.AsBuilt.extract(bytes, field) ?: return@mapNotNull null
        val text = when {
            field.values[v] != null -> field.values[v]!!
            field.scale != 1.0 || field.unit != null -> {
                val scaled = v * field.scale
                val num = if (scaled == Math.floor(scaled)) "%,.0f".format(scaled) else "%,.1f".format(scaled)
                num + (field.unit?.let { " $it" } ?: "")
            }
            else -> v.toString()
        }
        ReadField(field.name, text, field.notes)
    }

    private val hvacRoles = setOf("hvac", "climate")
    private val patsRoles = setOf("pats", "pats_keys", "pats_status", "immobilizer")

    /**
     * Streams the climate module's live values. Definition-driven: it reads the fields the imported
     * definition marks with role "hvac"/"climate" on whichever scanned module carries them, with
     * UDS 0x22 only (read-only; no unlock, no writes). Keeps the module session open and re-reads
     * a few times a second until stopped.
     */
    fun startHvac() = runOp("HVAC live") { _, sc ->
        val def = definition ?: run { say("Import a definition that marks HVAC fields first — a small JSON decode map (.json), not the .ab. See \"Format example\" on the Modules screen."); return@runOp }
        val module = def.modulesWithRole(_modules.value.modules, hvacRoles).firstOrNull()
            ?: run { say("No scanned module has HVAC fields in the loaded definition. Scan modules first, then import a definition that marks the climate module's live values."); return@runOp }
        val dids = def.fieldsWithRole(module, hvacRoles).map { it.first.did }.distinct()
        _hvac.update { LiveRead(running = true, moduleLabel = module.label, title = "Climate / HVAC") }
        try {
            sc.pollLive(module, dids, intervalMs = 500) { raw ->
                val fields = decodeReadFields(def, module, raw, hvacRoles)
                _hvac.update { it.copy(fields = fields, updatedAt = System.currentTimeMillis()) }
            }
        } finally {
            _hvac.update { it.copy(running = false) }
        }
    }

    fun stopHvac() = cancel()

    /**
     * Reads the immobilizer/PATS status once: how many keys are programmed and the system state, as
     * the imported definition marks them (role "pats"/"pats_keys"/"pats_status"/"immobilizer").
     * Read-only (UDS 0x22). PathScan does not program keys or defeat the immobilizer; this only
     * reports what the module already stores.
     */
    fun readPats() = runOp("Reading PATS status") { _, sc ->
        val def = definition ?: run { say("Import a definition that marks PATS fields first — a small JSON decode map (.json), not the .ab. See \"Format example\" on the Modules screen."); return@runOp }
        val module = def.modulesWithRole(_modules.value.modules, patsRoles).firstOrNull()
            ?: run { say("No scanned module has PATS fields in the loaded definition. Scan modules first, then import a definition that marks the PATS/immobilizer status fields."); return@runOp }
        val dids = def.fieldsWithRole(module, patsRoles).map { it.first.did }.distinct()
        _pats.update { it.copy(reading = true, moduleLabel = module.label, message = null) }
        val fields: List<ReadField>
        try {
            val raw = sc.readOnce(module, dids)
            fields = decodeReadFields(def, module, raw, patsRoles)
        } finally {
            _pats.update { it.copy(reading = false) }
        }
        _pats.value = PatsState(
            reading = false, moduleLabel = module.label, fields = fields, readAt = LocalDateTime.now(),
            message = if (fields.isEmpty()) "No PATS fields answered on ${module.label}." else null,
        )
        say(if (fields.isEmpty()) "PATS: no fields answered" else "PATS status read from ${module.label}")
    }

    // ------------------------------------------------------------------ adapter details

    private val _adapterDetails = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val adapterDetails: StateFlow<List<Pair<String, String>>> = _adapterDetails.asStateFlow()

    fun loadAdapterDetails() = runOp("Reading adapter details") { session, _ ->
        _adapterDetails.value = session.adapterDetails()
    }

    /** One short buzz, used when a dashboard value goes critical. */
    fun vibrateAlert() {
        if (!settings.behavior.value.vibrateOnCritical) return
        val effect = android.os.VibrationEffect.createWaveform(longArrayOf(0, 120, 80, 120), -1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator?.vibrate(effect)
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(android.os.Vibrator::class.java)?.vibrate(effect)
        }
    }

    companion object {
        private const val LIVE_LABEL = "Live data"

        fun hex(v: Int): String = if (v > 0xFF) "%03X".format(v) else "%02X".format(v)

        @SuppressLint("MissingPermission")
        fun deviceName(device: BluetoothDevice): String = try {
            device.name ?: device.address
        } catch (e: SecurityException) {
            device.address
        }
    }
}
