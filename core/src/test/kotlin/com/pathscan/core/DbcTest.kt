package com.pathscan.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DbcTest {
    private fun sig(
        start: Int, len: Int, little: Boolean, signed: Boolean = false,
        factor: Double = 1.0, offset: Double = 0.0, unit: String = "",
    ) = DbcSignal("s", start, len, little, signed, factor, offset, 0.0, 0.0, unit)

    @Test
    fun `little-endian extraction is LSB-first across bytes`() {
        // 16-bit little-endian at bit 0: low byte first.
        val v = DbcDecode.extractRaw(intArrayOf(0x34, 0x12), sig(0, 16, little = true))
        assertEquals(0x1234L, v)
    }

    @Test
    fun `little-endian signal with factor and offset`() {
        // J1939-style EngineSpeed: start 24, 16-bit, 0.125 rpm/bit. 8000 raw -> 1000 rpm.
        val data = intArrayOf(0, 0, 0, 0x40, 0x1F, 0, 0, 0) // 0x1F40 = 8000 little-endian at bit 24
        val rpm = DbcDecode.decodeSignal(data, sig(24, 16, little = true, factor = 0.125))
        assertEquals(1000.0, rpm!!, 0.0001)
    }

    @Test
    fun `big-endian Motorola extraction spans bytes MSB-first`() {
        // start 7 (MSB of byte0), 16-bit big-endian -> byte0 high, byte1 low.
        val v = DbcDecode.extractRaw(intArrayOf(0x12, 0x34), sig(7, 16, little = false))
        assertEquals(0x1234L, v)
    }

    @Test
    fun `big-endian single byte equals that byte`() {
        val v = DbcDecode.extractRaw(intArrayOf(0xAB), sig(7, 8, little = false))
        assertEquals(0xABL, v)
    }

    @Test
    fun `signed little-endian sign-extends`() {
        val v = DbcDecode.decodeSignal(intArrayOf(0xFF), sig(0, 8, little = true, signed = true))
        assertEquals(-1.0, v!!, 0.0)
        val half = DbcDecode.decodeSignal(intArrayOf(0x80), sig(0, 8, little = true, signed = true))
        assertEquals(-128.0, half!!, 0.0)
    }

    @Test
    fun `factor and offset temperature`() {
        // 0x50 = 80 raw, 0.5 scale, -40 offset -> 0 C
        val t = DbcDecode.decodeSignal(intArrayOf(0x50), sig(0, 8, little = true, factor = 0.5, offset = -40.0, unit = "degC"))
        assertEquals(0.0, t!!, 0.0001)
    }

    @Test
    fun `signal past end of frame is skipped, not misdecoded`() {
        // 16-bit signal at bit 24 but only 2 bytes present.
        assertNull(DbcDecode.extractRaw(intArrayOf(0x01, 0x02), sig(24, 16, little = true)))
    }

    @Test
    fun `parses messages and signals and decodes by id`() {
        val dbc = """
            VERSION ""

            BO_ 100 SpeedMsg: 8 Vector__XXX
             SG_ VehicleSpeed : 0|16@1+ (0.01,0) [0|655] "km/h" Vector__XXX
             SG_ Direction : 16|1@1+ (1,0) [0|1] "" Vector__XXX

            BO_ 2364539904 EEC1: 8 Vector__XXX
             SG_ EngineSpeed : 24|16@1+ (0.125,0) [0|8031] "rpm" Vector__XXX
        """.trimIndent()
        val db = DbcParser.parse(dbc)
        assertEquals(2, db.size)
        assertEquals(3, db.signalCount)
        // Extended id keeps only the CAN id bits.
        assertEquals(0x0CF00400, db.message(0x0CF00400)!!.id)
        assertTrue(db.message(0x0CF00400)!!.extended)

        // VehicleSpeed = 0x0BB8 * 0.01 = 30.0 km/h, Direction bit set.
        val decoded = DbcDecode.decode(db, 100, intArrayOf(0xB8, 0x0B, 0x01, 0, 0, 0, 0, 0))
        assertEquals(30.0, decoded.first { it.name == "VehicleSpeed" }.value, 0.0001)
        assertEquals(1.0, decoded.first { it.name == "Direction" }.value, 0.0)
        assertEquals("30 km/h", decoded.first { it.name == "VehicleSpeed" }.formatValue())
    }

    @Test
    fun `bundled DBC presets load and parse`() {
        assertTrue(DbcPresets.all.isNotEmpty())
        for (p in DbcPresets.all) {
            val text = DbcPresets.text(p.id)
            assertNotNull(text, "missing bundled resource for ${p.id}")
            assertTrue(DbcParser.parse(text).size > 0, "${p.id} parsed no messages")
        }
        // The Ford powertrain preset is substantial.
        val ford = DbcParser.parse(DbcPresets.text("ford_cgea12_pt")!!)
        assertTrue(ford.size > 100)
        // It carries the live PATS/immobilizer broadcast the PATS read-out decodes, and the GPS msgs.
        assertTrue(ford.messages.values.any { it.name.contains("PATS", ignoreCase = true) })
        assertNotNull(ford.message(Gps.NAV1))
    }

    @Test
    fun `unknown id decodes to nothing`() {
        val db = DbcParser.parse("BO_ 100 M: 8 X\n SG_ s : 0|8@1+ (1,0) [0|0] \"\" X")
        assertTrue(DbcDecode.decode(db, 999, intArrayOf(1, 2, 3)).isEmpty())
    }
}
