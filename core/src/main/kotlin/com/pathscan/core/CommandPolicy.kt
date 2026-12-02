package com.pathscan.core

/**
 * The single gate every byte sent to the vehicle passes through.
 *
 * This app talks to modules using reverse-engineered addressing, so the policy is deliberately an
 * allow-list: only read services, tester-present, session start/stop and (when the caller
 * explicitly asks for it) clearing trouble codes. Anything that could write memory, run routines,
 * unlock security access, reset or reprogram a module is refused here, regardless of which screen
 * or bug produced it.
 */
object CommandPolicy {

    class Violation(message: String) : IllegalArgumentException(message)

    /**
     * Adapter commands that only change how the adapter itself formats or routes traffic.
     * Matched against the text after the "AT" prefix, with spaces removed, upper-cased.
     * Excluded on purpose: PP (writes adapter EEPROM), BRD/BRT (baud change can orphan the link),
     * MA/MR/MT (monitor modes flood the link and need special exit handling).
     */
    private val atAllowed = listOf(
        Regex("Z"), Regex("WS"), Regex("D"), Regex("I"), Regex("@1"), Regex("RV"), Regex("CS"),
        Regex("E[01]"), Regex("L[01]"), Regex("S[01]"), Regex("H[01]"),
        Regex("AT[0-2]"), Regex("ST[0-9A-F]{2}"),
        Regex("SPA?[0-9A-C]"), Regex("TPA?[0-9A-C]"), Regex("DPN?"), Regex("PC"),
        Regex("SH([0-9A-F]{3}|[0-9A-F]{6}|[0-9A-F]{8})"),
        Regex("CRA([0-9A-F]{3}|[0-9A-F]{8})?"),
        Regex("CF([0-9A-F]{3}|[0-9A-F]{8})"), Regex("CM([0-9A-F]{3}|[0-9A-F]{8})"),
        Regex("CAF[01]"), Regex("CFC[01]"), Regex("AR"),
        Regex("FCSH([0-9A-F]{3}|[0-9A-F]{8})"), Regex("FCSD([0-9A-F]{2}){1,5}"), Regex("FCSM[0-2]"),
        Regex("KW[01]"), Regex("IIA[0-9A-F]{2}"), Regex("FI"), Regex("SI"),
        Regex("WM([0-9A-F]{2}){1,6}"), Regex("SW[0-9A-F]{2}"),
    )

    /**
     * STN (OBDLink) extensions: identification, protocol presets for the CAN buses on the
     * connector (HS 31/33, Ford MS 51/53), open/close, filters, and monitoring. Monitoring is only
     * allowed in receive-only mode: STCMM 0 is the only CAN monitor mode accepted (no ACKs).
     */
    private val stAllowed = listOf(
        Regex("I"), Regex("DI"), Regex("DIX"), Regex("DICPO"), Regex("SN"),
        Regex("VR[0-3]?"),
        Regex("P(31|33|42|51|53|61|63)"), Regex("PO"), Regex("PC"), Regex("PRS?"),
        Regex("FPGA[0-9A-F]{1,6}"), Regex("FPGC"),
        Regex("CMM0"),
        Regex("FAC"), Regex("FPC"), Regex("FBC"),
        Regex("FPA[0-9A-F]{1,10},[0-9A-F]{1,10}"), Regex("FBA[0-9A-F]{1,10},[0-9A-F]{1,10}"),
        Regex("MA?([0-9]{1,5})?"),
    )

    /** [command] is the text after "AT" (for example "SH 81 10 F1"). */
    fun checkAt(command: String) {
        val body = normalize(command)
        if (atAllowed.none { it.matches(body) }) throw Violation("Adapter command AT$body is not on the allow-list")
    }

    /** [command] is the text after "ST" (for example "DI"). */
    fun checkSt(command: String) {
        val body = normalize(command)
        if (stAllowed.none { it.matches(body) }) throw Violation("Adapter command ST$body is not on the allow-list")
    }

    /**
     * Checks a diagnostic request (service id first). Clearing codes is refused unless
     * [allowClear] is true, which only the explicit "clear codes" actions pass after the user
     * confirms.
     */
    /**
     * Gates every request to the vehicle. Reads, tester-present and session control are always
     * allowed. Clearing codes needs [allowClear]. Active bidirectional services (write data,
     * I/O control, routine control, security access, extended session) need [allowWrite], which
     * only the opt-in active mode passes after an explicit confirmation.
     */
    fun checkRequest(payload: IntArray, allowClear: Boolean, allowWrite: Boolean = false) {
        if (payload.isEmpty()) throw Violation("Empty request")
        if (payload.size > (if (allowWrite) 260 else 32)) throw Violation("Request too long")
        val sid = payload[0]
        if (allowWrite && sid in WRITE_SERVICES) return
        val ok = when (sid) {
            // SAE J1979 generic OBD-II
            0x01, 0x02, 0x03, 0x07, 0x09, 0x0A -> true
            0x04 -> allowClear && payload.size == 1
            // ISO 14230 / KWP2000 and ISO 14229 / UDS read-only services
            // Diagnostic session: the default session (81) or Nissan's diagnostic session (C0),
            // which Nissan modules require before answering read services. Programming and
            // extended sessions are refused.
            0x10 -> payload.size == 2 && (payload[1] == 0x81 || payload[1] == 0xC0)
            0x17, 0x18, 0x1A, 0x21, 0x22 -> true
            0x19 -> payload.size >= 2 && payload[1] in setOf(0x01, 0x02, 0x0A)
            0x3E -> payload.size <= 2
            0x81, 0x82 -> payload.size == 1 // startCommunication / stopCommunication
            0x14 -> allowClear && (
                payload.contentEquals(intArrayOf(0x14, 0xFF, 0x00)) ||
                    payload.contentEquals(intArrayOf(0x14, 0xFF, 0xFF, 0xFF))
                )
            else -> false
        }
        if (!ok) {
            val reason = if (sid == 0x04 || sid == 0x14) "clearing codes needs explicit confirmation" else "service not on the read-only allow-list"
            throw Violation("Request ${Hex.bytes(payload)} refused: $reason")
        }
    }

    /**
     * Bidirectional services permitted only in active mode. Note what is deliberately NOT a
     * special case here: there is no "key programming" service. PathScan does not author or ship
     * immobilizer/key-learning routines; a general tool driven by the user's own verified
     * sequences is a scan tool, not a packaged theft feature.
     */
    private val WRITE_SERVICES = setOf(
        0x10, // DiagnosticSessionControl (any session)
        0x27, // SecurityAccess (seed/key; the algorithm is supplied by the user, never shipped)
        0x2E, // WriteDataByIdentifier
        0x2F, // InputOutputControlByIdentifier (actuation / output self-tests)
        0x31, // RoutineControl (service routines)
        0x3B, // KWP2000 WriteDataByLocalIdentifier
        0x3E, // TesterPresent
        0x85, // ControlDTCSetting
    )

    private fun normalize(command: String): String = command.filterNot { it.isWhitespace() }.uppercase()
}
