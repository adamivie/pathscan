package com.pathscan.core

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finds and reads diagnostic modules beyond the generic OBD-II engine interface.
 *
 * Nissans of this era expose their modules (engine, transmission, ABS, airbag, body...) through
 * Nissan's own "Consult" diagnostics: KWP2000-style services, reached either on the K-line
 * (addressed per module) or on a CAN bus on pins 6/14 (request id N, answers from N + 0x20).
 * Nissan modules only accept most services inside Nissan's diagnostic session (10 C0); outside it
 * they answer with negative response 0x80.
 *
 * Nissan does not publish the module map, so instead of trusting a hard-coded table this scanner
 * *probes*: it tries each candidate address, records exactly what answers, and reads codes with
 * read-only services. Every exchange with a found module is kept in [Module.exchanges] (and the
 * protocol log) so an unexpected result can be analysed afterwards.
 */
class ModuleScanner(private val obd: ObdSession) {

    /** Vehicle make from the VIN, used only to label module roles. */
    var make: String? = null

    private val elm get() = obd.elm
    private val log get() = elm.log

    enum class Bus { KLINE, CAN }

    data class Module(
        val bus: Bus,
        /** K-line: target address. CAN: request identifier. */
        val address: Int,
        /** CAN: the identifier the module answered from. */
        val responseId: Int? = null,
        val initMethod: String,
        val identification: String?,
        val dtcs: List<Dtc>,
        /** How the codes were read, or why they could not be. */
        val dtcNote: String,
        val dtcService: DtcService?,
        /** "request → response" summaries of every exchange with this module. */
        val exchanges: List<String> = emptyList(),
        /** Whether the module accepted Nissan's diagnostic session (10 C0). */
        val nissanSession: Boolean = false,
        /** Vehicle make at scan time (for role labels). */
        val make: String? = null,
        /** Which CAN bus the module was found on (CAN modules only). */
        val canBus: CanBus = CanBus.HS,
        /** Standardized identity data read from this module (UDS 0x22), decoded. */
        val config: VehicleConfig? = null,
    ) {
        val label: String
            get() = when (bus) {
                Bus.KLINE -> "K-line module 0x${Hex.byte(address)}"
                Bus.CAN -> (if (canBus == CanBus.MS) "MS-CAN module " else "CAN module ") +
                    "${"%03X".format(address)} → ${"%03X".format(responseId ?: 0)}"
            }

        /** Real fault codes (UDS entries whose test simply has not run are left out). */
        val faults: List<Dtc> get() = dtcs.filter { it.isFault }

        /** UDS entries reported only because their test has not run yet. */
        val notRunCount: Int get() = dtcs.size - faults.size

        /** Best guess at the module's role: its own name if it gave one, else address and codes. */
        val roleGuess: String
            get() {
                if (bus == Bus.KLINE) addressRole(address)?.let { return it }
                if (bus == Bus.CAN) canRole(address, make)?.let { return it }
                val letters = dtcs.map { it.code[0] }.toSet()
                return when {
                    letters == setOf('C') -> "chassis (ABS/VDC?)"
                    letters == setOf('B') -> "body/restraints"
                    letters == setOf('P') -> "powertrain"
                    else -> "unknown role"
                }
            }
    }

    enum class DtcService { KWP_18, KWP_17, UDS_19 }

    data class Progress(val done: Int, val total: Int, val current: String, val found: Int)

    data class ScanResult(val modules: List<Module>, val notes: List<String>)

    /** Records exchanges with one module while it is being read. */
    private class Transcript {
        val lines = ArrayList<String>()
        fun add(request: IntArray, responses: List<IntArray>, error: ElmError?) {
            val answer = when {
                responses.isNotEmpty() -> responses.joinToString(" | ") { Hex.bytes(it) }
                error != null -> error.name
                else -> "nothing from this module"
            }
            lines += "${Hex.bytes(request)} → $answer"
        }
    }

    private class ModuleReply(val data: List<IntArray>, val error: ElmError?)

    // ------------------------------------------------------------------------- K-line

    private sealed interface InitResult {
        data class Opened(val method: String) : InitResult
        data object NoAnswer : InitResult
        data object BusBusy : InitResult
    }

