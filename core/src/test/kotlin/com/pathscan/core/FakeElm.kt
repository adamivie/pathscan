package com.pathscan.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

/**
 * A simulated ELM327/STN adapter plugged into a simulated vehicle, speaking the real text
 * protocol: commands terminated by CR, answers terminated by the '>' prompt, headers shown,
 * spaces on, K-line checksums and CAN PCI bytes included exactly as an adapter prints them.
 */
class FakeElm(private val vehicle: Vehicle) : Transport {

    /** What the vehicle side looks like. */
    interface Vehicle {
        /** Protocol the adapter will "detect" on auto search. */
        val protocol: Char

        /** Generic (functional) OBD-II answer data per request, each entry one ECU message. */
        fun functional(request: IntArray): List<Pair<Int, IntArray>>

        /** K-line physical-address modules: answer data for a request, or null if absent. */
        fun klineModule(address: Int, request: IntArray): List<IntArray>?

        fun klineModulePresent(address: Int): Boolean

        /** CAN modules on pins 6/14 (request id -> response id), empty if no CAN bus. */
        val canModules: Map<Int, Int>

        fun canModule(requestId: Int, request: IntArray): List<IntArray>

        /** What a K-line wake-up (fast or 5-baud init) aimed at [address] does. */
        fun klineInit(address: Int): KLineInit = if (klineModulePresent(address)) KLineInit.OK else KLineInit.ERROR

        /** True while something keeps the K-line busy (every init/request gets BUS BUSY). */
        val klineBusy: Boolean get() = false
    }

    enum class KLineInit { OK, ERROR, HANG, BUSY }

    val commands = CopyOnWriteArrayList<String>()
    val rawWrites = CopyOnWriteArrayList<String>()

    /** When a command equals this, the adapter goes silent until interrupted (simulates a hang). */
    @Volatile var hangOn: String? = null

    /** The line ATCS returns (CAN error counters). */
    @Volatile var canStatusLine: String = "T:00 R:00"

    private val out = LinkedBlockingQueue<ByteArray>()
    private val lineBuffer = StringBuilder()
    @Volatile private var busy = false
    @Volatile private var closed = false

    private var echo = true
    private var protocol = '0'
    private var detected: Char? = null
    private var header: IntArray? = null
    private var canHeader: Int? = null
    private var kwpSessionWith: Int? = null

    private val poison = ByteArray(0)

    /** Sentinel: the adapter went silent (busy) instead of answering. */
    private val HANG: List<String> = ArrayList()

    override fun write(bytes: ByteArray) {
        val s = String(bytes, Charsets.US_ASCII)
        rawWrites += s
        for (c in s) {
            if (busy) {
                // Any character interrupts a busy adapter.
                busy = false
                emit("STOPPED\r\r>")
                continue
            }
            if (c == '\r') {
                val cmd = lineBuffer.toString()
                lineBuffer.clear()
                handle(cmd)
            } else {
                lineBuffer.append(c)
            }
        }
    }

    override fun read(buffer: ByteArray): Int {
        val chunk = out.take()
        if (chunk === poison) return -1
        System.arraycopy(chunk, 0, buffer, 0, chunk.size)
        return chunk.size
    }

    override fun close() {
        closed = true
        out.put(poison)
    }

    private fun emit(text: String) {
        out.put(text.toByteArray(Charsets.ISO_8859_1))
    }

    private fun answer(cmd: String, lines: List<String>) {
        val sb = StringBuilder()
        if (echo) sb.append(cmd).append('\r')
        for (l in lines) sb.append(l).append('\r')
        sb.append("\r>")
        emit(sb.toString())
    }

