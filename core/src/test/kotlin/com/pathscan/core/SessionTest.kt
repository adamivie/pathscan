package com.pathscan.core

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** End-to-end: real ElmLink + ObdSession + ModuleScanner against the simulated adapter. */
class SessionTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun session(vehicle: FakeElm.Vehicle): Pair<FakeElm, ObdSession> {
        val fake = FakeElm(vehicle)
        val link = ElmLink(fake, ProtocolLog(), scope)
        return fake to ObdSession(link)
    }

    @Test
    fun `K-line Nissan generic OBD-II read`(): Unit = runBlocking {
        withTimeout(20_000) {
            val (fake, obd) = session(KLineNissan())
            val info = obd.initializeAdapter()
            assertEquals("OBDLink MX+ r2.3", info.deviceDescription)
            assertEquals(ObdProtocol.ISO_14230_FAST, obd.connectVehicle())
            assertEquals(0x10, obd.primaryEcu)
            assertTrue(0x0C in obd.supportedPids.getValue(0x10))
            assertTrue(0x21 in obd.supportedPids.getValue(0x10), "follow-on PID range 21-40 read")

            val status = obd.readMonitorStatus().single()
            assertTrue(status.milOn)
            assertEquals(2, status.storedCodeCount)

            val codes = obd.readCodes()
            assertEquals(listOf("P0335", "P0171"), codes.stored.getValue(0x10).map { it.code })
            assertEquals(emptyList(), codes.pending.getValue(0x10))
            assertNull(codes.permanent, "mode 0A is not requested on K-line")

            assertEquals("5N1AR18W05C712345", obd.readVin())

            val ff = obd.readFreezeFrames().single()
            assertEquals("P0335", ff.trigger.code)
            assertEquals(750.0, ff.values.first { it.first.id == 0x0C }.second)

            assertTrue(obd.clearCodes())
            assertTrue(obd.readCodes().stored.getValue(0x10).isEmpty())

            assertFalse(fake.commands.contains(""), "an empty line would make the adapter repeat a command")
        }
    }

    @Test
    fun `K-line module scan finds the module, reads and clears its codes, and restores generic mode`(): Unit = runBlocking {
        withTimeout(30_000) {
            val vehicle = KLineNissan()
            val (fake, obd) = session(vehicle)
            obd.initializeAdapter()
            obd.connectVehicle()
            val scanner = ModuleScanner(obd)
            val result = scanner.scanKLine(listOf(0x10, 0x18, 0x28), trySlowInit = false) {}
            assertEquals(listOf(0x10, 0x28), result.modules.map { it.address })
            val abs = result.modules.first { it.address == 0x28 }
            assertEquals("47660-ZP50A", abs.identification)
            assertEquals(listOf("C1101"), abs.dtcs.map { it.code })
            assertEquals(0xE0, abs.dtcs.single().status)
            assertTrue(abs.roleGuess.startsWith("brakes"))

            // Generic requests work again after the scan changed headers.
            assertEquals(listOf("P0335", "P0171"), obd.readCodes().stored.getValue(0x10).map { it.code })

            assertTrue(scanner.clearKLineModule(0x28, trySlowInit = false))
            assertTrue(vehicle.moduleCodes.isEmpty())
            assertEquals(2, vehicle.storedCodes.size, "clearing one module must not touch the engine codes")
            assertTrue(fake.commands.any { it == "14FF00" })
        }
    }

    @Test
    fun `CAN scan on a K-line-only vehicle stops immediately`(): Unit = runBlocking {
        withTimeout(20_000) {
            val (fake, obd) = session(KLineNissan())
            obd.initializeAdapter()
            obd.connectVehicle()
            val result = ModuleScanner(obd).scanCan(ModuleScanner.canRequestIds) {}
            assertTrue(result.modules.isEmpty())
            assertTrue(result.notes.single().contains("No High-speed CAN on pins 6 and 14"), result.notes.toString())
            assertEquals(1, fake.commands.count { it == "3E01" })
        }
    }

    @Test
    fun `CAN vehicle generic read and module scan with UDS fallback`(): Unit = runBlocking {
        withTimeout(30_000) {
            val (_, obd) = session(CanVehicle())
            obd.initializeAdapter()
            assertEquals(ObdProtocol.CAN_11_500, obd.connectVehicle())
            val codes = obd.readCodes()
            assertEquals(listOf("P0011"), codes.stored.getValue(0x7E8).map { it.code })
            assertEquals(listOf("P0011"), codes.permanent!!.getValue(0x7E8).map { it.code })
            assertEquals("1N6AD0EV9AC123456", obd.readVin())

            val scanner = ModuleScanner(obd)
            val result = scanner.scanCan(listOf(0x7E0, 0x740, 0x743)) {}
            assertEquals(listOf(0x7E0, 0x743), result.modules.map { it.address })
            val m = result.modules.first { it.address == 0x743 }
            assertEquals(0x763, m.responseId)
            assertEquals(ModuleScanner.DtcService.UDS_19, m.dtcService)
            assertEquals("U0155-00", m.dtcs.single().displayCode)
            assertTrue(scanner.clearCanModule(m))
        }
    }

    @Test
    fun `2005 Pathfinder log replay - K-line hang and busy bus do not abort, CAN modules read after Nissan session`(): Unit = runBlocking {
        withTimeout(90_000) {
            val vehicle = Pathfinder2005()
            val (fake, obd) = session(vehicle)
            obd.initializeAdapter()
            assertEquals(ObdProtocol.ISO_9141_2, obd.connectVehicle())
            assertEquals(listOf("P1283"), obd.readCodes().stored.getValue(0x10).map { it.code })

            val scanner = ModuleScanner(obd)
            val k = scanner.scanKLine(ModuleScanner.quickKLineAddresses, trySlowInit = false) {}
            // 0x10 accepts the wake-up but answers nothing: reported, with its silent exchanges.
            val silent = k.modules.single()
            assertEquals(0x10, silent.address)
            assertNull(silent.dtcService)
            assertTrue(silent.exchanges.first().startsWith("10 C0 → "), silent.exchanges.toString())
            // The hang at 0x18 left the line busy: the scan stops early with advice instead of failing.
            assertTrue(k.notes.any { it.contains("ignition off") }, k.notes.toString())
            assertTrue(fake.commands.count { it == "ATFI" } < ModuleScanner.quickKLineAddresses.size)

            val c = scanner.scanCan(ModuleScanner.canRequestIds) {}
            assertEquals(listOf(0x743, 0x74D), c.modules.map { it.address })
            val m743 = c.modules.first { it.address == 0x743 }
            assertEquals(0x763, m743.responseId)
            assertTrue(m743.nissanSession)
            assertEquals(listOf("B1102"), m743.dtcs.map { it.code })
            assertEquals(ModuleScanner.DtcService.KWP_18, m743.dtcService)
            // 74D ignores tester-present; it is found by the session probe instead.
            assertTrue(c.modules.first { it.address == 0x74D }.dtcs.isEmpty())
            // Never transmit on an identifier a module answers from.
            assertFalse(fake.commands.any { it == "ATSH763" || it == "ATSH76D" })
            // Modules are handed back to their default session after reading.
            assertTrue(fake.commands.count { it == "1081" } >= 2)

            assertTrue(scanner.clearCanModule(m743))
            assertTrue(vehicle.moduleCodes.getValue(0x743).isEmpty())
        }
    }

    @Test
    fun `timeout recovery interrupts without sending an empty line`(): Unit = runBlocking {
        withTimeout(20_000) {
            val (fake, obd) = session(KLineNissan())
            obd.initializeAdapter()
            obd.connectVehicle()
            fake.hangOn = "0101"
            assertFailsWith<ElmTimeoutException> { obd.elm.request(intArrayOf(0x01, 0x01), timeoutMs = 300) }
            fake.hangOn = null
            // The link is usable afterwards and the next answer is not stale.
            assertEquals(listOf("P0335", "P0171"), obd.readCodes().stored.getValue(0x10).map { it.code })
            assertFalse(fake.commands.contains(""))
        }
    }

    @Test
    fun `cancelled module scan still restores generic mode`(): Unit = runBlocking {
        withTimeout(20_000) {
            val (fake, obd) = session(KLineNissan())
            obd.initializeAdapter()
            obd.connectVehicle()
            val job = scope.async {
                ModuleScanner(obd).scanKLine(ModuleScanner.fullKLineAddresses, trySlowInit = false) {}
            }
            while (fake.commands.count { it == "ATFI" } < 3) delay(5)
            job.cancelAndJoin()
            val sinceCancel = fake.commands.takeLast(10)
            assertTrue(sinceCancel.contains("ATD"), "restore ran: $sinceCancel")
            assertNotNull(obd.readCodes().stored[0x10])
        }
    }

    @Test
    fun `a dropped adapter is reported once, a deliberate close is not`(): Unit = runBlocking {
        withTimeout(10_000) {
            val lost = java.util.concurrent.atomic.AtomicInteger()
            val dropped = FakeElm(KLineNissan())
            ElmLink(dropped, ProtocolLog(), scope, onLost = { lost.incrementAndGet() })
            dropped.close() // the transport ends on its own, as when Bluetooth drops
            while (lost.get() == 0) delay(10)
            delay(100)
            assertEquals(1, lost.get())

            val closedCount = java.util.concurrent.atomic.AtomicInteger()
            val link = ElmLink(FakeElm(KLineNissan()), ProtocolLog(), scope, onLost = { closedCount.incrementAndGet() })
            link.close()
            delay(200)
            assertEquals(0, closedCount.get())
        }
    }

    @Test
    fun `monitor streams frames, stops on cancel, and the link works afterwards`(): Unit = runBlocking {
        withTimeout(15_000) {
            val (fake, obd) = session(CanVehicle())
            obd.initializeAdapter()
            obd.connectVehicle()
            val got = java.util.concurrent.CopyOnWriteArrayList<String>()
            val job = scope.launch {
                obd.elm.st("P31"); obd.elm.st("CMM0"); obd.elm.st("FAC"); obd.elm.st("FPA 0000,0000")
                obd.elm.monitor("M") { got += it }
            }
            while (got.size < 3) delay(10)
            job.cancelAndJoin()
            assertEquals(listOf("3B3 41 00 7F 05", "123 01 02 03", "3B3 41 00 80 05"), got.toList())
            assertTrue(fake.commands.contains("STCMM0"))
            assertFalse(fake.commands.contains(""))
            // Adapter is back at its prompt and answers normally.
            assertEquals("P0011", obd.readCodes().stored.getValue(0x7E8).single().code)
        }
    }

    @Test
    fun `live data uses response-count hints and multi-PID requests on CAN`(): Unit = runBlocking {
        withTimeout(15_000) {
            val (fake, obd) = session(CanVehicle())
            obd.initializeAdapter()
            obd.connectVehicle()
            val pids = listOf(0x0C, 0x0D, 0x05).map { Pids.get(it)!! }
            val values = obd.readPids(pids)
            assertEquals(750.0, values[0x0C])
            assertEquals(50.0, values[0x0D])
            assertEquals(83.0, values[0x05])
            // Batched to stay in one CAN frame: RPM+speed together (+count hint), coolant alone.
            assertTrue(fake.commands.contains("010C0D1"), fake.commands.takeLast(5).toString())
            assertTrue(fake.commands.contains("01051"), fake.commands.takeLast(5).toString())
        }
    }

    @Test
    fun `K-line single reads carry a response-count hint`(): Unit = runBlocking {
        withTimeout(15_000) {
            val (fake, obd) = session(KLineNissan())
            obd.initializeAdapter()
            obd.connectVehicle()
            assertEquals(750.0, obd.readPid(Pids.get(0x0C)!!))
            assertTrue(fake.commands.contains("010C1"))
        }
    }

    @Test
    fun `module scan reads and decodes standardized identity data`(): Unit = runBlocking {
        withTimeout(30_000) {
            val (_, obd) = session(CanVehicle())
            obd.initializeAdapter()
            obd.connectVehicle()
            val result = ModuleScanner(obd).scanCan(listOf(0x743), onProgress = {})
            val config = result.modules.single().config!!
            val byName = config.identity.associate { it.name to it.decoded }
            assertEquals("DG9T-14D003-AB", byName["Spare part number"])
            assertEquals("2013-04-20", byName["Programming date"])
            assertEquals("RCM", byName["Module name"])
            // All decoded fields are standardized (no proprietary bytes invented).
            assertTrue(config.identity.all { it.standard })
        }
    }

    @Test
    fun `guided config write reads, writes only masked bits, and verifies`(): Unit = runBlocking {
        withTimeout(20_000) {
            val vehicle = CanVehicle()
            val (_, obd) = session(vehicle)
            obd.initializeAdapter()
            obd.connectVehicle()
            val scanner = ModuleScanner(obd)
            val module = scanner.scanCan(listOf(0x743), onProgress = {}).modules.single()
            val block = BlockDef(
                0xDE00, "Config",
                listOf(
                    FieldDef("Flag", byteIndex = 3, mask = 0x01, values = mapOf(0L to "off", 1L to "on")),
                    FieldDef("Word", byteIndex = 5, mask = 0xFFFF, width = 2),
                ),
            )
            // byte3 starts at 0x05 (flag bit set); clear the flag and set the word.
            val out = scanner.writeField(module, block, mapOf("Flag" to 0L, "Word" to 0xABCDL))
            assertTrue(out.ok, out.message)
            assertEquals("00 00 00 05 00 12 34", Hex.bytes(out.before!!))
            assertEquals("00 00 00 04 00 AB CD", Hex.bytes(out.after!!))
            // The vehicle's stored block actually changed only in the masked bits.
            assertEquals(listOf(0x00, 0x00, 0x00, 0x04, 0x00, 0xAB, 0xCD), vehicle.configBlock.toList())
        }
    }

    @Test
    fun `a write is refused unless active mode allows it`(): Unit = runBlocking {
        withTimeout(10_000) {
            val (fake, obd) = session(CanVehicle())
            obd.initializeAdapter()
            obd.connectVehicle()
            // Default mode: a 0x2E write never reaches the adapter.
            assertFailsWith<CommandPolicy.Violation> { obd.elm.request(intArrayOf(0x2E, 0xDE, 0x00, 0x01)) }
            assertFalse(fake.commands.any { it.startsWith("2EDE00") })
            // With allowWrite it is sent.
            obd.elm.request(intArrayOf(0x2E, 0xDE, 0x00, 0x01), allowWrite = true)
            assertTrue(fake.commands.any { it.startsWith("2EDE00") })
        }
    }

    @Test
    fun `a live read timeout skips the cycle instead of failing`(): Unit = runBlocking {
        withTimeout(20_000) {
            val (fake, obd) = session(CanVehicle())
            obd.initializeAdapter()
            obd.connectVehicle()
            // The first single-frame batch is RPM+speed, sent as 010C0D with a 1-response hint.
            fake.hangOn = "010C0D1"
            val pids = listOf(0x0C, 0x0D, 0x05, 0x04, 0x11).map { Pids.get(it)!! }
            val values = obd.readPids(pids) // must not throw despite the hung batch
            // A non-hung batch still returns...
            assertEquals(83.0, values[0x05])
            // ...and the hung batch's values are recovered via single-read fallback.
            assertEquals(750.0, values[0x0C])
            fake.hangOn = null
            assertEquals(50.0, obd.readPid(Pids.get(0x0D)!!)) // link still usable
        }
    }

    @Test
    fun `bus health reports error counters and counts flagged frames`(): Unit = runBlocking {
        withTimeout(20_000) {
            val vehicle = CanVehicle()
            val (fake, obd) = session(vehicle)
            obd.initializeAdapter()
            obd.connectVehicle()
            fake.canStatusLine = "T:12 R:70"
            fake.monitorFrames = listOf("201 00 11", "3B3 41 00 7F", "7E8 10 14 <RX ERROR", "320 00 18")
            val health = ModuleScanner(obd).busHealth(CanBus.HS, sampleSeconds = 1)
            assertEquals(0x12, health.status!!.tec)
            assertEquals(0x70, health.status!!.rec)
            assertEquals(CanStatus.Health.NOISY, health.status!!.health) // REC 0x70=112 >= 96
            assertEquals(1, health.errorFrames) // the <RX ERROR line
            assertTrue(health.totalFrames >= 4)
            assertNull(health.note)
        }
    }

    @Test
    fun `policy violations never reach the adapter`(): Unit = runBlocking {
        withTimeout(10_000) {
            val (fake, obd) = session(KLineNissan())
            obd.initializeAdapter()
            obd.connectVehicle()
            assertFailsWith<CommandPolicy.Violation> { obd.elm.console("27 01") }
            assertFailsWith<CommandPolicy.Violation> { obd.elm.console("04") }
            assertFailsWith<CommandPolicy.Violation> { obd.elm.console("AT PP 0C SV 23") }
            assertFalse(fake.commands.any { it.startsWith("27") || it == "04" || it.startsWith("ATPP") })
        }
    }
}