    /**
     * Probes each address with a KWP2000 fast init (and optionally a 5-baud init). A responding
     * module is put into Nissan's diagnostic session, identified, and its codes are read.
     *
     * A hung or refused wake-up at one address does not end the scan. If the K-line is reported
     * busy at several addresses in a row even after waiting, something on the bus is still
     * transmitting and further probing cannot succeed, so the K-line part stops with a note.
     */
    suspend fun scanKLine(
        addresses: List<Int>,
        trySlowInit: Boolean,
        onProgress: (Progress) -> Unit,
    ): ScanResult {
        val found = ArrayList<Module>()
        val notes = ArrayList<String>()
        log.info("K-line module scan: ${addresses.size} addresses, slow init ${if (trySlowInit) "on" else "off"}")
        var busyStreak = 0
        try {
            for ((i, addr) in addresses.withIndex()) {
                currentCoroutineContext().ensureActive()
                onProgress(Progress(i, addresses.size, "K-line 0x${Hex.byte(addr)}", found.size))
                when (val r = openKLine(addr, trySlowInit)) {
                    is InitResult.Opened -> {
                        busyStreak = 0
                        log.info("module answered at 0x${Hex.byte(addr)} (${r.method})")
                        found += readKLineModule(addr, r.method)
                        closeKLine()
                    }
                    InitResult.NoAnswer -> busyStreak = 0
                    InitResult.BusBusy -> {
                        busyStreak++
                        log.warn("K-line busy at 0x${Hex.byte(addr)} (streak $busyStreak); waiting for it to go quiet")
                        if (busyStreak >= BUSY_STREAK_LIMIT) {
                            notes += "Stopped the K-line scan at 0x${Hex.byte(addr)}: the K-line stayed busy (another device kept " +
                                "transmitting). Turn the ignition off for 10 seconds, then on, before reading codes again."
                            break
                        }
                        delay(BUSY_WAIT_MS)
                    }
                }
            }
            onProgress(Progress(addresses.size, addresses.size, "done", found.size))
        } finally {
            withContext(NonCancellable) { restoreAndNote(notes) }
        }
        if (found.isEmpty() && notes.isEmpty()) notes += "No K-line module answered."
        return ScanResult(found, notes)
    }

    /** Opens a KWP2000 link to [address]. Timeouts and bus-busy are results, not exceptions. */
    private suspend fun openKLine(address: Int, trySlowInit: Boolean): InitResult {
        val a = Hex.byte(address)
        elm.at("PC")
        elm.at("SP5")
        elm.at("SH 81 $a F1")
        elm.at("KW0") // Nissan modules may send non-standard key bytes
        elm.at("WM 81 $a F1 3E") // keep-alive goes to this module, not the default functional address
        when (val fast = initAttempt("FI", 6_000)) {
            InitResult.NoAnswer -> Unit
            else -> return fast.withMethod("fast init")
        }
        if (!trySlowInit) return InitResult.NoAnswer
        elm.at("PC")
        elm.at("SP4")
        elm.at("IIA $a")
        elm.at("SH 81 $a F1")
        elm.at("KW0")
        elm.at("WM 81 $a F1 3E")
        return initAttempt("SI", 8_000).withMethod("5-baud init")
    }

    private fun InitResult.withMethod(method: String): InitResult =
        if (this is InitResult.Opened) InitResult.Opened(method) else this

    private suspend fun initAttempt(command: String, timeoutMs: Long): InitResult {
        val reply = try {
            elm.at(command, timeoutMs = timeoutMs)
        } catch (e: ElmTimeoutException) {
            // The adapter is stuck trying to initialise, almost always because the line is not
            // idle. ElmLink has already interrupted it and brought it back to the prompt.
            return InitResult.BusBusy
        }
        val text = reply.lines.joinToString(" ").uppercase()
        return when {
            text.contains("BUSY") -> InitResult.BusBusy
            reply.ok && text.contains("OK") && !text.contains("ERROR") -> InitResult.Opened("")
            else -> InitResult.NoAnswer
        }
    }

    private suspend fun closeKLine() {
        try {
            elm.request(intArrayOf(0x82), timeoutMs = 2_000)
        } catch (e: ElmTimeoutException) {
            log.warn("no answer to stopCommunication")
        }
        elm.at("PC")
    }

    private suspend fun readKLineModule(address: Int, method: String): Module {
        val t = Transcript()
        val send: suspend (IntArray) -> List<IntArray> = { p -> klineRequest(address, p, t) }
        val session = openNissanSession(send)
        val ident = kwpIdentification(send)
        val (dtcs, note, service) = readModuleDtcs(send)
        val config = readConfig(send)
        return Module(Bus.KLINE, address, null, method, ident, dtcs, note, service, t.lines, session, make, config = config)
    }

    private suspend fun klineRequest(
        address: Int,
        payload: IntArray,
        transcript: Transcript?,
        allowClear: Boolean = false,
        allowWrite: Boolean = false,
    ): List<IntArray> {
        val r = moduleRequest(payload, ObdProtocol.Bus.KLINE_14230, address, allowClear, allowWrite)
        transcript?.add(payload, r.data, r.error)
        return r.data
    }

    /** Clears codes in one K-line module (KWP2000 service 14, all groups). */
    suspend fun clearKLineModule(address: Int, trySlowInit: Boolean): Boolean {
        val notes = ArrayList<String>()
        try {
            val r = openKLine(address, trySlowInit)
            if (r !is InitResult.Opened) return false
            log.info("clearing codes in module 0x${Hex.byte(address)} (${r.method})")
            val send: suspend (IntArray) -> List<IntArray> = { p -> klineRequest(address, p, null) }
            openNissanSession(send)
            val resp = klineRequest(address, intArrayOf(0x14, 0xFF, 0x00), null, allowClear = true)
            closeKLine()
            return reportClear(resp)
        } finally {
            withContext(NonCancellable) { restoreAndNote(notes) }
        }
    }