    private fun handle(raw: String) {
        val cmd = raw.trim().uppercase()
        commands += cmd
        if (cmd.isEmpty()) {
            // Real adapters repeat the previous command here. Tests assert this never happens.
            answer(raw, listOf("?"))
            return
        }
        if (cmd == hangOn) {
            busy = true
            return
        }
        if (cmd == "STM" || cmd == "STMA") {
            // Stream frames with no prompt; any character stops it ("STOPPED" + prompt).
            busy = true
            emit(monitorFrames.joinToString("\r", postfix = "\r"))
            return
        }
        when {
            cmd.startsWith("AT") -> {
                val lines = handleAt(cmd.removePrefix("AT").replace(" ", ""))
                if (lines !== HANG) answer(raw, lines)
            }
            cmd.startsWith("ST") -> answer(raw, handleSt(cmd.removePrefix("ST")))
            cmd.all { it in "0123456789ABCDEF" } -> {
                // An odd trailing digit is the ELM327 response-count hint.
                val bytes = if (cmd.length % 2 == 1) cmd.dropLast(1) else cmd
                answer(raw, handleRequest(Hex.parse(bytes)))
            }
            else -> answer(raw, listOf("?"))
        }
    }

    /** Frames the simulated bus carries while the adapter monitors. */
    var monitorFrames: List<String> = listOf("3B3 41 00 7F 05", "123 01 02 03", "3B3 41 00 80 05")

    private fun handleSt(cmd: String): List<String> {
        val c = cmd.replace(" ", "")
        return when {
            c == "DI" -> listOf("OBDLink MX+ r2.3")
            c == "I" -> listOf("STN2255 v5.10.3")
            c.matches(Regex("P(31|33|51|53)")) -> {
                protocol = if (c == "P33" || c == "P31") '6' else 'M'
                listOf("OK")
            }
            c == "CMM0" || c == "FAC" || c.startsWith("FPA") || c == "PC" -> listOf("OK")
            else -> listOf("?")
        }
    }

    private fun handleAt(cmd: String): List<String> {
        when {
            cmd == "Z" -> {
                echo = true; protocol = '0'; detected = null; header = null; canHeader = null; kwpSessionWith = null
                return listOf("", "ELM327 v1.4b")
            }
            cmd == "D" -> {
                echo = true; header = null; canHeader = null; kwpSessionWith = null
                return listOf("OK")
            }
            cmd == "E0" -> { echo = false; return listOf("OK") }
            cmd == "E1" -> { echo = true; return listOf("OK") }
            cmd == "RV" -> return listOf("12.6V")
            cmd == "CS" -> return listOf(canStatusLine)
            cmd == "I" -> return listOf("ELM327 v1.4b")
            cmd == "DPN" -> return listOf(if (protocol == '0') "A${detected ?: '0'}" else "$protocol")
            cmd.startsWith("SP") -> {
                protocol = cmd.removePrefix("SP").removePrefix("A").first()
                kwpSessionWith = null
                return listOf("OK")
            }
            cmd == "PC" -> { kwpSessionWith = null; return listOf("OK") }
            cmd.startsWith("SH") -> {
                val h = cmd.removePrefix("SH")
                if (h.length == 3) canHeader = h.toInt(16) else header = Hex.parse(h)
                return listOf("OK")
            }
            cmd == "FI" || cmd == "SI" -> {
                if (cmd == "FI" && protocol != '5') return listOf("?")
                if (cmd == "SI" && protocol != '4' && protocol != '3') return listOf("?")
                if (vehicle.klineBusy) return listOf("BUS INIT: BUS BUSY")
                val target = header?.getOrNull(1) ?: return listOf("BUS INIT: ...ERROR")
                return when (vehicle.klineInit(target)) {
                    KLineInit.OK -> {
                        kwpSessionWith = target
                        listOf("BUS INIT: OK")
                    }
                    KLineInit.ERROR -> listOf("BUS INIT: ...ERROR")
                    KLineInit.BUSY -> listOf("BUS INIT: BUS BUSY")
                    KLineInit.HANG -> {
                        busy = true
                        HANG
                    }
                }
            }
            else -> return listOf("OK")
        }
    }

    private fun handleRequest(req: IntArray): List<String> {
        if (req.size > 2 && req[0] == 0x01 && (header == null && canHeader == null)) {
            // Multi-PID mode 01: combine the single answers per ECU, as real ECUs do.
            val parts = req.drop(1).flatMap { pid -> vehicle.functional(intArrayOf(0x01, pid)) }
            if (parts.isEmpty()) return handleSingle(intArrayOf(0x01, 0xFF))
            val bySource = parts.groupBy({ it.first }, { it.second.drop(1) })
            return handleSingleAnswers(bySource.map { (src, chunks) -> src to (intArrayOf(0x41) + chunks.flatten().toIntArray()) })
        }
        return handleSingle(req)
    }

