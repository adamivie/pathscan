package com.pathscan.app

import com.pathscan.core.AsBuilt
import com.pathscan.core.Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AsBuiltDefParserTest {
    @Test
    fun parsesTemplateAndDecodes() {
        val def = AsBuiltDefParser.parse(AsBuiltDefParser.template)
        assertEquals(3, def.modules.size)
        val block = def.modules[0].blocks.single()
        assertEquals(0xDE00, block.did)
        // byte 3 = 0x01 -> "enabled"
        val decoded = AsBuilt.decodeBlock(block, Hex.parse("00 00 00 01"))
        assertEquals("enabled", decoded.fields.single().label)
        assertEquals("Ford", def.modules[0].match.make)
        // The template demonstrates the hvac and pats roles the live/status read-outs look for.
        val roles = def.modules.flatMap { it.blocks }.flatMap { it.fields }.mapNotNull { it.role }.toSet()
        assertTrue("hvac" in roles)
        assertTrue("pats_keys" in roles)
    }

    @Test
    fun rejectsBadJson() {
        assertThrows(AsBuiltDefParser.FormatException::class.java) { AsBuiltDefParser.parse("not json") }
        assertThrows(AsBuiltDefParser.FormatException::class.java) { AsBuiltDefParser.parse("""{"name":"x"}""") }
    }

    @Test
    fun parsesMasksAndValueMaps() {
        val json = """
            {"name":"t","modules":[{"match":{"address":"0x737"},
             "blocks":[{"did":"0xDE01","name":"b","fields":[
               {"name":"two-bit","byte":2,"mask":"0x30","values":{"0":"a","1":"b","2":"c","3":"d"}}]}]}]}
        """.trimIndent()
        val def = AsBuiltDefParser.parse(json)
        assertEquals(0x737, def.modules[0].match.address)
        val b = def.modules[0].blocks.single()
        // byte2 = 0x20 ; mask 0x30 -> (0x20 & 0x30)>>4 = 2 -> "c"
        assertEquals("c", AsBuilt.decodeBlock(b, Hex.parse("00 00 20")).fields.single().label)
    }

    @Test
    fun parsesOdometerRole() {
        val json = """
            {"name":"odo","modules":[{"match":{"name":"Cluster"},
             "blocks":[{"did":"0x404F","name":"Odo","fields":[
               {"name":"Mileage","byte":0,"mask":"0xFFFFFF","width":3,"role":"odometer","unit":"mi","scale":1.0}]}]}]}
        """.trimIndent()
        val def = AsBuiltDefParser.parse(json)
        val f = def.modules[0].blocks[0].fields[0]
        assertEquals("odometer", f.role)
        assertEquals("mi", f.unit)
        assertEquals(1.0, f.scale, 0.0)
        // 0x01E240 = 123456 -> extract
        assertEquals(123456L, com.pathscan.core.AsBuilt.extract(com.pathscan.core.Hex.parse("01 E2 40"), f))
    }
}