    // ------------------------------------------------------------------------- CAN

    /**
     * Probes 11-bit CAN request identifiers. Each id gets tester-present first and, if nothing
     * answers, Nissan's diagnostic session request; any reply (positive or negative) proves a
     * module. Identifiers already seen as answers, and the standard OBD answer range, are never
     * transmitted on. Aborts quickly if the connector has no CAN bus.
     */
    suspend fun scanCan(requestIds: List<Int>, bus: CanBus = CanBus.HS, onProgress: (Progress) -> Unit): ScanResult {
        val notes = ArrayList<String>()
        val found = ArrayList<Module>()
        log.info("${bus.label} module scan (${bus.pins}): ${requestIds.size} identifiers")
        try {
            selectBus(bus)
            elm.at("CAF1")
            elm.at("H1")
            elm.at("ST 19") // ~100 ms response timeout per probe
            // Accept answers only from the diagnostic response range: 0x7xx on HS/MS-CAN, 0x6xx
            // on GM single-wire CAN (GMLAN answers request 0x24x from 0x64x).
            elm.at(if (bus == CanBus.SW) "CF 600" else "CF 700")
            elm.at("CM 700")
            val responders = LinkedHashMap<Int, Int>()
            for ((i, req) in requestIds.withIndex()) {
                currentCoroutineContext().ensureActive()
                onProgress(Progress(i, requestIds.size, "CAN ${"%03X".format(req)}", responders.size))
                if (req in responders.values || req in 0x7E8..0x7EF) continue
                elm.at("SH ${"%03X".format(req)}")
                var answerFrom: Int? = null
                for (probe in listOf(TESTER_PRESENT, NISSAN_SESSION)) {
                    val reply = elm.request(probe, timeoutMs = 3_000)
                    if (reply.error == ElmError.CAN_ERROR || reply.error == ElmError.BUS_ERROR) {
                        notes += "No ${bus.label} on ${bus.pins} (adapter reported ${reply.error.description.lowercase()})."
                        return ScanResult(emptyList(), notes)
                    }
                    if (reply.error == ElmError.UNKNOWN_COMMAND && bus != CanBus.HS) {
                        notes += "This adapter cannot reach ${bus.label} (needs an OBDLink with that transceiver)."
                        return ScanResult(emptyList(), notes)
                    }
                    if (!reply.ok) continue
                    val answer = FrameParser.parse(reply.lines, ObdProtocol.Bus.CAN_11).messages.firstOrNull { it.source != req }
                    if (answer != null) {
                        answerFrom = answer.source
                        break
                    }
                }
                if (answerFrom != null) {
                    log.info("CAN module answered request ${"%03X".format(req)} from ${"%03X".format(answerFrom)}")
                    responders[req] = answerFrom
                }
            }
            elm.at("ST 32")
            for ((req, resp) in responders) {
                currentCoroutineContext().ensureActive()
                onProgress(Progress(requestIds.size, requestIds.size, "reading ${"%03X".format(req)}", responders.size))
                found += readCanModule(req, resp).copy(canBus = bus)
            }
            onProgress(Progress(requestIds.size, requestIds.size, "done", found.size))
        } finally {
            withContext(NonCancellable) { restoreAndNote(notes) }
        }
        if (found.isEmpty() && notes.isEmpty()) notes += "No CAN module answered."
        return ScanResult(found, notes)
    }

    private suspend fun readCanModule(req: Int, resp: Int): Module {
        selectCanModule(req, resp)
        val t = Transcript()
        val send: suspend (IntArray) -> List<IntArray> = { p -> canRequest(resp, p, t) }
        val session = openNissanSession(send)
        val ident = kwpIdentification(send)
        val (dtcs, note, service) = readModuleDtcs(send)
        val config = readConfig(send)
        if (session) send(DEFAULT_SESSION) // hand the module back to its normal state
        return Module(Bus.CAN, req, resp, "ISO-TP", ident, dtcs, note, service, t.lines, session, make, config = config)
    }

    /** HS-CAN uses the standard ELM protocol 6; Ford MS-CAN needs the OBDLink preset 53. */
    private suspend fun selectBus(bus: CanBus) {
        elm.at("PC")
        when (bus) {
            CanBus.HS -> elm.at("SP6")
            CanBus.MS, CanBus.SW -> {
                val r = elm.st("P${bus.isoTpPreset}")
                if (r.error == ElmError.UNKNOWN_COMMAND) log.warn("adapter rejected STP ${bus.isoTpPreset} (no MS-CAN support)")
            }
        }
    }

    private suspend fun selectCanModule(req: Int, resp: Int) {
        val r = "%03X".format(req)
        elm.at("SH $r")
        elm.at("CRA ${"%03X".format(resp)}")
        // Multi-frame answers need flow control sent to this module's request id (Nissan modules
        // do not use the generic 7E0/7E8 offset).
        elm.at("FCSH $r")
        elm.at("FCSD 30 00 00")
        elm.at("FCSM 1")
    }

