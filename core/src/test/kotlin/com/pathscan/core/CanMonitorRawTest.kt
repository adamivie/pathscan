package com.pathscan.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CanMonitorRawTest {
    @Test
    fun `raw capture records frames and bounds memory by dropping oldest`() {
        val m = CanMonitor()
        m.startRaw(capacity = 3)
        assertTrue(m.recording)
        listOf(
            "3E7 10 20 30 40 00 00 00 00",
            "3E7 11 20 30 40 00 00 00 00",
            "41A 01 02",
            "41A 03 04",
            "430 AA BB",
        ).forEachIndexed { i, line -> m.addLine(line, 1000L + i * 10) }

        assertEquals(3, m.rawCount()) // capacity bounded
        assertEquals(2L, m.rawDropped) // two oldest dropped
        val out = m.exportRaw("header line")
        assertTrue(out.contains("Captured 3 frames"))
        assertTrue(out.contains("dropped"))
        assertTrue(out.contains("430  AA BB")) // newest frame present
        // The first kept frame is the 3rd added (t=1020), so its relative time is zero.
        assertTrue(out.contains("(0.000) 41A  01 02"), "export was:\n$out")
    }

    @Test
    fun `stopRaw keeps what was captured but stops adding`() {
        val m = CanMonitor()
        m.startRaw()
        m.addLine("3E7 01", 1000L)
        m.stopRaw()
        assertFalse(m.recording)
        m.addLine("3E7 02", 1010L) // ignored by the raw buffer
        assertEquals(1, m.rawCount())
    }

    @Test
    fun `clear wipes the capture`() {
        val m = CanMonitor()
        m.startRaw()
        m.addLine("3E7 01", 1000L)
        m.clear()
        assertEquals(0, m.rawCount())
        assertEquals(0L, m.rawDropped)
    }

    @Test
    fun `capture is off by default`() {
        val m = CanMonitor()
        assertFalse(m.recording)
        m.addLine("3E7 01", 1000L)
        assertEquals(0, m.rawCount())
    }
}
