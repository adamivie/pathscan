package com.pathscan.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AsBuiltFileTest {
    // Valid rows: the final byte of each row is the Ford checksum.
    // 726-01-01 data 01 02 03 04 05 -> checksum (1+1+0x26+0x07+1+2+3+4+5)=0x3E
    // 726-02-01 data 1E 1E 00 00 00 -> checksum (1+2+0x26+0x07+0x1E+0x1E)=0x6C (Ford's own test vector)
    private val xml = """
        <AS_BUILT_DATA>
        <VEHICLE VIN="2FMDK3JC1DBA00000">
        <NODEID>0726</NODEID>
        <F113>JX7T-14C689-AE</F113>
        <BCE_MODULE>
        <DATA LABEL="726-01-01"><CODE>0102</CODE><CODE>0304</CODE><CODE>053E</CODE></DATA>
        <DATA LABEL="726-02-01"><CODE>1E1E</CODE><CODE>0000</CODE><CODE>006C</CODE></DATA>
        </BCE_MODULE>
        </VEHICLE>
        </AS_BUILT_DATA>
    """.trimIndent()

    @Test
    fun `checksum matches Ford's documented vector`() {
        assertEquals(0x6C, AsBuiltFileParser.checksum(0x726, 2, 1, intArrayOf(0x1E, 0x1E, 0, 0, 0)))
        assertEquals(0x3E, AsBuiltFileParser.checksum(0x726, 1, 1, intArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)))
    }

    @Test
    fun `parses modules, blocks, VIN and part numbers with checksums passing`() {
        val ab = AsBuiltFileParser.parse(xml)
        assertEquals("2FMDK3JC1DBA00000", ab.vin)
        assertEquals(2, ab.rowsParsed)
        assertEquals(0, ab.checksumFailures)
        assertTrue(ab.checksumOk)
        assertEquals("JX7T-14C689-AE", ab.partNumbers.single { it.first == "F113" }.second)

        val m = ab.module(0x726)!!
        // Row data concatenated per block, checksum byte stripped.
        assertContentEquals(intArrayOf(0x01, 0x02, 0x03, 0x04, 0x05), m.blocks[1])
        assertContentEquals(intArrayOf(0x1E, 0x1E, 0, 0, 0), m.blocks[2])
        // Block N -> DID 0xDE00 + (N-1).
        assertContentEquals(intArrayOf(0x1E, 0x1E, 0, 0, 0), m.didBlocks()[0xDE01])
    }

    @Test
    fun `a wrong checksum is flagged, not silently accepted`() {
        val bad = AsBuiltFileParser.parse(xml.replace("006C", "0099"))
        assertEquals(1, bad.checksumFailures)
        assertFalse(bad.checksumOk)
    }

    @Test
    fun `imported block decodes with the same field engine as a live read`() {
        val m = AsBuiltFileParser.parse(xml).module(0x726)!!
        val block = BlockDef(0xDE01, "config", listOf(FieldDef("Setting", byteIndex = 0, mask = 0xFF)))
        val decoded = AsBuilt.decodeBlock(block, m.didBlocks()[0xDE01]!!)
        assertEquals(0x1EL, decoded.fields.single().value)
    }

    @Test
    fun `rejects non-ab input`() {
        assertFailsWith<IllegalArgumentException> { AsBuiltFileParser.parse("not xml") }
        assertFailsWith<IllegalArgumentException> { AsBuiltFileParser.parse("<html><body>nope</body></html>") }
    }
}