    private suspend fun canRequest(
        resp: Int,
        payload: IntArray,
        transcript: Transcript?,
        allowClear: Boolean = false,
        allowWrite: Boolean = false,
    ): List<IntArray> {
        val r = moduleRequest(payload, ObdProtocol.Bus.CAN_11, resp, allowClear, allowWrite)
        transcript?.add(payload, r.data, r.error)
        return r.data
    }

    /** Clears codes in one CAN module, using whichever service family it answered to. */
    suspend fun clearCanModule(module: Module): Boolean {
        val resp = module.responseId ?: return false
        val notes = ArrayList<String>()
        try {
            selectBus(module.canBus)
            elm.at("CAF1")
            elm.at("H1")
            selectCanModule(module.address, resp)
            val send: suspend (IntArray) -> List<IntArray> = { p -> canRequest(resp, p, null) }
            if (module.nissanSession) openNissanSession(send)
            val payload = if (module.dtcService == DtcService.UDS_19) intArrayOf(0x14, 0xFF, 0xFF, 0xFF) else intArrayOf(0x14, 0xFF, 0x00)
            log.info("clearing codes in CAN module ${"%03X".format(module.address)}")
            val ok = reportClear(canRequest(resp, payload, null, allowClear = true))
            if (module.nissanSession) send(DEFAULT_SESSION)
            return ok
        } finally {
            withContext(NonCancellable) { restoreAndNote(notes) }
        }
    }

    /** Outcome of a guided configuration write: what was in the module before and after. */
    data class WriteOutcome(
        val ok: Boolean,
        val before: IntArray?,
        val requested: IntArray?,
        val after: IntArray?,
        val message: String,
    )

    /**
     * Read-modify-write-verify on one block of a module, all inside a single diagnostic session:
     * read the current block (0x22), apply the field edits, write it back (0x2E), then read it
     * back and confirm. [before] is always the untouched original so the caller can back it up.
     * Active mode gates this at the policy layer; a security-denied module stops the write.
     */
    suspend fun writeField(module: Module, block: BlockDef, edits: Map<String, Long>): WriteOutcome {
        val hi = block.did shr 8
        val lo = block.did and 0xFF
        var before: IntArray? = null
        var requested: IntArray? = null
        try {
            val send: suspend (IntArray, Boolean) -> List<IntArray> = openWritableModule(module)
                ?: return WriteOutcome(false, null, null, null, "Could not open the module")
            before = send(intArrayOf(0x22, hi, lo), false)
                .firstOrNull { it.size > 3 && it[0] == 0x62 && it[1] == hi && it[2] == lo }?.drop(3)?.toIntArray()
                ?: return WriteOutcome(false, null, null, null, "Block ${block.didHex} could not be read")
            var newBytes = before!!
            for ((fieldName, value) in edits) {
                val field = block.fields.firstOrNull { it.name == fieldName }
                    ?: return WriteOutcome(false, before, null, null, "Unknown field: $fieldName")
                newBytes = try {
                    AsBuilt.applyField(newBytes, field, value)
                } catch (e: IllegalArgumentException) {
                    return WriteOutcome(false, before, null, null, "Cannot set ${field.name}: ${e.message}")
                }
            }
            requested = newBytes
            if (newBytes.contentEquals(before)) return WriteOutcome(true, before, newBytes, before, "No change (value already set)")
            val writeResp = send(intArrayOf(0x2E, hi, lo) + newBytes, true)
            val neg = writeResp.firstOrNull { NegativeResponse.isNegative(it, 0x2E) }
            if (neg != null) {
                val why = NegativeResponse.describe(neg[2])
                return WriteOutcome(false, before, newBytes, null, "Module refused the write: $why")
            }
            if (writeResp.none { it.size >= 3 && it[0] == 0x6E && it[1] == hi && it[2] == lo }) {
                return WriteOutcome(false, before, newBytes, null, "No write confirmation from the module")
            }
            val after = send(intArrayOf(0x22, hi, lo), false)
                .firstOrNull { it.size > 3 && it[0] == 0x62 && it[1] == hi && it[2] == lo }?.drop(3)?.toIntArray()
            val ok = after != null && after.contentEquals(newBytes)
            return WriteOutcome(ok, before, newBytes, after, if (ok) "Write verified" else "Write not confirmed on read-back")
        } finally {
            withContext(NonCancellable) { obd.restoreGeneric() }
        }
    }

    /**
     * Keeps a module session open and reads [dids] repeatedly, calling [onSample] with each
     * cycle's raw values, until the calling coroutine is cancelled. Read-only; restores generic
     * OBD mode afterwards. Used for live read-outs (e.g. HVAC) without re-selecting the bus each
     * cycle.
     */
    suspend fun pollLive(module: Module, dids: List<Int>, intervalMs: Long = 400, onSample: (Map<Int, IntArray>) -> Unit) {
        if (dids.isEmpty()) return
        try {
            val send = openWritableModule(module) ?: return
            while (currentCoroutineContext().isActive) {
                val out = LinkedHashMap<Int, IntArray>()
                for (did in dids) {
                    val hi = did shr 8
                    val lo = did and 0xFF
                    send(intArrayOf(0x22, hi, lo), false)
                        .firstOrNull { it.size > 3 && it[0] == 0x62 && it[1] == hi && it[2] == lo }
                        ?.let { out[did] = it.drop(3).toIntArray() }
                }
                onSample(out)
                delay(intervalMs)
            }
        } finally {
            withContext(NonCancellable) { obd.restoreGeneric() }
        }
    }