    private fun handleSingleAnswers(answers: List<Pair<Int, IntArray>>): List<String> {
        val p = if (protocol == '0') vehicle.protocol else protocol
        return when (p) {
            '6' -> answers.flatMap { (id, data) -> isoTpFrames(id, data) }
            else -> answers.map { (src, data) -> if (p == '3') iso9141Frame(src, data) else kwpFrame(src, data) }
        }
    }

    private fun handleSingle(req: IntArray): List<String> {
        val p = if (protocol == '0') vehicle.protocol else protocol
        if (protocol == '0') detected = vehicle.protocol
        return when (p) {
            '6' -> canRequest(req)
            '3', '4', '5' -> klineRequest(req, p)
            else -> listOf("NO DATA")
        }
    }

    // --------------------------------------------------------------------- K-line

    private fun klineRequest(req: IntArray, p: Char): List<String> {
        if (vehicle.protocol == '6') return listOf("BUS INIT: ...ERROR")
        if (vehicle.klineBusy) return listOf("BUS INIT: .BUS BUSY")
        val physical = header?.takeIf { it[1] != 0x33 && it[1] != 0x6A }
        if (physical != null) {
            val target = physical[1]
            if (kwpSessionWith != target) return listOf("NO DATA")
            val answers = vehicle.klineModule(target, req) ?: return listOf("NO DATA")
            if (answers.isEmpty()) return listOf("NO DATA")
            return answers.map { kwpFrame(target, it) }
        }
        val answers = vehicle.functional(req)
        if (answers.isEmpty()) return listOf("NO DATA")
        return answers.map { (src, data) -> if (p == '3') iso9141Frame(src, data) else kwpFrame(src, data) }
    }

    private fun kwpFrame(src: Int, data: IntArray): String {
        val bytes = intArrayOf(0x80 or data.size, 0xF1, src) + data
        return Hex.bytes(bytes + (bytes.sum() and 0xFF))
    }

    private fun iso9141Frame(src: Int, data: IntArray): String {
        val bytes = intArrayOf(0x48, 0x6B, src) + data
        return Hex.bytes(bytes + (bytes.sum() and 0xFF))
    }

    // --------------------------------------------------------------------- CAN

    private fun canRequest(req: IntArray): List<String> {
        if (vehicle.protocol != '6' && vehicle.canModules.isEmpty()) return listOf("CAN ERROR")
        val h = canHeader
        val answers: List<Pair<Int, IntArray>> = if (h == null || h == 0x7DF) {
            if (vehicle.protocol != '6') return listOf("NO DATA")
            vehicle.functional(req)
        } else {
            val resp = vehicle.canModules[h] ?: return listOf("NO DATA")
            vehicle.canModule(h, req).map { resp to it }
        }
        if (answers.isEmpty()) return listOf("NO DATA")
        return answers.flatMap { (id, data) -> isoTpFrames(id, data) }
    }

    private fun isoTpFrames(id: Int, data: IntArray): List<String> {
        val idText = "%03X".format(id)
        if (data.size <= 7) {
            val payload = intArrayOf(data.size) + data + IntArray(7 - data.size)
            return listOf("$idText ${Hex.bytes(payload)}")
        }
        val frames = ArrayList<String>()
        frames += "$idText ${Hex.bytes(intArrayOf(0x10 or (data.size shr 8), data.size and 0xFF) + data.copyOfRange(0, 6))}"
        var i = 6
        var seq = 1
        while (i < data.size) {
            val chunk = data.copyOfRange(i, minOf(i + 7, data.size))
            frames += "$idText ${Hex.bytes(intArrayOf(0x20 or seq) + chunk + IntArray(7 - chunk.size))}"
            i += 7
            seq = (seq + 1) and 0x0F
        }
        return frames
    }
}

