package com.pathscan.core

/** OBD protocols as numbered by the ELM327 (ATSP / ATDPN). */
enum class ObdProtocol(val elmCode: Char, val label: String, val bus: Bus) {
    AUTO('0', "Automatic", Bus.UNKNOWN),
    J1850_PWM('1', "SAE J1850 PWM", Bus.J1850),
    J1850_VPW('2', "SAE J1850 VPW", Bus.J1850),
    ISO_9141_2('3', "ISO 9141-2 (K-line)", Bus.KLINE_9141),
    ISO_14230_SLOW('4', "ISO 14230-4 KWP2000, 5-baud init (K-line)", Bus.KLINE_14230),
    ISO_14230_FAST('5', "ISO 14230-4 KWP2000, fast init (K-line)", Bus.KLINE_14230),
    CAN_11_500('6', "ISO 15765-4 CAN 11-bit 500k", Bus.CAN_11),
    CAN_29_500('7', "ISO 15765-4 CAN 29-bit 500k", Bus.CAN_29),
    CAN_11_250('8', "ISO 15765-4 CAN 11-bit 250k", Bus.CAN_11),
    CAN_29_250('9', "ISO 15765-4 CAN 29-bit 250k", Bus.CAN_29),
    ;

    val isCan: Boolean get() = bus == Bus.CAN_11 || bus == Bus.CAN_29
    val isKLine: Boolean get() = bus == Bus.KLINE_9141 || bus == Bus.KLINE_14230

    enum class Bus { UNKNOWN, J1850, KLINE_9141, KLINE_14230, CAN_11, CAN_29 }

    companion object {
        /** Parses an ATDPN answer such as "A5" (auto-detected 5) or "6". */
        fun fromDpn(text: String): ObdProtocol? {
            val c = text.trim().uppercase().removePrefix("A").firstOrNull() ?: return null
            return entries.firstOrNull { it.elmCode == c }
        }
    }
}

/**
 * One complete message from one module, after header/checksum removal and (for CAN) ISO-TP
 * reassembly. [data] starts with the response service id.
 */
data class EcuMessage(val source: Int, val data: IntArray) {
    override fun equals(other: Any?): Boolean =
        other is EcuMessage && other.source == source && other.data.contentEquals(data)

    override fun hashCode(): Int = 31 * source + data.contentHashCode()
    override fun toString(): String = "EcuMessage(src=${"%X".format(source)}, ${Hex.bytes(data)})"
}

/** Result of turning adapter lines into messages, with anything discarded explained. */
data class ParsedFrames(val messages: List<EcuMessage>, val problems: List<String>)

/**
 * Turns header-on (ATH1), spaces-on (ATS1) adapter output into [EcuMessage]s.
 */
object FrameParser {

    fun parse(lines: List<String>, bus: ObdProtocol.Bus): ParsedFrames = when (bus) {
        ObdProtocol.Bus.CAN_11 -> parseCan(lines, idBytes = 0)
        ObdProtocol.Bus.CAN_29 -> parseCan(lines, idBytes = 4)
        ObdProtocol.Bus.KLINE_9141, ObdProtocol.Bus.KLINE_14230, ObdProtocol.Bus.J1850 -> parseSerial(lines, bus)
        ObdProtocol.Bus.UNKNOWN -> ParsedFrames(emptyList(), listOf("protocol not established"))
    }

    // ---------------------------------------------------------------- K-line / J1850

    private fun parseSerial(lines: List<String>, bus: ObdProtocol.Bus): ParsedFrames {
        val messages = ArrayList<EcuMessage>()
        val problems = ArrayList<String>()
        for (line in lines) {
            val bytes = tokensToBytes(line)
            if (bytes == null) {
                problems += "not a frame: \"$line\""
                continue
            }
            when (val r = parseSerialFrame(bytes, bus)) {
                is SerialFrame.Ok -> messages += EcuMessage(r.source, r.data)
                is SerialFrame.Bad -> problems += "${r.reason}: \"$line\""
            }
        }
        return ParsedFrames(messages, problems)
    }

    private sealed interface SerialFrame {
        class Ok(val source: Int, val data: IntArray) : SerialFrame
        class Bad(val reason: String) : SerialFrame
    }

