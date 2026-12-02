package com.pathscan.core

import java.io.IOException

class VehicleNotConnectedException(message: String) : IOException(message)

data class AdapterInfo(
    val elmVersion: String,
    val deviceDescription: String?,
    val batteryVoltage: String?,
)

/** Result of one functional (broadcast) OBD-II request. */
data class ObdResponse(
    val reply: ElmReply,
    val messages: List<EcuMessage>,
    val problems: List<String>,
) {
    val error: ElmError? get() = reply.error
    fun from(source: Int): List<EcuMessage> = messages.filter { it.source == source }
}

data class MonitorStatus(
    val source: Int,
    val milOn: Boolean,
    val storedCodeCount: Int,
    val compressionIgnition: Boolean,
    /** Monitor name to completion state; only monitors the ECU says it supports are listed. */
    val monitors: List<Monitor>,
) {
    data class Monitor(val name: String, val complete: Boolean)
}

data class CodeReadResult(
    val stored: Map<Int, List<Dtc>>,
    val pending: Map<Int, List<Dtc>>,
    /** null when the vehicle does not support mode 0A (pre-CAN vehicles usually don't). */
    val permanent: Map<Int, List<Dtc>>?,
)

data class FreezeFrame(val source: Int, val trigger: Dtc, val values: List<Pair<Pid, Double>>)

data class LiveValue(val pid: Pid, val source: Int, val value: Double)

/**
 * Generic SAE J1979 OBD-II over an ELM327: works on any 1996+ (US) vehicle regardless of make.
 */
class ObdSession(val elm: ElmLink) {

    var protocol: ObdProtocol? = null
        private set

    /** Supported mode 01 PIDs per responding ECU, filled by [connectVehicle]. */
    var supportedPids: Map<Int, Set<Int>> = emptyMap()
        private set

    /** The ECU answering the most PIDs, normally the engine ECM. */
    val primaryEcu: Int? get() = supportedPids.maxByOrNull { it.value.size }?.key

    private val log get() = elm.log

    /** Resets the adapter and applies the settings every parser here relies on. */
    suspend fun initializeAdapter(): AdapterInfo {
        val reset = elm.at("Z", timeoutMs = 5_000)
        val version = reset.lines.lastOrNull { it.contains("ELM", ignoreCase = true) || it.contains("STN", true) }
            ?: reset.lines.lastOrNull().orEmpty()
        applyBaseSettings()
        val description = try {
            elm.st("DI").takeIf { it.ok }?.lines?.firstOrNull()
        } catch (e: ElmTimeoutException) {
            null
        }
        val voltage = elm.at("RV").lines.firstOrNull()
        log.info("adapter: $version / ${description ?: "no STN id (plain ELM327 clone?)"} / battery $voltage")
        return AdapterInfo(version, description, voltage)
    }

    private suspend fun applyBaseSettings() {
        for (cmd in listOf("E0", "L0", "S1", "H1", "AT1", "CAF1")) {
            val r = elm.at(cmd)
            if (!r.ok) log.warn("adapter rejected AT$cmd: ${r.text}")
        }
    }

    /**
     * Selects a protocol (auto-search by default), proves the vehicle answers, and reads which
     * PIDs each ECU supports. The ignition must be on.
     */
    suspend fun connectVehicle(preferred: ObdProtocol = ObdProtocol.AUTO): ObdProtocol {
        elm.at("SP${preferred.elmCode}")
        // The first request triggers the protocol search, which on K-line can take ~10 s.
        val first = elm.request(intArrayOf(0x01, 0x00), timeoutMs = 20_000)
        if (!first.ok) {
            protocol = null
            throw VehicleNotConnectedException(
                "Vehicle did not answer (${first.error?.description}). Is the ignition on?",
            )
        }
        val dpn = elm.at("DPN").lines.firstOrNull().orEmpty()
        val detected = ObdProtocol.fromDpn(dpn)
            ?: throw VehicleNotConnectedException("Adapter reported unknown protocol \"$dpn\"")
        protocol = detected
        log.info("vehicle protocol: ${detected.label}")
        supportedPids = readSupportedPids(first)
        log.info("ECUs: " + supportedPids.entries.joinToString { "${"%X".format(it.key)} (${it.value.size} PIDs)" })
        return detected
    }

