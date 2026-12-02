package com.pathscan.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DecodingTest {

    @Test
    fun `DTC letters and digits follow SAE J2012 bit layout`() {
        assertEquals("P0335", Dtc.decode(0x03, 0x35).code)
        assertEquals("P0171", Dtc.decode(0x01, 0x71).code)
        assertEquals("P1148", Dtc.decode(0x11, 0x48).code)
        assertEquals("C1101", Dtc.decode(0x51, 0x01).code)
        assertEquals("B0123", Dtc.decode(0x81, 0x23).code)
        assertEquals("U0100", Dtc.decode(0xC1, 0x00).code)
        assertEquals("P2A00", Dtc.decode(0x2A, 0x00).code)
    }

    @Test
    fun `generic vs manufacturer classification`() {
        assertTrue(Dtc.decode(0x03, 0x35).isGeneric)
        assertFalse(Dtc.decode(0x11, 0x48).isGeneric)
        assertFalse(Dtc.decode(0x51, 0x01).isGeneric)
    }

    @Test
    fun `K-line mode 03 frame with padding`() {
        val dtcs = Dtc.parseObdResponse(intArrayOf(0x43, 0x03, 0x35, 0x01, 0x71, 0x00, 0x00), isCan = false)
        assertEquals(listOf("P0335", "P0171"), dtcs.map { it.code })
    }

    @Test
    fun `CAN mode 03 frame with count byte`() {
        val dtcs = Dtc.parseObdResponse(intArrayOf(0x43, 0x02, 0x03, 0x35, 0x01, 0x71), isCan = true)
        assertEquals(listOf("P0335", "P0171"), dtcs.map { it.code })
        assertEquals(emptyList(), Dtc.parseObdResponse(intArrayOf(0x43, 0x00), isCan = true))
    }

    @Test
    fun `KWP2000 frame parsing validates checksum and length`() {
        val good = "85 F1 10 43 03 35 01 71 E2".let { line ->
            // recompute the correct checksum for the test line
            val b = Hex.parse(line.substringBeforeLast(' '))
            Hex.bytes(b + (b.sum() and 0xFF))
        }
        val parsed = FrameParser.parse(listOf(good), ObdProtocol.Bus.KLINE_14230)
        assertEquals(1, parsed.messages.size)
        assertEquals(0x10, parsed.messages[0].source)
        assertEquals(listOf(0x43, 0x03, 0x35, 0x01, 0x71), parsed.messages[0].data.toList())

        val corrupt = good.substringBeforeLast(' ') + " 00"
        val bad = FrameParser.parse(listOf(corrupt), ObdProtocol.Bus.KLINE_14230)
        assertTrue(bad.messages.isEmpty())
        assertTrue(bad.problems.single().contains("checksum"))

        val b = Hex.parse("87 F1 10 43 03 35 01 71")
        val wrongLength = Hex.bytes(b + (b.sum() and 0xFF))
        assertTrue(FrameParser.parse(listOf(wrongLength), ObdProtocol.Bus.KLINE_14230).problems.single().contains("length"))
    }

    @Test
    fun `ISO 9141 frame`() {
        val b = Hex.parse("48 6B 10 41 0C 0B B8")
        val parsed = FrameParser.parse(listOf(Hex.bytes(b + (b.sum() and 0xFF))), ObdProtocol.Bus.KLINE_9141)
        assertEquals(listOf(0x41, 0x0C, 0x0B, 0xB8), parsed.messages.single().data.toList())
    }

    @Test
    fun `CAN multi-frame VIN is reassembled`() {
        val lines = listOf(
            "7E8 10 14 49 02 01 31 4E 36",
            "7E8 21 41 44 30 45 56 39",
            "7E8 22 41 43 31 32 33 34 35",
            "7E8 23 36 00 00 00 00 00 00",
        )
        val parsed = FrameParser.parse(lines, ObdProtocol.Bus.CAN_11)
        assertTrue(parsed.problems.isEmpty(), parsed.problems.toString())
        assertEquals("1N6AD0EV9AC123456", ObdSession.decodeVin(parsed.messages))
    }

    @Test
    fun `CAN out-of-order frame is reported, not silently merged`() {
        val lines = listOf("7E8 10 14 49 02 01 31 4E 36", "7E8 22 41 43 31 32 33 34 35")
        val parsed = FrameParser.parse(lines, ObdProtocol.Bus.CAN_11)
        assertTrue(parsed.messages.isEmpty())
        assertTrue(parsed.problems.any { it.contains("out of order") })
    }

    @Test
    fun `monitor status decoding`() {
        val s = ObdSession.decodeMonitorStatus(0x10, intArrayOf(0x82, 0x07, 0x65, 0x04))
        assertTrue(s.milOn)
        assertEquals(2, s.storedCodeCount)
        val byName = s.monitors.associate { it.name to it.complete }
        assertEquals(true, byName["Misfire"])
        assertEquals(true, byName["Catalyst"])
        assertEquals(false, byName["Evaporative system"])
        assertEquals(true, byName["Oxygen sensor"])
        assertNull(byName["EGR system"])
    }

    @Test
    fun `KWP and UDS module DTC records`() {
        val kwp = ModuleScanner.parseKwpDtcs(intArrayOf(0x58, 0x02, 0x51, 0x01, 0xE0, 0x51, 0x20, 0x60))
        assertEquals(listOf("C1101", "C1120"), kwp.map { it.code })
        assertEquals(0xE0, kwp[0].status)
        val uds = ModuleScanner.parseUdsDtcs(intArrayOf(0x59, 0x02, 0xFF, 0xC1, 0x55, 0x00, 0x09))
        assertEquals("U0155-00", uds.single().displayCode)
    }

    @Test
    fun `reply parsing strips progress lines and drops corrupt frames individually`() {
        val r = ElmLink.parseReply("0100", "SEARCHING...\r48 6B 10 41 00 BE 1F B8 11 AA\r48 6B 18 41 00 80 <DATA ERROR\r\r")
        assertNull(r.error)
        assertEquals(1, r.lines.size)
        assertEquals(1, r.corruptFrames)
        assertEquals(ElmError.NO_DATA, ElmLink.parseReply("03", "NO DATA\r\r").error)
        assertEquals(ElmError.BUS_INIT, ElmLink.parseReply("0100", "BUS INIT: ...ERROR\r\r").error)
        assertEquals(ElmError.CAN_ERROR, ElmLink.parseReply("3E01", "CAN ERROR\r\r").error)
    }

    @Test
    fun `protocol numbers`() {
        assertEquals(ObdProtocol.ISO_14230_FAST, ObdProtocol.fromDpn("A5"))
        assertEquals(ObdProtocol.CAN_11_500, ObdProtocol.fromDpn("6"))
    }

    @Test
    fun `dtc database describes generic codes only`() {
        val db = DtcDatabase.load()
        assertTrue(db.size > 9000)
        assertTrue(db.describe("P0171").contains("Too Lean"))
        assertTrue(db.describe("P0011").contains("Camshaft"))
        // Generic body/network codes are now described too (e.g. the airbag squib codes).
        assertTrue(db.describe("B0001").contains("Deployment"))
        assertTrue(db.describe("U0401", "Ford").contains("Invalid Data"))
        assertTrue(db.describe("P1148", "Nissan").startsWith("Nissan-specific"))
        assertTrue(db.describe("B1215", "Ford").startsWith("Ford-specific"))
        assertEquals("Manufacturer-specific code", db.describe("C1101"))
    }

    @Test
    fun `pid scaling`() {
        assertEquals(750.0, Pids.get(0x0C)!!.decode(intArrayOf(0x0B, 0xB8)))
        assertEquals(83.0, Pids.get(0x05)!!.decode(intArrayOf(0x7B)))
        assertEquals("83 °C (181 °F)", Pids.get(0x05)!!.format(83.0))
    }

    @Test
    fun `hex parser rejects junk`() {
        assertFailsWith<IllegalArgumentException> { Hex.parse("0G") }
        assertFailsWith<IllegalArgumentException> { Hex.parse("123") }
    }

    @Test
    fun `adapter voltage parsing`() {
        assertEquals(12.6, ObdSession.parseVoltage("12.6V"))
        assertEquals(14.15, ObdSession.parseVoltage("14.15 V"))
        assertEquals(12.34, ObdSession.parseVoltage("12.34")) // STVR
        assertNull(ObdSession.parseVoltage("?"))
    }

    @Test
    fun `UDS status separates real faults from tests not yet run (real Ford Edge frames)`() {
        // Module 720 on a 2013 Edge: two codes with status 50 (not run) and one with 28 (stored).
        val m720 = ModuleScanner.parseUdsDtcs(Hex.parse("59 02 FF 13 46 11 50 13 46 13 50 C4 24 00 28"))
        assertEquals(3, m720.size)
        assertEquals(listOf("U0424-00"), m720.filter { it.isFault }.map { it.displayCode })
        assertEquals("Stored", m720.single { it.isFault }.statusText)
        assertEquals("Test not run yet (not a fault)", m720.first().statusText)

        // Module 737: active driver-airbag circuit open, warning lamp requested.
        val airbag = ModuleScanner.parseUdsDtcs(Hex.parse("59 02 CB 80 01 13 8B 80 D5 12 40"))
        val fault = airbag.single { it.isFault }
        assertEquals("B0001-13", fault.displayCode)
        assertEquals("circuit open", fault.failureText)
        assertEquals("Active now · stored · warning lamp on", fault.statusText)
    }

    @Test
    fun `generic and KWP codes always count as faults`() {
        assertTrue(Dtc.decode(0x03, 0x35).isFault)
        assertTrue(Dtc.decode(0x51, 0x01, status = 0x00).isFault)
    }

    @Test
    fun `make from VIN`() {
        assertEquals("Nissan", VinMake.fromVin("5N1AR18W95C760065"))
        assertEquals("Ford", VinMake.fromVin("2FMDK3JC1DBA00000"))
        assertEquals("Hyundai", VinMake.fromVin("5NPE24AF0FH000000"))
        assertNull(VinMake.fromVin(null))
    }

    @Test
    fun `VIN year, make and check digit`() {
        val edge = VinInfo.decode("2FMDK3JC1DBA00000")!!
        assertEquals("Ford", edge.make)
        assertEquals(2013, edge.modelYear)
        assertTrue(edge.checkDigitValid)
        assertEquals("2013 Ford", edge.summary)
        val pathfinder = VinInfo.decode("5N1AR18W95C760065")!!
        assertEquals(2005, pathfinder.modelYear)
        assertTrue(pathfinder.checkDigitValid)
        assertFalse(VinInfo.decode("2FMDK3JC8DBA42382")!!.checkDigitValid)
        assertNull(VinInfo.decode("TOO SHORT"))
    }

    @Test
    fun `CAN monitor tracks changed bytes per identifier`() {
        val m = CanMonitor()
        assertTrue(m.addLine("3B3 41 00 7F 05", 1000))
        assertTrue(m.addLine("3B3 41 00 7F 05", 1100))
        m.mark()
        assertTrue(m.addLine("3B3 41 00 80 05", 1200))
        assertTrue(m.addLine("18 DA F1 10 01 02", 1300))
        assertFalse(m.addLine("CAN ERROR", 1400))
        val e = m.snapshot().first { it.id == 0x3B3 }
        assertEquals(3, e.count)
        assertEquals(listOf(0L, 0L, 1200L, 0L), e.changedAt.toList())
        assertTrue(m.snapshot().any { it.id == 0x18DAF110 })
        assertEquals(1, m.badLines)
    }

    @Test
    fun `multi-PID reply is split by PID length`() {
        val pids = listOf(0x0C, 0x0D, 0x05).map { Pids.get(it)!! }
        val v = ObdSession.parseMultiPid(Hex.parse("41 0C 0B B8 0D 32 05 7B"), pids)
        assertEquals(mapOf(0x0C to 750.0, 0x0D to 50.0, 0x05 to 83.0), v)
        // An unexpected PID stops parsing rather than misreading the rest.
        assertEquals(mapOf(0x0C to 750.0), ObdSession.parseMultiPid(Hex.parse("41 0C 0B B8 99 01 05 7B"), pids))
    }

    @Test
    fun `J1939 DM1 line and fault decoding`() {
        val m = J1939.parseLine("6 0FECA 00 44 FF 64 00 03 01 FF FF")!!
        assertEquals(J1939.PGN_DM1, m.pgn)
        assertEquals(0x00, m.source)
        val dm1 = J1939.parseDm1(m.source, m.data)!!
        assertEquals(setOf(J1939.Lamp.MIL, J1939.Lamp.AMBER_WARNING), dm1.lampsOn)
        val f = dm1.faults.single()
        assertEquals(100, f.spn)
        assertEquals(3, f.fmi)
        assertEquals(1, f.occurrences)
        assertEquals("voltage above normal or shorted to high source", f.fmiText)
        // "No active faults" placeholder.
        assertTrue(J1939.parseDm1(0, Hex.parse("00 FF 00 00 00 00 FF FF"))!!.faults.isEmpty())
        assertNull(J1939.parseLine("7E8 03 41 05 80"))
    }

    @Test
    fun `config DID decoding`() {
        val part = ConfigDids.decode(0xF187, "DG9T-14D003-AB".map { it.code }.toIntArray())
        assertEquals("Spare part number", part.name)
        assertEquals("DG9T-14D003-AB", part.decoded)
        assertTrue(part.standard)
        // 4-byte BCD programming date.
        assertEquals("2013-04-20", ConfigDids.decode(0xF199, Hex.parse("20 13 04 20")).decoded)
        // 3-byte BCD date.
        assertEquals("2013-04-20", ConfigDids.bcdDate(Hex.parse("13 04 20")))
        // Non-standard DID falls back to hex and is flagged non-standard.
        val raw = ConfigDids.decode(0xDE00, Hex.parse("01 FF 20"))
        assertFalse(raw.standard)
        assertEquals("01 FF 20", raw.decoded)
        // Garbage date returns null rather than a wrong date.
        assertNull(ConfigDids.bcdDate(Hex.parse("AB CD EF 12")))
    }

    @Test
    fun `as-built field extraction against an imported definition`() {
        // A block: byte 3 holds two flags; byte 5-6 a 16-bit value.
        val raw = Hex.parse("01 00 00 05 00 12 34")
        val block = BlockDef(
            did = 0xDE00, name = "Config",
            fields = listOf(
                FieldDef("Flag A (bit0)", byteIndex = 3, mask = 0x01, values = mapOf(0L to "off", 1L to "on")),
                FieldDef("Field B (bits2-3)", byteIndex = 3, mask = 0x0C),
                FieldDef("Word", byteIndex = 5, mask = 0xFFFF, width = 2),
            ),
        )
        val decoded = AsBuilt.decodeBlock(block, raw)
        assertEquals("on", decoded.fields[0].label)
        assertEquals(1L, decoded.fields[1].value)      // 0x05 & 0x0C = 0x04 >> 2 = 1
        assertEquals(0x1234L, decoded.fields[2].value)
        // A field past the end of the data is skipped, not guessed.
        val short = AsBuilt.decodeBlock(block, Hex.parse("01 00 00 05"))
        assertEquals(2, short.fields.size)
    }

    @Test
    fun `definition matches modules by make, address and name`() {
        val rcm = ModuleScanner.Module(
            bus = ModuleScanner.Bus.CAN, address = 0x737, responseId = 0x73F, initMethod = "ISO-TP",
            identification = "RCM", dtcs = emptyList(), dtcNote = "", dtcService = null, make = "Ford",
            config = VehicleConfig(listOf(DidValue(0xF197, "Module name", intArrayOf(), "RCM", true)), emptyMap()),
        )
        assertTrue(ModuleMatch(make = "Ford", address = 0x737).matches(rcm))
        assertTrue(ModuleMatch(name = "RCM").matches(rcm))
        assertFalse(ModuleMatch(make = "Nissan").matches(rcm))
        assertFalse(ModuleMatch(address = 0x720).matches(rcm))
    }

    @Test
    fun `fieldsWithRole and modulesWithRole find definition-marked fields across modules`() {
        val hvacModule = ModuleScanner.Module(
            bus = ModuleScanner.Bus.CAN, address = 0x733, responseId = 0x73B, initMethod = "ISO-TP",
            identification = "HVAC", dtcs = emptyList(), dtcNote = "", dtcService = null, make = "Ford",
        )
        val bcm = ModuleScanner.Module(
            bus = ModuleScanner.Bus.CAN, address = 0x726, responseId = 0x72E, initMethod = "ISO-TP",
            identification = "BCM", dtcs = emptyList(), dtcNote = "", dtcService = null, make = "Ford",
        )
        val def = AsBuiltDefinition(
            name = "test", source = null,
            modules = listOf(
                ModuleDef(
                    ModuleMatch(address = 0x733),
                    listOf(BlockDef(0xDE00, "Climate", listOf(
                        FieldDef("Cabin temp", byteIndex = 0, mask = 0xFF, role = "hvac", unit = "C", scale = 0.5),
                        FieldDef("Unrelated", byteIndex = 1, mask = 0xFF),
                    ))),
                ),
                ModuleDef(
                    ModuleMatch(address = 0x726),
                    listOf(BlockDef(0xD100, "Immobilizer", listOf(
                        FieldDef("Keys programmed", byteIndex = 0, mask = 0xFF, role = "pats_keys"),
                    ))),
                ),
            ),
        )
        assertEquals(1, def.fieldsWithRole(hvacModule, setOf("hvac", "climate")).size)
        assertEquals("Cabin temp", def.fieldsWithRole(hvacModule, setOf("HVAC")).single().second.name)
        assertEquals(listOf(hvacModule), def.modulesWithRole(listOf(hvacModule, bcm), setOf("hvac")))
        assertEquals(listOf(bcm), def.modulesWithRole(listOf(hvacModule, bcm), setOf("pats_keys")))
        assertTrue(def.modulesWithRole(listOf(hvacModule, bcm), setOf("nonexistent")).isEmpty())
        // scaled read-out: raw 0x2A (42) * 0.5 = 21 C
        assertEquals(21.0, AsBuilt.extract(Hex.parse("2A 00"), def.fieldsWithRole(hvacModule, setOf("hvac")).single().second)!! * 0.5, 0.01)
    }

    @Test
    fun `as-built applyField changes only the masked bits`() {
        val block = Hex.parse("00 00 00 05 00 12 34")
        val flag = FieldDef("flag", byteIndex = 3, mask = 0x01)
        // Set bit0: 0x05 -> 0x05 already has bit0; clear it -> 0x04.
        assertEquals("00 00 00 04 00 12 34", Hex.bytes(AsBuilt.applyField(block, flag, 0)))
        val word = FieldDef("word", byteIndex = 5, mask = 0xFFFF, width = 2)
        assertEquals("00 00 00 05 00 AB CD", Hex.bytes(AsBuilt.applyField(block, word, 0xABCD)))
        // Two-bit field keeps neighbours.
        val two = FieldDef("two", byteIndex = 3, mask = 0x0C)
        assertEquals("00 00 00 09 00 12 34", Hex.bytes(AsBuilt.applyField(block, two, 2))) // 0x05 | (2<<2)=0x08 -> keep bit0 -> 0x09
        assertFailsWith<IllegalArgumentException> { AsBuilt.applyField(block, two, 4) } // doesn't fit 2 bits
    }

    @Test
    fun `standardized odometer PID A6 decodes 0point1 km per count`() {
        // 0x0012D687 = 1,234,567 counts -> 123456.7 km
        assertEquals(123456.7, Odometer.decodePidA6(Hex.parse("00 12 D6 87"))!!, 0.01)
        assertEquals(123456.7, Pids.get(0xA6)!!.decode(Hex.parse("00 12 D6 87")), 0.01)
        assertNull(Odometer.decodePidA6(Hex.parse("00 12")))
    }

    @Test
    fun `odometer comparison flags discrepancy, rollback and agreement`() {
        fun r(src: String, km: Double) = OdometerReading(src, km, "test")
        // All agree -> consistent.
        val ok = Odometer.compare(listOf(r("Cluster", 150000.0), r("PCM", 150030.0), r("ABS", 149990.0)))
        assertEquals(OdometerVerdict.CONSISTENT, ok.verdict)

        // Cluster far below others -> likely tampered (spread > 1609 km).
        val rolled = Odometer.compare(listOf(r("Cluster", 80000.0), r("PCM", 150000.0), r("ABS", 149800.0)))
        assertEquals(OdometerVerdict.LIKELY_TAMPERED, rolled.verdict)
        assertTrue("Cluster" in rolled.lowSources)
        assertEquals(70000.0, rolled.spreadKm, 0.1)

        // Modest difference -> discrepancy, not tamper.
        val diff = Odometer.compare(listOf(r("Cluster", 150000.0), r("PCM", 150400.0)))
        assertEquals(OdometerVerdict.DISCREPANCY, diff.verdict)

        // Over-time rollback: current below a stored earlier reading.
        val hist = listOf(OdometerHistory("Cluster", 160000.0, 1000L))
        val timeRollback = Odometer.compare(listOf(r("Cluster", 150000.0)), history = hist)
        assertEquals(OdometerVerdict.LIKELY_TAMPERED, timeRollback.verdict)
        assertTrue("Cluster" in timeRollback.decreasedSources)

        assertEquals(OdometerVerdict.NO_DATA, Odometer.compare(emptyList()).verdict)
    }

    @Test
    fun `live PID batching stays within one CAN frame`() {
        // RPM(2) + speed(1) + coolant(1) + load(1) + throttle(1): 0x41 + echoes + data.
        val pids = listOf(0x0C, 0x0D, 0x05, 0x04, 0x11).map { Pids.get(it)!! }
        val batches = ObdSession.singleFrameBatches(pids)
        // Each batch reply must be <= 7 bytes (1 for 0x41 + 1 echo + data per PID).
        batches.forEach { b -> assertTrue(1 + b.sumOf { 1 + it.bytes } <= 7, b.map { it.id }.toString()) }
        // All PIDs are covered exactly once.
        assertEquals(pids.map { it.id }.toSet(), batches.flatten().map { it.id }.toSet())
        assertTrue(batches.size >= 2, "5 PIDs cannot fit one frame")
    }

    @Test
    fun `ATCS CAN status parsing and health`() {
        val ok = CanStatus.parse("T:00 R:00")
        assertEquals(0, ok.tec); assertEquals(0, ok.rec)
        assertEquals(CanStatus.Health.OK, ok.health)
        assertEquals(CanStatus.Health.MINOR, CanStatus.parse("T:03 R:00").health)
        assertEquals(CanStatus.Health.NOISY, CanStatus.parse("T:7F R:10").health)
        val off = CanStatus.parse("T:OFF R:1A")
        assertTrue(off.busOff)
        assertEquals(CanStatus.Health.BUS_OFF, off.health)
        assertEquals(0x1A, off.rec)
    }

    @Test
    fun `U-codes are flagged as communication faults`() {
        assertTrue(Dtc.decode(0xC1, 0x00).isCommunication)   // U0100
        assertFalse(Dtc.decode(0x03, 0x35).isCommunication)  // P0335
    }
}
