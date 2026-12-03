package com.pathscan.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AsBuiltFileTest {
    // Placeholder VIN (not a real vehicle). Real Ford files put the VIN in a <VIN> child element.
    // Valid rows: the final byte of each row is the Ford checksum; block/row are BCD bytes.
    // 726-01-01 data 01 02 03 04 05 -> (1+1+0x26+0x07+1+2+3+4+5)=0x3E
    // 726-02-01 data 1E 1E 00 00 00 -> (1+2+0x26+0x07+0x1E+0x1E)=0x6C
    // 726-10-01 data 00 00 00 14    -> block byte 0x10: (1+0x10+0x26+0x07+0x14)=0x52
    private val xml = """
        <AS_BUILT_DATA>
        <VEHICLE>
        <VIN>1FATEST0000000000</VIN>
        <NODEID>0726</NODEID>
        <F113>XXXX-14C689-XX</F113>
        <BCE_MODULE>
        <DATA LABEL="726-01-01"><CODE>0102</CODE><CODE>0304</CODE><CODE>053E</CODE></DATA>
        <DATA LABEL="726-02-01"><CODE>1E1E</CODE><CODE>0000</CODE><CODE>006C</CODE></DATA>
        <DATA LABEL="726-10-01"><CODE>0000</CODE><CODE>0014</CODE><CODE>52</CODE></DATA>
        </BCE_MODULE>
        </VEHICLE>
        </AS_BUILT_DATA>
    """.trimIndent()

    @Test
    fun `checksum uses BCD block and row bytes`() {
        // Low blocks (decimal == BCD byte).
        assertEquals(0x6C, AsBuiltFileParser.checksum(0x726, 2, 1, intArrayOf(0x1E, 0x1E, 0, 0, 0)))
        assertEquals(0x3E, AsBuiltFileParser.checksum(0x726, 1, 1, intArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)))
        // Block over 9: "42" is byte 0x42, not decimal 42 (real-data-derived; the bug this guards).
        assertEquals(0xA3, AsBuiltFileParser.checksum(0x726, 0x42, 0x01, intArrayOf(0x11, 0x22)))
        assertEquals(0x52, AsBuiltFileParser.checksum(0x726, 0x10, 0x01, intArrayOf(0x00, 0x00, 0x00, 0x14)))
    }

    @Test
    fun `parses VIN child, blocks and part numbers with all checksums passing`() {
        val ab = AsBuiltFileParser.parse(xml)
        assertEquals("1FATEST0000000000", ab.vin)
        assertEquals(3, ab.rowsParsed)
        assertEquals(0, ab.checksumFailures)
        assertTrue(ab.checksumOk)
        assertEquals("XXXX-14C689-XX", ab.partNumbers.single { it.first == "F113" }.second)

        val m = ab.module(0x726)!!
        // Row data concatenated per block, checksum byte stripped.
        assertContentEquals(intArrayOf(0x01, 0x02, 0x03, 0x04, 0x05), m.blocks[1])
        assertContentEquals(intArrayOf(0x1E, 0x1E, 0, 0, 0), m.blocks[2])
        assertContentEquals(intArrayOf(0x00, 0x00, 0x00, 0x14), m.blocks[10]) // block 10 indexed in decimal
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