    /** Reads [dids] once from a module (one session) and returns the raw values. */
    suspend fun readOnce(module: Module, dids: List<Int>): Map<Int, IntArray> {
        if (dids.isEmpty()) return emptyMap()
        try {
            val send = openWritableModule(module) ?: return emptyMap()
            val out = LinkedHashMap<Int, IntArray>()
            for (did in dids) {
                val hi = did shr 8
                val lo = did and 0xFF
                send(intArrayOf(0x22, hi, lo), false)
                    .firstOrNull { it.size > 3 && it[0] == 0x62 && it[1] == hi && it[2] == lo }
                    ?.let { out[did] = it.drop(3).toIntArray() }
            }
            return out
        } finally {
            withContext(NonCancellable) { obd.restoreGeneric() }
        }
    }

    /** Opens a module for read+write and returns a send lambda (payload, allowWrite) -> responses. */
    private suspend fun openWritableModule(module: Module): (suspend (IntArray, Boolean) -> List<IntArray>)? {
        when (module.bus) {
            Bus.CAN -> {
                val resp = module.responseId ?: return null
                selectBus(module.canBus)
                elm.at("CAF1")
                elm.at("H1")
                selectCanModule(module.address, resp)
                return { p, w -> canRequest(resp, p, null, allowWrite = w) }
            }
            Bus.KLINE -> {
                if (openKLine(module.address, trySlowInit = false) !is InitResult.Opened) return null
                return { p, w -> klineRequest(module.address, p, null, allowWrite = w) }
            }
        }
    }

    /**
     * Re-reads a set of identifiers (UDS 0x22) from an already-discovered module, for applying an
     * imported as-built definition. Read-only; restores generic OBD mode afterwards.
     */
    suspend fun readBlocks(module: Module, dids: List<Int>): Map<Int, IntArray> {
        if (dids.isEmpty()) return emptyMap()
        val out = LinkedHashMap<Int, IntArray>()
        try {
            when (module.bus) {
                Bus.CAN -> {
                    val resp = module.responseId ?: return emptyMap()
                    selectBus(module.canBus)
                    elm.at("CAF1")
                    elm.at("H1")
                    selectCanModule(module.address, resp)
                    if (module.nissanSession) openNissanSession { p -> canRequest(resp, p, null) }
                    for (did in dids) readDid(did) { p -> canRequest(resp, p, null) }?.let { out[did] = it }
                    if (module.nissanSession) canRequest(resp, DEFAULT_SESSION, null)
                }
                Bus.KLINE -> {
                    if (openKLine(module.address, trySlowInit = false) !is InitResult.Opened) return emptyMap()
                    val send: suspend (IntArray) -> List<IntArray> = { p -> klineRequest(module.address, p, null) }
                    if (module.nissanSession) openNissanSession(send)
                    for (did in dids) readDid(did, send)?.let { out[did] = it }
                    closeKLine()
                }
            }
        } finally {
            withContext(NonCancellable) { obd.restoreGeneric() }
        }
        return out
    }

    /**
     * Re-reads one already-discovered module's trouble codes (and identity/config) without the
     * discovery sweep, returning a copy of [module] with fresh results. Talks only to the known
     * address, so it is fast and cannot disturb other modules. Read-only; restores generic OBD
     * mode afterwards. Used to refresh a remembered module set on reconnect.
     */
    suspend fun refreshDtcs(module: Module): Module {
        try {
            when (module.bus) {
                Bus.CAN -> {
                    val resp = module.responseId ?: return module
                    selectBus(module.canBus)
                    elm.at("CAF1")
                    elm.at("H1")
                    selectCanModule(module.address, resp)
                    val t = Transcript()
                    val send: suspend (IntArray) -> List<IntArray> = { p -> canRequest(resp, p, t) }
                    val session = if (module.nissanSession) openNissanSession(send) else false
                    val (dtcs, note, service) = readModuleDtcs(send)
                    val config = readConfig(send)
                    if (session) send(DEFAULT_SESSION)
                    return module.copy(
                        dtcs = dtcs, dtcNote = note, dtcService = service ?: module.dtcService,
                        exchanges = t.lines, config = config,
                    )
                }
                Bus.KLINE -> {
                    if (openKLine(module.address, trySlowInit = false) !is InitResult.Opened) return module
                    val t = Transcript()
                    val send: suspend (IntArray) -> List<IntArray> = { p -> klineRequest(module.address, p, t) }
                    if (module.nissanSession) openNissanSession(send)
                    val (dtcs, note, service) = readModuleDtcs(send)
                    val config = readConfig(send)
                    closeKLine()
                    return module.copy(
                        dtcs = dtcs, dtcNote = note, dtcService = service ?: module.dtcService,
                        exchanges = t.lines, config = config,
                    )
                }
            }
        } finally {
            withContext(NonCancellable) { obd.restoreGeneric() }
        }
    }

