package com.pathscan.app

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Parses a real NHTSA vPIC answer (saved fixture) the way the app shows it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35]) // SDK 36 needs Java 21; CI runs Java 17
class VinLookupTest {
    @Test
    fun parsesRealNhtsaAnswer() {
        val json = javaClass.getResource("/nhtsa-2013-edge.json")!!.readText()
        val d = VinLookup.parse("2FMDK3JC9DBA42382", json).fields.toMap()
        assertEquals("2013", d["Year"])
        assertEquals("Ford", d["Make"])
        assertEquals("Edge", d["Model"])
        assertEquals("SEL", d["Trim"])
        assertEquals("3.5 L V6", d["Engine"])
        assertEquals("Oakville, Canada", d["Built in"])
    }
}
