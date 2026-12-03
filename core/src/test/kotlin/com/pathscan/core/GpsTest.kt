package com.pathscan.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class GpsTest {
    @Test
    fun `signed degrees with minutes decode, west negative, hemisphere flags ignored`() {
        // Signed degrees carry the sign; the GpsHsph* flags are a 2-bit enum (value 2 here), not a
        // sign bit, and must NOT flip the result — the bug this guards against mirrored a real fix
        // into the wrong hemisphere. Generic coordinates (not a real location).
        val nav1 = mapOf(
            "GPS_Latitude_Degrees" to 12.0, "GPS_Latitude_Minutes" to 30.0, "GPS_Latitude_Min_dec" to 0.0,
            "GpsHsphLattSth_D_Actl" to 2.0,
            "GPS_Longitude_Degrees" to -45.0, "GPS_Longitude_Minutes" to 15.0, "GPS_Longitude_Min_dec" to 0.0,
            "GpsHsphLongEast_D_Actl" to 2.0,
        )
        val fix = Gps.combine(nav1, null)!!
        assertEquals(12.5, fix.latitude!!, 0.00001)
        assertEquals(-45.25, fix.longitude!!, 0.00001)
        assertTrue(fix.hasPosition)
    }

    @Test
    fun `signed degrees set the hemisphere (negative is south or west)`() {
        val nav1 = mapOf(
            "GPS_Latitude_Degrees" to -33.0, "GPS_Latitude_Minutes" to 30.0, "GPS_Latitude_Min_dec" to 0.0,
            "GPS_Longitude_Degrees" to 151.0, "GPS_Longitude_Minutes" to 12.0, "GPS_Longitude_Min_dec" to 0.0,
        )
        val fix = Gps.combine(nav1, null)!!
        assertEquals(-33.5, fix.latitude!!, 0.001)
        assertEquals(151.2, fix.longitude!!, 0.001)
    }

    @Test
    fun `nav2 yields compass, pdop, fault and utc`() {
        val nav2 = mapOf(
            "GPS_Compass_direction" to 4.0, "GPS_Pdop" to 2.4, "Gps_B_Falt" to 0.0,
            "GpsUtcYr_No_Actl" to 26.0, "GpsUtcMnth_No_Actl" to 12.0, "GpsUtcDay_No_Actl" to 3.0,
            "GPS_UTC_hours" to 1.0, "GPS_UTC_minutes" to 5.0, "GPS_UTC_seconds" to 9.0,
        )
        val fix = Gps.combine(null, nav2)!!
        assertEquals("E", fix.compass)
        assertEquals(2.4, fix.pdop!!, 0.001)
        assertFalse(fix.fault)
        assertEquals("2026-12-03 01:05:09Z", fix.utc)
        assertNull(fix.latitude)
    }

    @Test
    fun `no messages means no fix`() {
        assertNull(Gps.combine(null, null))
    }
}