    /**
     * Puts the adapter back into generic OBD-II mode after a module scan changed headers,
     * filters or protocol.
     */
    suspend fun restoreGeneric(): ElmError? {
        val p = protocol ?: return null
        elm.at("PC")
        elm.at("D")
        applyBaseSettings()
        elm.at("SP${p.elmCode}")
        val probe = try {
            elm.request(intArrayOf(0x01, 0x00), timeoutMs = 20_000)
        } catch (e: ElmTimeoutException) {
            log.warn("vehicle did not answer after restoring generic mode: adapter timeout")
            return ElmError.STOPPED
        }
        if (!probe.ok) log.warn("vehicle did not answer after restoring generic mode: ${probe.error?.description}")
        return probe.error
    }

    suspend fun query(
        payload: IntArray,
        timeoutMs: Long = 5_000,
        allowClear: Boolean = false,
        expectedResponses: Int? = null,
        allowWrite: Boolean = false,
    ): ObdResponse {
        val p = protocol ?: throw VehicleNotConnectedException("Not connected to the vehicle")
        val reply = elm.request(payload, timeoutMs, allowClear, expectedResponses, allowWrite)
        return toResponse(reply, p)
    }

    /** How many ECUs answered "supported" for this mode 01 PID, or null if unknown. */
    private fun answeringEcus(pid: Int): Int? =
        supportedPids.values.count { pid in it }.takeIf { it > 0 }

    /** Multi-PID mode 01 requests turned out unsupported by this vehicle; use single requests. */
    private var multiPidRejected = false

    /**
     * Reads several mode 01 values. On CAN, up to six PIDs go in one request (allowed by SAE
     * J1979 for ISO 15765) and the reply is split by each PID's length; anything missing is read
     * individually. Other buses read one PID per request. Response-count hints are added
     * whenever the number of answering ECUs is known.
     */
    suspend fun readPids(pids: List<Pid>, source: Int? = primaryEcu): Map<Int, Double> {
        val out = HashMap<Int, Double>()
        if (protocol?.isCan == true && !multiPidRejected && pids.size > 1) {
            // Keep every live request inside one CAN frame (reply <= 7 bytes: 0x41 + per-PID
            // echo + data), so the fast live path never needs multi-frame flow control, which is
            // slower and can stall. A single-frame reply also lets us send a response-count hint.
            for (batch in singleFrameBatches(pids)) {
                val req = intArrayOf(0x01) + batch.map { it.id }.toIntArray()
                val ecus = batch.mapNotNull { answeringEcus(it.id) }.maxOrNull()
                val r = try {
                    query(req, timeoutMs = 2_000, expectedResponses = ecus)
                } catch (e: ElmTimeoutException) {
                    elm.log.warn("live multi-PID read timed out; will retry next cycle")
                    continue
                }
                val msgs = if (source != null) r.from(source) else r.messages
                msgs.firstOrNull { it.data.firstOrNull() == 0x41 }?.let { out += parseMultiPid(it.data, batch) }
            }
            val missing = pids.filter { it.id !in out }
            if (missing.size == pids.size) {
                multiPidRejected = true
                elm.log.info("multi-PID requests not answered; using single requests")
            }
            for (pid in missing) readPidSafe(pid, source)?.let { out[pid.id] = it }
            return out
        }
        for (pid in pids) readPidSafe(pid, source)?.let { out[pid.id] = it }
        return out
    }

    /** Like [readPid] but a per-read adapter timeout yields null instead of ending live data. */
    private suspend fun readPidSafe(pid: Pid, source: Int?): Double? = try {
        readPid(pid, source)
    } catch (e: ElmTimeoutException) {
        elm.log.warn("live read of ${pid.name} timed out; skipping this cycle")
        null
    }