/** A 2005 Nissan-like K-line vehicle: KWP2000 fast init ECM at 0x10, a module at 0x28. */
class KLineNissan(
    private val vin: String = "5N1AR18W05C712345",
    var storedCodes: MutableList<IntArray> = mutableListOf(intArrayOf(0x03, 0x35), intArrayOf(0x01, 0x71)),
    var moduleCodes: MutableList<IntArray> = mutableListOf(intArrayOf(0x51, 0x01, 0xE0)),
) : FakeElm.Vehicle {
    override val protocol = '5'
    override val canModules: Map<Int, Int> = emptyMap()

    override fun functional(request: IntArray): List<Pair<Int, IntArray>> {
        val ecm = 0x10
        val r = request.toList()
        return when (r) {
            listOf(0x01, 0x00) -> listOf(ecm to intArrayOf(0x41, 0x00, 0xBE, 0x1F, 0xB8, 0x11))
            listOf(0x01, 0x20) -> listOf(ecm to intArrayOf(0x41, 0x20, 0x80, 0x00, 0x00, 0x00))
            listOf(0x01, 0x01) -> listOf(ecm to intArrayOf(0x41, 0x01, 0x80 or storedCodes.size, 0x07, 0x65, 0x04))
            listOf(0x01, 0x0C) -> listOf(ecm to intArrayOf(0x41, 0x0C, 0x0B, 0xB8))
            listOf(0x01, 0x05) -> listOf(ecm to intArrayOf(0x41, 0x05, 0x7B))
            listOf(0x03) -> codeFrames(0x43, storedCodes).map { ecm to it }
            listOf(0x07) -> listOf(ecm to intArrayOf(0x47, 0, 0, 0, 0, 0, 0))
            listOf(0x04) -> { storedCodes.clear(); listOf(ecm to intArrayOf(0x44)) }
            listOf(0x02, 0x02, 0x00) -> listOf(ecm to intArrayOf(0x42, 0x02, 0x00) + (storedCodes.firstOrNull() ?: intArrayOf(0, 0)))
            listOf(0x02, 0x0C, 0x00) -> listOf(ecm to intArrayOf(0x42, 0x0C, 0x00, 0x0B, 0xB8))
            listOf(0x02, 0x05, 0x00) -> listOf(ecm to intArrayOf(0x42, 0x05, 0x00, 0x7B))
            listOf(0x09, 0x02) -> {
                val bytes = IntArray(3) + vin.map { it.code }.toIntArray()
                (0 until 5).map { n -> ecm to (intArrayOf(0x49, 0x02, n + 1) + bytes.copyOfRange(n * 4, n * 4 + 4)) }
            }
            else -> emptyList()
        }
    }

    private fun codeFrames(sid: Int, codes: List<IntArray>): List<IntArray> {
        if (codes.isEmpty()) return listOf(intArrayOf(sid, 0, 0, 0, 0, 0, 0))
        return codes.chunked(3).map { chunk ->
            val flat = chunk.flatMap { it.toList() } + List(6 - chunk.size * 2) { 0 }
            intArrayOf(sid) + flat.toIntArray()
        }
    }

    override fun klineModulePresent(address: Int) = address == 0x10 || address == 0x28

    override fun klineModule(address: Int, request: IntArray): List<IntArray>? {
        val r = request.toList()
        return when {
            r == listOf(0x82) -> listOf(intArrayOf(0xC2))
            r == listOf(0x1A, 0x81) && address == 0x28 ->
                listOf(intArrayOf(0x5A, 0x81) + "47660-ZP50A".map { it.code }.toIntArray())
            r == listOf(0x1A, 0x81) -> listOf(intArrayOf(0x7F, 0x1A, 0x12))
            r == listOf(0x18, 0x02, 0xFF, 0x00) && address == 0x28 ->
                listOf(intArrayOf(0x58, moduleCodes.size) + moduleCodes.flatMap { it.toList() }.toIntArray())
            r == listOf(0x18, 0x02, 0xFF, 0x00) -> listOf(intArrayOf(0x58, 0x00))
            r == listOf(0x14, 0xFF, 0x00) -> { if (address == 0x28) moduleCodes.clear(); listOf(intArrayOf(0x54, 0xFF, 0x00)) }
            else -> listOf(intArrayOf(0x7F, request[0], 0x11))
        }
    }

    override fun canModule(requestId: Int, request: IntArray): List<IntArray> = emptyList()
}