    private fun parseSerialFrame(b: IntArray, bus: ObdProtocol.Bus): SerialFrame {
        if (bus == ObdProtocol.Bus.J1850) {
            // 3 header bytes + data + CRC (CRC-8, not validated here; the adapter checks it).
            if (b.size < 5) return SerialFrame.Bad("frame too short")
            return SerialFrame.Ok(b[2], b.copyOfRange(3, b.size - 1))
        }
        // K-line: the last byte is the additive checksum of all preceding bytes.
        if (b.size < 4) return SerialFrame.Bad("frame too short")
        val sum = b.copyOfRange(0, b.size - 1).sum() and 0xFF
        if (sum != b.last()) return SerialFrame.Bad("checksum mismatch (got ${Hex.byte(b.last())}, expected ${Hex.byte(sum)})")

        if (bus == ObdProtocol.Bus.KLINE_9141) {
            // 48 6B <src> data... cs   (ISO 9141-2 has an implicit length)
            return SerialFrame.Ok(b[2], b.copyOfRange(3, b.size - 1))
        }
        // ISO 14230: format byte, [target, source] when address mode bits set, [length byte] when
        // the format byte's length field is zero.
        val fmt = b[0]
        val hasAddresses = (fmt and 0xC0) != 0
        val lenInFmt = fmt and 0x3F
        var idx = 1
        var source = -1
        if (hasAddresses) {
            if (b.size < 5) return SerialFrame.Bad("frame too short")
            source = b[2]
            idx = 3
        }
        val length = if (lenInFmt != 0) lenInFmt else {
            if (idx >= b.size - 1) return SerialFrame.Bad("missing length byte")
            b[idx++]
        }
        val dataEnd = idx + length
        if (dataEnd != b.size - 1) return SerialFrame.Bad("length byte says $length data bytes, frame has ${b.size - 1 - idx}")
        return SerialFrame.Ok(source, b.copyOfRange(idx, dataEnd))
    }

    // ---------------------------------------------------------------- CAN (ISO 15765-2 ISO-TP)

    private class Assembly(val expected: Int, val bytes: ArrayList<Int>, var nextSeq: Int)

    private fun parseCan(lines: List<String>, idBytes: Int): ParsedFrames {
        val messages = ArrayList<EcuMessage>()
        val problems = ArrayList<String>()
        val pending = LinkedHashMap<Int, Assembly>()

        for (line in lines) {
            val tokens = line.trim().split(Regex("\\s+"))
            val id: Int
            val payloadTokens: List<String>
            if (idBytes == 0) {
                val idTok = tokens.firstOrNull()
                if (idTok == null || idTok.length != 3 || idTok.toIntOrNull(16) == null) {
                    problems += "not a CAN frame: \"$line\""
                    continue
                }
                id = idTok.toInt(16)
                payloadTokens = tokens.drop(1)
            } else {
                if (tokens.size < 5 || tokens.take(4).any { !Hex.isHexByteToken(it) }) {
                    problems += "not a CAN frame: \"$line\""
                    continue
                }
                id = tokens.take(4).fold(0) { acc, t -> (acc shl 8) or t.toInt(16) }
                payloadTokens = tokens.drop(4)
            }
            if (payloadTokens.isEmpty() || payloadTokens.any { !Hex.isHexByteToken(it) }) {
                problems += "bad CAN payload: \"$line\""
                continue
            }
            val p = IntArray(payloadTokens.size) { payloadTokens[it].toInt(16) }
            val pci = p[0] shr 4
            when (pci) {
                0x0 -> {
                    val len = p[0] and 0x0F
                    if (len == 0 || len > p.size - 1) {
                        problems += "bad single-frame length: \"$line\""
                    } else {
                        messages += EcuMessage(id, p.copyOfRange(1, 1 + len))
                    }
                }
                0x1 -> {
                    if (p.size < 2) {
                        problems += "short first frame: \"$line\""
                        continue
                    }
                    val len = ((p[0] and 0x0F) shl 8) or p[1]
                    if (pending.containsKey(id)) problems += "first frame from ${"%X".format(id)} restarted an unfinished message"
                    pending[id] = Assembly(len, ArrayList(p.drop(2)), 1)
                }
                0x2 -> {
                    val a = pending[id]
                    if (a == null) {
                        problems += "consecutive frame with no first frame: \"$line\""
                        continue
                    }
                    val seq = p[0] and 0x0F
                    if (seq != a.nextSeq) {
                        problems += "frame sequence ${seq} out of order from ${"%X".format(id)} (expected ${a.nextSeq})"
                        pending.remove(id)
                        continue
                    }
                    a.bytes.addAll(p.drop(1))
                    a.nextSeq = (a.nextSeq + 1) and 0x0F
                }
                0x3 -> Unit // flow control from another node; not data
                else -> problems += "unknown CAN frame type: \"$line\""
            }
            val a = pending[id]
            if (a != null && a.bytes.size >= a.expected) {
                messages += EcuMessage(id, a.bytes.subList(0, a.expected).toIntArray())
                pending.remove(id)
            }
        }
        for ((id, a) in pending) {
            problems += "incomplete multi-frame message from ${"%X".format(id)}: got ${a.bytes.size} of ${a.expected} bytes"
        }
        // 29-bit response ids are 18 DA F1 xx: report the module address byte as the source.
        val normalized = if (idBytes == 4) messages.map { it.copy(source = it.source and 0xFF) } else messages
        return ParsedFrames(normalized, problems)
    }