    private suspend fun readDid(did: Int, send: suspend (IntArray) -> List<IntArray>): IntArray? {
        val hi = did shr 8
        val lo = did and 0xFF
        val resp = send(intArrayOf(0x22, hi, lo)).firstOrNull { it.size > 3 && it[0] == 0x62 && it[1] == hi && it[2] == lo }
        return resp?.drop(3)?.toIntArray()
    }

    /** A read-only health snapshot of one CAN bus. */
    data class BusHealth(
        val bus: CanBus,
        /** Adapter CAN controller counters (ATCS), or null if not reported. */
        val status: CanStatus?,
        /** Frames the adapter flagged as corrupt during the passive sample. */
        val errorFrames: Int,
        val totalFrames: Int,
        val sampleSeconds: Int,
        /** Set when the bus could not be reached (e.g. no MS-CAN on this adapter). */
        val note: String?,
    ) {
        val errorRate: Double get() = if (totalFrames > 0) errorFrames.toDouble() / totalFrames else 0.0
    }

    /**
     * Passively samples a CAN bus for corruption: listens for [sampleSeconds] counting frames the
     * adapter flags as corrupt, then reads the controller's error counters (ATCS). Receive-only
     * (no ACKs, nothing transmitted). A quiet healthy bus shows no error frames and zero counters;
     * rising receive errors or flagged frames point to wiring/termination or a failing module.
     */
    suspend fun busHealth(bus: CanBus, sampleSeconds: Int = 6): BusHealth {
        try {
            elm.at("PC")
            when (bus) {
                CanBus.HS -> elm.at("SP6")
                CanBus.MS, CanBus.SW -> {
                    if (elm.st("P${bus.rawPreset}").error == ElmError.UNKNOWN_COMMAND) {
                        return BusHealth(bus, null, 0, 0, 0, "This adapter cannot reach ${bus.label}.")
                    }
                }
            }
            elm.at("H1")
            elm.at("S1")
            elm.at("CAF0")
            elm.st("CMM0")
            elm.st("FAC")
            elm.st("FPA 0000,0000")
            var total = 0
            var errors = 0
            withTimeoutOrNull(sampleSeconds * 1000L) {
                elm.monitor("M") { line ->
                    total++
                    if (line.contains("ERROR", ignoreCase = true) || line.contains('<')) errors++
                }
            }
            val cs = elm.at("CS")
            val status = if (cs.ok && cs.lines.isNotEmpty()) CanStatus.parse(cs.lines.joinToString(" ")) else null
            if (total == 0 && status == null) {
                return BusHealth(bus, null, 0, 0, sampleSeconds, "No traffic and no status on ${bus.label}. Is this bus present on the connector?")
            }
            log.info("bus health ${bus.label}: $total frames, $errors flagged corrupt; ATCS ${status?.raw ?: "n/a"}")
            return BusHealth(bus, status, errors, total, sampleSeconds, null)
        } finally {
            withContext(NonCancellable) { obd.restoreGeneric() }
        }
    }

    // ------------------------------------------------------------------------- shared

    private suspend fun moduleRequest(payload: IntArray, bus: ObdProtocol.Bus, source: Int, allowClear: Boolean, allowWrite: Boolean = false): ModuleReply {
        val reply = try {
            elm.request(payload, timeoutMs = 5_000, allowClear = allowClear, allowWrite = allowWrite)
        } catch (e: ElmTimeoutException) {
            log.warn("${Hex.bytes(payload)}: adapter timeout")
            return ModuleReply(emptyList(), ElmError.STOPPED)
        }
        if (!reply.ok) {
            log.info("${"%X".format(source)} ${Hex.bytes(payload)}: ${reply.error?.description}")
            return ModuleReply(emptyList(), reply.error)
        }
        val parsed = FrameParser.parse(reply.lines, bus)
        parsed.problems.forEach { log.warn(it) }
        // Only messages from the module we addressed; drop "response pending" placeholders.
        val data = parsed.messages.filter { it.source == source && !NegativeResponse.isPending(it.data) }.map { it.data }
        return ModuleReply(data, null)
    }

    /** Requests Nissan's diagnostic session. True when the module confirms it (50 C0). */
    private suspend fun openNissanSession(send: suspend (IntArray) -> List<IntArray>): Boolean {
        val responses = send(NISSAN_SESSION)
        val ok = responses.any { it.size >= 2 && it[0] == 0x50 && it[1] == 0xC0 }
        responses.firstOrNull { NegativeResponse.isNegative(it, 0x10) }?.let {
            log.info("module refused Nissan session: ${NegativeResponse.describe(it[2])}")
        }
        return ok
    }

    private suspend fun restoreAndNote(notes: MutableList<String>) {
        val error = obd.restoreGeneric()
        if (error == ElmError.BUS_BUSY && notes.none { it.contains("ignition off") }) {
            notes += "The engine K-line is busy after the scan. Turn the ignition off for 10 seconds, then on, before reading engine codes."
        }
    }