    /** Standardized odometer (mode 01 PID A6), in km, when the vehicle supports it. */
    suspend fun readOdometer(): Double? {
        val pid = Pids.get(0xA6) ?: return null
        val r = query(intArrayOf(0x01, 0xA6))
        val msg = r.messages.firstOrNull { it.data.size >= 2 + pid.bytes && it.data[0] == 0x41 && it.data[1] == 0xA6 } ?: return null
        return pid.decode(msg.data.copyOfRange(2, 2 + pid.bytes))
    }

    /** Battery voltage with two decimals from an OBDLink (STVR), falling back to ATRV. */
    suspend fun readVoltagePrecise(): Double? {
        val st = elm.st("VR2")
        if (st.ok) st.lines.firstOrNull()?.let { parseVoltage(it) }?.let { return it }
        return readAdapterVoltage()
    }

    /** Identification the adapter reports about itself (OBDLink extended info where supported). */
    suspend fun adapterDetails(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        suspend fun add(label: String, cmd: suspend () -> ElmReply) {
            val r = try { cmd() } catch (e: ElmTimeoutException) { return }
            if (r.ok && r.lines.isNotEmpty()) out += label to r.lines.joinToString("\n")
        }
        add("ELM version") { elm.at("I") }
        add("Device") { elm.st("DI") }
        add("Firmware") { elm.st("I") }
        add("Serial number") { elm.st("SN") }
        add("Power-on resets") { elm.st("DICPO") }
        add("Extended info") { elm.st("DIX") }
        return out
    }

    private fun toResponse(reply: ElmReply, p: ObdProtocol): ObdResponse {
        if (!reply.ok) return ObdResponse(reply, emptyList(), emptyList())
        val parsed = FrameParser.parse(reply.lines, p.bus)
        parsed.problems.forEach { log.warn(it) }
        return ObdResponse(reply, parsed.messages, parsed.problems)
    }

    private suspend fun readSupportedPids(first: ElmReply): Map<Int, Set<Int>> {
        val p = protocol ?: return emptyMap()
        val result = HashMap<Int, MutableSet<Int>>()
        var response = toResponse(first, p)
        var base = 0x00
        while (true) {
            var anyContinues = false
            for (m in response.messages) {
                if (m.data.size < 6 || m.data[0] != 0x41 || m.data[1] != base) continue
                val set = result.getOrPut(m.source) { HashSet() }
                for (byteIndex in 0 until 4) {
                    val b = m.data[2 + byteIndex]
                    for (bit in 0 until 8) {
                        if (b and (0x80 shr bit) != 0) set += base + byteIndex * 8 + bit + 1
                    }
                }
                if (base + 0x20 in set) anyContinues = true
            }
            if (!anyContinues || base >= 0xC0) break
            base += 0x20
            response = query(intArrayOf(0x01, base))
            if (!response.reply.ok) break
        }
        return result
    }

    // ------------------------------------------------------------------ status and codes

    suspend fun readMonitorStatus(): List<MonitorStatus> {
        val r = query(intArrayOf(0x01, 0x01))
        return r.messages.filter { it.data.size >= 6 && it.data[0] == 0x41 && it.data[1] == 0x01 }
            .map { decodeMonitorStatus(it.source, it.data.copyOfRange(2, 6)) }
    }

    suspend fun readCodes(): CodeReadResult {
        val isCan = protocol?.isCan == true
        suspend fun read(mode: Int): Map<Int, List<Dtc>>? {
            val r = query(intArrayOf(mode))
            if (r.error == ElmError.NO_DATA) return emptyMap()
            if (!r.reply.ok) {
                log.warn("mode ${Hex.byte(mode)} failed: ${r.error?.description}")
                return null
            }
            val responseSid = mode + 0x40
            val out = LinkedHashMap<Int, MutableList<Dtc>>()
            for (m in r.messages) {
                if (NegativeResponse.isNegative(m.data, mode)) {
                    log.info("ECU ${"%X".format(m.source)} rejected mode ${Hex.byte(mode)}: ${NegativeResponse.describe(m.data[2])}")
                    continue
                }
                if (m.data.firstOrNull() != responseSid) continue
                out.getOrPut(m.source) { ArrayList() } += Dtc.parseObdResponse(m.data, isCan)
            }
            return out.mapValues { (_, list) -> list.distinctBy { it.code } }
        }
        val stored = read(0x03) ?: emptyMap()
        val pending = read(0x07) ?: emptyMap()
        val permanent = if (isCan) read(0x0A) else null
        return CodeReadResult(stored, pending, permanent)
    }

