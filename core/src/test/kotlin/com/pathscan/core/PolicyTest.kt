package com.pathscan.core

import kotlin.test.Test
import kotlin.test.assertFailsWith

class PolicyTest {

    private fun refuses(vararg bytes: Int, allowClear: Boolean = false) {
        assertFailsWith<CommandPolicy.Violation> { CommandPolicy.checkRequest(bytes, allowClear) }
    }

    private fun allows(vararg bytes: Int, allowClear: Boolean = false) {
        CommandPolicy.checkRequest(bytes, allowClear)
    }

    @Test
    fun `read services are allowed`() {
        allows(0x01, 0x00)
        allows(0x03)
        allows(0x09, 0x02)
        allows(0x18, 0x02, 0xFF, 0x00)
        allows(0x19, 0x02, 0xFF)
        allows(0x1A, 0x81)
        allows(0x21, 0x01)
        allows(0x3E, 0x01)
        allows(0x81)
        allows(0x82)
        allows(0x10, 0x81)
        allows(0x10, 0xC0) // Nissan diagnostic session
    }

    @Test
    fun `clearing requires explicit permission`() {
        refuses(0x04)
        allows(0x04, allowClear = true)
        refuses(0x14, 0xFF, 0x00)
        allows(0x14, 0xFF, 0x00, allowClear = true)
        allows(0x14, 0xFF, 0xFF, 0xFF, allowClear = true)
        refuses(0x14, 0x01, 0x23, allowClear = true)
    }

    @Test
    fun `active mode permits bidirectional services, default mode refuses them`() {
        // Refused without allowWrite...
        refuses(0x2E, 0xF1, 0x90, 0x00)
        refuses(0x2F, 0x01, 0x03)
        refuses(0x31, 0x01, 0x02, 0x03)
        refuses(0x27, 0x01)
        // ...allowed with it.
        CommandPolicy.checkRequest(intArrayOf(0x2E, 0xDE, 0x00, 0x01), allowClear = false, allowWrite = true)
        CommandPolicy.checkRequest(intArrayOf(0x2F, 0x01, 0x03, 0x01), allowClear = false, allowWrite = true)
        CommandPolicy.checkRequest(intArrayOf(0x31, 0x01, 0x02, 0x03), allowClear = false, allowWrite = true)
        CommandPolicy.checkRequest(intArrayOf(0x27, 0x01), allowClear = false, allowWrite = true)
        CommandPolicy.checkRequest(intArrayOf(0x10, 0x03), allowClear = false, allowWrite = true)
    }

    @Test
    fun `writes, routines, security, resets and programming are refused`() {
        refuses(0x27, 0x01) // security access
        refuses(0x2E, 0xF1, 0x90, 0x00) // write data by identifier
        refuses(0x3B, 0x01, 0x00) // KWP write data by local id
        refuses(0x2F, 0x01, 0x03) // IO control
        refuses(0x30, 0x01) // KWP IO control
        refuses(0x31, 0x01, 0x02, 0x03) // routine control
        refuses(0x34, 0x00) // request download
        refuses(0x11, 0x01) // ECU reset
        refuses(0x10, 0x85) // programming session
        refuses(0x10, 0x03) // extended session
        refuses(0x28, 0x00) // communication control
        refuses(0x85, 0x02) // control DTC setting
        refuses(0x19, 0x04, 0x00) // only selected 19 sub-functions
        refuses(0x08, 0x01) // mode 08 on-board test control
    }

    @Test
    fun `adapter commands are allow-listed`() {
        CommandPolicy.checkAt("SH 81 28 F1")
        CommandPolicy.checkAt("SH 7E0")
        CommandPolicy.checkAt("WM 81 28 F1 3E")
        CommandPolicy.checkAt("CRA")
        CommandPolicy.checkAt("SP5")
        assertFailsWith<CommandPolicy.Violation> { CommandPolicy.checkAt("PP 0C SV 23") }
        assertFailsWith<CommandPolicy.Violation> { CommandPolicy.checkAt("BRD 23") }
        assertFailsWith<CommandPolicy.Violation> { CommandPolicy.checkAt("MA") }
        assertFailsWith<CommandPolicy.Violation> { CommandPolicy.checkSt("PBR 115200") }
        CommandPolicy.checkSt("P53")
        CommandPolicy.checkSt("CMM 0")
        CommandPolicy.checkSt("FPA 0000, 0000")
        CommandPolicy.checkSt("M")
        CommandPolicy.checkSt("P63")
        CommandPolicy.checkSt("P42")
        CommandPolicy.checkSt("FPGA FECA")
        CommandPolicy.checkSt("VR2")
        CommandPolicy.checkSt("DIX")
        // Monitoring must stay receive-only: acknowledging modes are refused.
        assertFailsWith<CommandPolicy.Violation> { CommandPolicy.checkSt("CMM 1") }
        assertFailsWith<CommandPolicy.Violation> { CommandPolicy.checkSt("CMM 2") }
        // Only the CAN presets on the connector, nothing else.
        assertFailsWith<CommandPolicy.Violation> { CommandPolicy.checkSt("P11") }
        assertFailsWith<CommandPolicy.Violation> { CommandPolicy.checkSt("P32") }
        // Periodic transmission is never allowed.
        assertFailsWith<CommandPolicy.Violation> { CommandPolicy.checkSt("PPMA 7E0,3E00") }
    }
}