    private fun reportClear(responses: List<IntArray>): Boolean {
        if (responses.any { it.firstOrNull() == 0x54 }) return true
        responses.firstOrNull { NegativeResponse.isNegative(it, 0x14) }?.let {
            log.warn("module refused clear: ${NegativeResponse.describe(it[2])}")
        }
        return false
    }

    /**
     * Asks the module who it is: KWP2000 readECUIdentification (1A 81) first; if that is
     * refused, the standard UDS identifiers system name (F197) and spare-part number (F187).
     */
    private suspend fun kwpIdentification(send: suspend (IntArray) -> List<IntArray>): String? {
        send(intArrayOf(0x1A, 0x81)).firstOrNull { it.firstOrNull() == 0x5A }?.let { return printableOrHex(it.drop(2)) }
        val parts = ArrayList<String>()
        for (did in listOf(0xF197, 0xF187)) {
            val r = send(intArrayOf(0x22, did shr 8, did and 0xFF))
                .firstOrNull { it.size > 3 && it[0] == 0x62 && it[1] == did shr 8 && it[2] == did and 0xFF } ?: continue
            printableOrHex(r.drop(3)).takeIf { it.isNotBlank() }?.let { parts += it }
        }
        return parts.joinToString(" · ").ifBlank { null }
    }

    private fun printableOrHex(body: List<Int>): String {
        val printable = body.filter { it in 0x20..0x7E }
        return if (printable.size >= body.size * 3 / 4 && printable.isNotEmpty()) {
            printable.map { it.toChar() }.joinToString("").trim()
        } else {
            Hex.bytes(body.toIntArray())
        }
    }

    /**
     * Reads the standardized identity identifiers (UDS 0x22) a module exposes, decoded. Only
     * identifiers the module answers positively (0x62) are kept; a "security denied" or
     * "request out of range" negative response just means that field is absent.
     */
    private suspend fun readConfig(send: suspend (IntArray) -> List<IntArray>): VehicleConfig {
        val decoded = ArrayList<DidValue>()
        for (spec in ConfigDids.identity) {
            val hi = spec.did shr 8
            val lo = spec.did and 0xFF
            val resp = send(intArrayOf(0x22, hi, lo)).firstOrNull {
                it.size > 3 && it[0] == 0x62 && it[1] == hi && it[2] == lo
            } ?: continue
            val value = ConfigDids.decode(spec.did, resp.drop(3).toIntArray())
            if (value.decoded.isNotBlank()) decoded += value
        }
        return VehicleConfig(decoded, emptyMap())
    }

    /**
     * Reads trouble codes, trying in order KWP2000 readDTCByStatus (18), KWP2000
     * readStatusOfDTC (17), then UDS reportDTCByStatusMask (19 02). The first positive answer wins.
     */
    private suspend fun readModuleDtcs(send: suspend (IntArray) -> List<IntArray>): Triple<List<Dtc>, String, DtcService?> {
        for (request in listOf(intArrayOf(0x18, 0x02, 0xFF, 0x00), intArrayOf(0x18, 0x00, 0xFF, 0x00))) {
            val positive = send(request).filter { it.firstOrNull() == 0x58 }
            if (positive.isNotEmpty()) {
                return Triple(positive.flatMap { parseKwpDtcs(it) }.distinct(), "read with KWP2000 ${Hex.bytes(request)}", DtcService.KWP_18)
            }
        }
        val status = send(intArrayOf(0x17, 0xFF, 0x00)).filter { it.firstOrNull() == 0x57 }
        if (status.isNotEmpty()) {
            return Triple(status.flatMap { parseKwpDtcs(it) }.distinct(), "read with KWP2000 17 FF 00", DtcService.KWP_17)
        }
        val uds = send(intArrayOf(0x19, 0x02, 0xFF)).filter { it.firstOrNull() == 0x59 }
        if (uds.isNotEmpty()) {
            return Triple(uds.flatMap { parseUdsDtcs(it) }.distinct(), "read with UDS 19 02 FF", DtcService.UDS_19)
        }
        return Triple(emptyList(), "module answered but did not accept a read-codes request (see exchanges)", null)
    }