/** A CAN vehicle: ECM 7E0/7E8 and a Nissan-style module 743/763 that only speaks UDS. */
class CanVehicle(private val vin: String = "1N6AD0EV9AC123456") : FakeElm.Vehicle {
    override val protocol = '6'
    override val canModules: Map<Int, Int> = mapOf(0x7E0 to 0x7E8, 0x743 to 0x763)

    /** A writable as-built-style config block on module 743. */
    val configBlock = intArrayOf(0x00, 0x00, 0x00, 0x05, 0x00, 0x12, 0x34)

    override fun functional(request: IntArray): List<Pair<Int, IntArray>> {
        val r = request.toList()
        return when (r) {
            listOf(0x01, 0x00) -> listOf(0x7E8 to intArrayOf(0x41, 0x00, 0xBE, 0x1F, 0xB8, 0x10))
            listOf(0x01, 0x01) -> listOf(0x7E8 to intArrayOf(0x41, 0x01, 0x81, 0x07, 0x65, 0x00))
            listOf(0x01, 0x0C) -> listOf(0x7E8 to intArrayOf(0x41, 0x0C, 0x0B, 0xB8))
            listOf(0x01, 0x0D) -> listOf(0x7E8 to intArrayOf(0x41, 0x0D, 0x32))
            listOf(0x01, 0x05) -> listOf(0x7E8 to intArrayOf(0x41, 0x05, 0x7B))
            listOf(0x03) -> listOf(0x7E8 to intArrayOf(0x43, 0x01, 0x00, 0x11))
            listOf(0x07) -> listOf(0x7E8 to intArrayOf(0x47, 0x00))
            listOf(0x0A) -> listOf(0x7E8 to intArrayOf(0x4A, 0x01, 0x00, 0x11))
            listOf(0x09, 0x02) -> listOf(0x7E8 to (intArrayOf(0x49, 0x02, 0x01) + vin.map { it.code }.toIntArray()))
            else -> emptyList()
        }
    }

    override fun klineModulePresent(address: Int) = false
    override fun klineModule(address: Int, request: IntArray): List<IntArray>? = null

    override fun canModule(requestId: Int, request: IntArray): List<IntArray> {
        val r = request.toList()
        return when {
            r == listOf(0x3E, 0x01) && requestId == 0x7E0 -> listOf(intArrayOf(0x7E, 0x01))
            r == listOf(0x3E, 0x01) -> listOf(intArrayOf(0x7F, 0x3E, 0x12))
            r == listOf(0x1A, 0x81) -> listOf(intArrayOf(0x7F, 0x1A, 0x11))
            r[0] == 0x18 && requestId == 0x743 -> listOf(intArrayOf(0x7F, 0x18, 0x11))
            r == listOf(0x18, 0x02, 0xFF, 0x00) -> listOf(intArrayOf(0x58, 0x00))
            r == listOf(0x19, 0x02, 0xFF) -> listOf(intArrayOf(0x59, 0x02, 0xFF, 0xC1, 0x55, 0x00, 0x09))
            r == listOf(0x22, 0xF1, 0x87) -> listOf(intArrayOf(0x62, 0xF1, 0x87) + "DG9T-14D003-AB".map { it.code }.toIntArray())
            r == listOf(0x22, 0xF1, 0x88) -> listOf(intArrayOf(0x62, 0xF1, 0x88) + "DG9T-14D003-AB".map { it.code }.toIntArray())
            r == listOf(0x22, 0xF1, 0x99) -> listOf(intArrayOf(0x62, 0xF1, 0x99, 0x20, 0x13, 0x04, 0x20))
            r == listOf(0x22, 0xF1, 0x97) -> listOf(intArrayOf(0x62, 0xF1, 0x97) + "RCM".map { it.code }.toIntArray())
            r == listOf(0x22, 0xDE, 0x00) -> listOf(intArrayOf(0x62, 0xDE, 0x00) + configBlock)
            r.size > 3 && r[0] == 0x2E && r[1] == 0xDE && r[2] == 0x00 -> {
                for (i in 3 until r.size) configBlock[i - 3] = r[i]
                listOf(intArrayOf(0x6E, 0xDE, 0x00))
            }
            r[0] == 0x22 -> listOf(intArrayOf(0x7F, 0x22, 0x31)) // other DIDs: out of range
            r == listOf(0x14, 0xFF, 0xFF, 0xFF) -> listOf(intArrayOf(0x54))
            else -> listOf(intArrayOf(0x7F, request[0], 0x11))
        }
    }
}