    /**
     * Mode 04. Also erases freeze frames and resets readiness monitors; the UI must have the
     * user confirm before calling this.
     */
    suspend fun clearCodes(): Boolean {
        val r = query(intArrayOf(0x04), timeoutMs = 10_000, allowClear = true)
        val ok = r.messages.any { it.data.firstOrNull() == 0x44 }
        r.messages.filter { NegativeResponse.isNegative(it.data, 0x04) }.forEach {
            log.warn("ECU ${"%X".format(it.source)} refused clear: ${NegativeResponse.describe(it.data[2])} (engine running?)")
        }
        return ok
    }

    suspend fun readFreezeFrames(): List<FreezeFrame> {
        val trig = query(intArrayOf(0x02, 0x02, 0x00))
        val frames = ArrayList<FreezeFrame>()
        for (m in trig.messages) {
            if (m.data.size < 5 || m.data[0] != 0x42 || m.data[1] != 0x02) continue
            val dtc = Dtc.decode(m.data[3], m.data[4])
            if (m.data[3] == 0 && m.data[4] == 0) continue
            val supported = supportedPids[m.source].orEmpty()
            val values = ArrayList<Pair<Pid, Double>>()
            for (pidId in Pids.freezeFrameSet) {
                if (supported.isNotEmpty() && pidId !in supported) continue
                val pid = Pids.get(pidId) ?: continue
                val r = query(intArrayOf(0x02, pidId, 0x00))
                val msg = r.from(m.source).firstOrNull { it.data.size >= 3 + pid.bytes && it.data[0] == 0x42 && it.data[1] == pidId }
                    ?: continue
                values += pid to pid.decode(msg.data.copyOfRange(3, 3 + pid.bytes))
            }
            frames += FreezeFrame(m.source, dtc, values)
        }
        return frames
    }

    suspend fun readLive(pids: List<Pid>, source: Int? = primaryEcu): List<LiveValue> {
        val out = ArrayList<LiveValue>()
        for (pid in pids) {
            val r = query(intArrayOf(0x01, pid.id))
            val msgs = if (source != null) r.from(source) else r.messages
            val msg = msgs.firstOrNull { it.data.size >= 2 + pid.bytes && it.data[0] == 0x41 && it.data[1] == pid.id } ?: continue
            out += LiveValue(pid, msg.source, pid.decode(msg.data.copyOfRange(2, 2 + pid.bytes)))
        }
        return out
    }

    /** Reads one mode 01 parameter from [source] (or any ECU). Null when it does not answer. */
    suspend fun readPid(pid: Pid, source: Int? = primaryEcu): Double? {
        val r = query(intArrayOf(0x01, pid.id), expectedResponses = answeringEcus(pid.id))
        val msgs = if (source != null) r.from(source) else r.messages
        val msg = msgs.firstOrNull { it.data.size >= 2 + pid.bytes && it.data[0] == 0x41 && it.data[1] == pid.id } ?: return null
        return pid.decode(msg.data.copyOfRange(2, 2 + pid.bytes))
    }

    /** Battery voltage measured by the adapter at the diagnostic connector (ATRV). */
    suspend fun readAdapterVoltage(): Double? =
        elm.at("RV").lines.firstOrNull()?.let { parseVoltage(it) }

    fun livePidsFor(source: Int? = primaryEcu): List<Pid> {
        val supported = source?.let { supportedPids[it] } ?: supportedPids.values.flatten().toSet()
        return Pids.all.filter { it.id in supported }
    }