    companion object {
        /** Nissan's diagnostic session; most services are refused (NRC 0x80) outside it. */
        val NISSAN_SESSION = intArrayOf(0x10, 0xC0)
        val DEFAULT_SESSION = intArrayOf(0x10, 0x81)
        val TESTER_PRESENT = intArrayOf(0x3E, 0x01)

        private const val BUSY_STREAK_LIMIT = 3
        private const val BUSY_WAIT_MS = 2_000L

        /** KWP2000 58/57 response: count, then (hi, lo, status) triplets. */
        fun parseKwpDtcs(data: IntArray): List<Dtc> {
            if (data.size < 2) return emptyList()
            val out = ArrayList<Dtc>()
            var i = 2
            while (i + 2 < data.size) {
                val hi = data[i]
                val lo = data[i + 1]
                if (hi != 0 || lo != 0) out += Dtc.decode(hi, lo, status = data[i + 2])
                i += 3
            }
            return out
        }

        /** UDS 59 02 response: availability mask, then (hi, mid, failureType, status) records. */
        fun parseUdsDtcs(data: IntArray): List<Dtc> {
            if (data.size < 3) return emptyList()
            val out = ArrayList<Dtc>()
            var i = 3
            while (i + 3 < data.size) {
                if (data[i] != 0 || data[i + 1] != 0 || data[i + 2] != 0) {
                    out += Dtc.decode(data[i], data[i + 1], status = data[i + 3], failureType = data[i + 2])
                }
                i += 4
            }
            return out
        }

        /**
         * Typical role by address range in the SAE J2178 physical address plan that KWP2000
         * K-line networks commonly follow. A guess, shown as such in the UI.
         */
        fun addressRole(address: Int): String? = when (address) {
            in 0x10..0x17 -> "engine (typical range)"
            in 0x18..0x1F -> "transmission (typical range)"
            in 0x28..0x2F -> "brakes/ABS (typical range)"
            in 0x30..0x37 -> "steering (typical range)"
            in 0x38..0x3F -> "suspension (typical range)"
            in 0x58..0x5F -> "restraints/airbag (typical range)"
            else -> null
        }

        fun canRole(requestId: Int, make: String? = null): String? {
            when (requestId) {
                0x7E0 -> return "engine (standard OBD id)"
                0x7E1 -> return "transmission (standard OBD id)"
            }
            if (make == "Ford" || make == "Lincoln") fordRoles[requestId]?.let { return "$it (typical Ford address)" }
            return null
        }

        /**
         * Commonly documented Ford/Lincoln CAN diagnostic addresses; shown as "typical", not
         * certain, because the module at an address varies with model year and options. Sourced
         * from the community CarCoding Ford ECU map plus FORScan-derived community tables; acronyms
         * kept so a label can be traced back. Addresses not listed here stay "unknown role" rather
         * than being guessed.
         */
        private val fordRoles = mapOf(
            0x703 to "all-wheel drive / transfer case (AWD)",
            0x706 to "front camera / ADAS (IPMA)",
            0x716 to "gateway (GWM)",
            0x720 to "instrument cluster (IPC)",
            0x721 to "vehicle dynamics / suspension (VDM)",
            0x723 to "HV battery energy control B (BECMB)",
            0x724 to "steering column control (SCCM)",
            0x725 to "wireless accessory charging (WACM)",
            0x726 to "body control (BCM)",
            0x727 to "audio (ACM)",
            0x730 to "power steering (PSCM)",
            0x731 to "remote function actuator — immobiliser/alarm (RFA)",
            0x732 to "gear shift module (GSM)",
            0x733 to "climate control (HVAC)",
            0x734 to "headlamp control (HCM)",
            0x736 to "parking aid (PAM)",
            0x737 to "restraints (airbags) (RCM)",
            0x740 to "driver door module (DDM)",
            0x741 to "passenger door module (PDM)",
            0x744 to "driver seat module (DSM)",
            0x746 to "DC/DC converter (DCDC)",
            0x750 to "pedestrian alert control (PACM)",
            0x754 to "telematics / FordPass (TCU)",
            0x757 to "trailer brake (TBM)",
            0x760 to "ABS / stability control",
            0x761 to "transfer case (TCCM)",
            0x762 to "steering (SCMF)",
            0x764 to "adaptive cruise radar (CCM)",
            0x765 to "occupant classification — airbag (OCSM)",
            0x775 to "liftgate / rear gate module (RGTM)",
            0x783 to "audio DSP amplifier (DSP)",
            0x791 to "trailer module (TRM)",
            0x792 to "all-terrain control (ATCM)",
            0x797 to "steering angle sensor (SASM)",
            0x7B2 to "head-up display (HUD)",
            0x7C4 to "blind spot left (SODL)",
            0x7C5 to "steering effort control (SECM)",
            0x7C6 to "blind spot right (SODR)",
            0x7D0 to "SYNC / infotainment (APIM)",
            0x7D1 to "on-board charger (OBCC)",
            0x7E2 to "charger / secondary OBD (SOBDM)",
            0x7E4 to "HV battery energy control (BECM)",
        )

        /** Addresses tried by the quick scan: the J2178 ranges most likely to hold a module. */
        val quickKLineAddresses: List<Int> =
            (0x10..0x1F) + (0x28..0x2F) + (0x30..0x3F) + (0x40..0x47) + (0x58..0x5F) + (0x60..0x63)

        /** Every assignable physical address; excludes the testers (F0-FF) and functional 33/6A. */
        val fullKLineAddresses: List<Int> = (0x01..0xEF).filter { it != 0x33 && it != 0x6A }

        /** Every 11-bit diagnostic request id except the functional broadcast 7DF. */
        val canRequestIds: List<Int> = (0x700..0x7F7).filter { it != 0x7DF }

        /** GMLAN single-wire CAN physical request ids (typical range; experimental). */
        val gmlanRequestIds: List<Int> = (0x240..0x25F).toList()
    }
}