    private fun tokensToBytes(line: String): IntArray? {
        val tokens = line.trim().split(Regex("\\s+"))
        if (tokens.isEmpty() || tokens.any { !Hex.isHexByteToken(it) }) return null
        return IntArray(tokens.size) { tokens[it].toInt(16) }
    }
}

/** Negative response (0x7F) helpers shared by KWP2000 and UDS. */
object NegativeResponse {
    fun isNegative(data: IntArray, sid: Int): Boolean = data.size >= 3 && data[0] == 0x7F && data[1] == sid
    fun isPending(data: IntArray): Boolean = data.size >= 3 && data[0] == 0x7F && data[2] == 0x78

    fun describe(code: Int): String = when (code) {
        0x10 -> "general reject"
        0x11 -> "service not supported"
        0x12 -> "sub-function not supported"
        0x13 -> "incorrect message length"
        0x21 -> "busy, repeat request"
        0x22 -> "conditions not correct"
        0x31 -> "request out of range"
        0x33 -> "security access denied"
        0x78 -> "response pending"
        0x7E -> "sub-function not supported in active session"
        0x7F -> "service not supported in active session"
        else -> "code ${Hex.byte(code)}"
    }
}

/**
 * The CAN controller's error state, from the adapter's ATCS command. The transmit and receive
 * error counters (TEC/REC) rise when the controller sees bus errors; a healthy, quiet bus reads
 * low. Past 255 transmit errors the controller drops to bus-off, which the adapter reports as OFF.
 */
data class CanStatus(val tec: Int?, val rec: Int?, val busOff: Boolean, val raw: String) {
    /** A rough health read: OK (quiet), NOISY (errors accumulating) or BUS_OFF. */
    val health: Health
        get() = when {
            busOff -> Health.BUS_OFF
            (tec ?: 0) >= 96 || (rec ?: 0) >= 96 -> Health.NOISY // CAN "error passive" threshold is 128
            (tec ?: 0) > 0 || (rec ?: 0) > 0 -> Health.MINOR
            else -> Health.OK
        }

    enum class Health { OK, MINOR, NOISY, BUS_OFF }

    companion object {
        /** Parses an ATCS answer such as "T:00 R:00" or "T:OFF R:1A". */
        fun parse(text: String): CanStatus {
            val t = Regex("T:\\s*(\\w+)", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
            val r = Regex("R:\\s*(\\w+)", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
            val busOff = text.contains("OFF", ignoreCase = true)
            return CanStatus(
                tec = t?.takeIf { !it.equals("OFF", true) }?.toIntOrNull(16),
                rec = r?.takeIf { !it.equals("OFF", true) }?.toIntOrNull(16),
                busOff = busOff,
                raw = text.trim(),
            )
        }
    }
}