    suspend fun readVin(): String? {
        val r = query(intArrayOf(0x09, 0x02), timeoutMs = 8_000)
        return decodeVin(r.messages)
    }

    companion object {
        /** Greedy batches whose single-frame reply (0x41 + per-PID echo + data) stays within 7 bytes. */
        fun singleFrameBatches(pids: List<Pid>): List<List<Pid>> {
            val batches = ArrayList<List<Pid>>()
            var current = ArrayList<Pid>()
            var bytes = 1 // the 0x41 response service id
            for (pid in pids) {
                val cost = 1 + pid.bytes
                if (current.isNotEmpty() && (bytes + cost > 7 || current.size >= 6)) {
                    batches += current
                    current = ArrayList()
                    bytes = 1
                }
                current += pid
                bytes += cost
            }
            if (current.isNotEmpty()) batches += current
            return batches
        }

        private val sparkMonitors = listOf(
            "Catalyst", "Heated catalyst", "Evaporative system", "Secondary air",
            "A/C refrigerant", "Oxygen sensor", "Oxygen sensor heater", "EGR system",
        )
        private val compressionMonitors = listOf(
            "NMHC catalyst", "NOx/SCR", "Reserved", "Boost pressure",
            "Reserved", "Exhaust gas sensor", "Particulate filter", "EGR/VVT system",
        )
        private val continuousMonitors = listOf("Misfire", "Fuel system", "Comprehensive components")

        /** Parses "12.6V" (ATRV) or "12.34" (STVR). */
        fun parseVoltage(text: String): Double? =
            Regex("^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*V?\\s*$", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toDoubleOrNull()

        /** Splits a multi-PID reply "41 0C xx xx 0D xx ..." using each PID's known length. */
        fun parseMultiPid(data: IntArray, pids: List<Pid>): Map<Int, Double> {
            val byId = pids.associateBy { it.id }
            val out = HashMap<Int, Double>()
            var i = 1
            while (i < data.size) {
                val pid = byId[data[i]] ?: break // unknown PID: lengths after it cannot be trusted
                if (i + 1 + pid.bytes > data.size) break
                out[pid.id] = pid.decode(data.copyOfRange(i + 1, i + 1 + pid.bytes))
                i += 1 + pid.bytes
            }
            return out
        }

        /** Decodes PID 01 01 bytes A..D per SAE J1979. */
        fun decodeMonitorStatus(source: Int, abcd: IntArray): MonitorStatus {
            val (a, b, c, d) = abcd.toList()
            val compression = b and 0x08 != 0
            val monitors = ArrayList<MonitorStatus.Monitor>()
            for (i in 0 until 3) {
                if (b and (1 shl i) != 0) monitors += MonitorStatus.Monitor(continuousMonitors[i], b and (0x10 shl i) == 0)
            }
            val names = if (compression) compressionMonitors else sparkMonitors
            for (i in 0 until 8) {
                if (c and (1 shl i) != 0 && names[i] != "Reserved") {
                    monitors += MonitorStatus.Monitor(names[i], d and (1 shl i) == 0)
                }
            }
            return MonitorStatus(source, a and 0x80 != 0, a and 0x7F, compression, monitors)
        }

        /**
         * VIN from mode 09 PID 02. CAN returns one reassembled message (49 02 01 + 17 chars);
         * K-line returns five messages (49 02 nn + 4 bytes), the first padded with zeros.
         */
        fun decodeVin(messages: List<EcuMessage>): String? {
            val parts = messages.filter { it.data.size > 3 && it.data[0] == 0x49 && it.data[1] == 0x02 }
            if (parts.isEmpty()) return null
            val bySource = parts.groupBy { it.source }
            for ((_, msgs) in bySource) {
                val bytes = msgs.sortedBy { it.data[2] }.flatMap { it.data.drop(3) }
                val chars = bytes.filter { it in 0x30..0x5A }.map { it.toChar() }.joinToString("")
                if (chars.length >= 17) return chars.takeLast(17)
            }
            return null
        }
    }
}
