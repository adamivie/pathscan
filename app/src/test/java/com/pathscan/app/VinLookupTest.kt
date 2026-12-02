package com.pathscan.app

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Parses a real NHTSA vPIC answer (saved fixture) the way the app shows it. */
@RunWith(RobolectricTestRunner::class)
class VinLookupTest {
    @Test
    fun parsesRealNhtsaAnswer() {
        val json = javaClass.getResource("/nhtsa-2013-edge.json")!!.readText()
        val d = VinLookup.parse("2FMDK3JC1DBA00000", json).fields.toMap()
        assertEquals("2013", d["Year"])
        assertEquals("Ford", d["Make"])
        assertEquals("Edge", d["Model"])
        assertEquals("SEL", d["Trim"])
        assertEquals("3.5 L V6", d["Engine"])
        assertEquals("Oakville, Canada", d["Built in"])
    }
}