/**
 * Reproduces the 2005 Pathfinder seen in the first real log: generic OBD-II on ISO 9141-2, a
 * K-line address 0x10 that accepts a KWP fast init but never answers, an init at 0x18 that hangs
 * and leaves the K-line busy until the ignition is cycled, and two CAN modules (743/763 and
 * 74D/76D) that refuse everything with NRC 0x80 until Nissan's session 10 C0 is opened.
 */
class Pathfinder2005 : FakeElm.Vehicle {
    override val protocol = '3'
    override val canModules: Map<Int, Int> = mapOf(0x743 to 0x763, 0x74D to 0x76D)

    @Volatile var busyAfterHang = false
    override val klineBusy: Boolean get() = busyAfterHang
    private val sessionOpen = HashSet<Int>()
    val moduleCodes = mutableMapOf(0x743 to mutableListOf(intArrayOf(0x91, 0x02, 0x08)), 0x74D to mutableListOf<IntArray>())

    override fun functional(request: IntArray): List<Pair<Int, IntArray>> {
        val ecm = 0x10
        return when (request.toList()) {
            listOf(0x01, 0x00) -> listOf(ecm to intArrayOf(0x41, 0x00, 0xBF, 0x9F, 0xB9, 0x91))
            listOf(0x01, 0x20) -> listOf(ecm to intArrayOf(0x41, 0x20, 0x80, 0x00, 0x00, 0x00))
            listOf(0x01, 0x01) -> listOf(ecm to intArrayOf(0x41, 0x01, 0x81, 0x07, 0x65, 0x05))
            listOf(0x03) -> listOf(ecm to intArrayOf(0x43, 0x12, 0x83, 0, 0, 0, 0))
            listOf(0x07) -> listOf(ecm to intArrayOf(0x47, 0x04, 0x20, 0x12, 0x83, 0, 0))
            else -> emptyList()
        }
    }

    override fun klineModulePresent(address: Int) = address == 0x10

    override fun klineInit(address: Int): FakeElm.KLineInit = when (address) {
        0x10 -> FakeElm.KLineInit.OK
        0x18 -> {
            busyAfterHang = true
            FakeElm.KLineInit.HANG
        }
        else -> FakeElm.KLineInit.ERROR
    }

    /** 0x10 accepts the wake-up but stays silent to every request. */
    override fun klineModule(address: Int, request: IntArray): List<IntArray> = emptyList()

    override fun canModule(requestId: Int, request: IntArray): List<IntArray> {
        val r = request.toList()
        if (r == listOf(0x10, 0xC0)) {
            sessionOpen += requestId
            return listOf(intArrayOf(0x50, 0xC0))
        }
        if (r == listOf(0x10, 0x81)) {
            sessionOpen -= requestId
            return listOf(intArrayOf(0x50, 0x81))
        }
        if (requestId !in sessionOpen) {
            // 74D ignores tester-present entirely outside the session; 743 refuses it.
            if (requestId == 0x74D && r[0] == 0x3E) return emptyList()
            return listOf(intArrayOf(0x7F, request[0], 0x80))
        }
        val codes = moduleCodes.getValue(requestId)
        return when {
            r == listOf(0x18, 0x02, 0xFF, 0x00) -> listOf(intArrayOf(0x58, codes.size) + codes.flatMap { it.toList() }.toIntArray())
            r == listOf(0x14, 0xFF, 0x00) -> { codes.clear(); listOf(intArrayOf(0x54, 0xFF, 0x00)) }
            else -> listOf(intArrayOf(0x7F, request[0], 0x11))
        }
    }
}
