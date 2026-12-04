package com.pathscan.core

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NoiseCaptureTest {

    private fun le16(b: ByteArray, off: Int) = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    private fun le32(b: ByteArray, off: Int) =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    @Test
    fun `wav header is a valid mono 16-bit RIFF with correct sizes`() {
        val samples = shortArrayOf(0, 1000, -1000, 32767, -32768)
        val wav = Wav.encodePcm16(samples, sampleRate = 48000, channels = 1)
        assertEquals("RIFF", String(wav.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals("WAVE", String(wav.copyOfRange(8, 12), Charsets.US_ASCII))
        assertEquals("fmt ", String(wav.copyOfRange(12, 16), Charsets.US_ASCII))
        assertEquals(1, le16(wav, 20))          // PCM
        assertEquals(1, le16(wav, 22))          // mono
        assertEquals(48000, le32(wav, 24))      // sample rate
        assertEquals(48000 * 2, le32(wav, 28))  // byte rate (mono, 16-bit)
        assertEquals(2, le16(wav, 32))          // block align
        assertEquals(16, le16(wav, 34))         // bits
        assertEquals("data", String(wav.copyOfRange(36, 40), Charsets.US_ASCII))
        assertEquals(samples.size * 2, le32(wav, 40))
        assertEquals(44 + samples.size * 2, wav.size)
        // Little-endian sample round-trip of the last value (-32768 = 0x8000).
        assertEquals(0x00, wav[44 + 8].toInt() and 0xFF)
        assertEquals(0x80, wav[44 + 9].toInt() and 0xFF)
    }

    @Test
    fun `wav rejects bad parameters`() {
        assertFailsWith<IllegalArgumentException> { Wav.encodePcm16(shortArrayOf(1), 0) }
        assertFailsWith<IllegalArgumentException> { Wav.encodePcm16(shortArrayOf(1), 48000, channels = 3) }
    }

    @Test
    fun `capture log writes sorted long-format csv and rejects unknown channels`() {
        val log = CaptureLog(startEpochMs = 1_000_000L)
        log.defineChannel(CaptureChannel(NoiseSignals.RPM, "rpm", "engine", "OBD PID 010C"))
        log.defineChannel(CaptureChannel(NoiseSignals.WHEEL_FL, "km/h", "wheel_speed", "CAN 0x215"))
        // Added out of order; CSV must come back time-sorted.
        log.add(NoiseSignals.RPM, 0.20, 1500.0)
        log.add(NoiseSignals.WHEEL_FL, 0.05, 42.5)
        log.add(NoiseSignals.RPM, 0.00, 1490.0)
        assertFailsWith<IllegalArgumentException> { log.add("nope", 0.1, 1.0) }

        val csv = log.toCsv().trim().lines()
        assertEquals("t_s,channel,value", csv[0])
        assertEquals("0.0000,rpm,1490", csv[1])
        assertEquals("0.0500,wheel_fl,42.5", csv[2])
        assertEquals("0.2000,rpm,1500", csv[3])
        assertEquals(2, log.countFor(NoiseSignals.RPM))
        assertEquals(0.0, log.firstTime())
        assertEquals(0.20, log.lastTime())
    }

    @Test
    fun `manifest json escapes and lists channels, and parses back`() {
        val chans = listOf(
            CaptureChannel(NoiseSignals.RPM, "rpm", "engine", "OBD PID 010C"),
            CaptureChannel(NoiseSignals.STEERING_ANGLE, "deg", "steering", "CAN 0x076 \"SteeringAngle\""),
        )
        val m = CaptureManifest(
            appVersion = "0.3", createdEpochMs = 1_700_000_000_000L, vehicle = "2013 Ford Edge",
            vin = null, protocol = "CAN 11-bit 500k", dbc = "ford_cgea1_2_bodycan_2011.dbc",
            audioFile = "audio.wav", audioSampleRate = 48000, audioChannels = 1,
            durationSeconds = 123.456, channels = chans, notes = "hum at 40mph\nline2", files = listOf("audio.wav", "channels.csv"),
        )
        val json = m.toJson()
        assertContains(json, "\"schema\": \"pathscan.noise-capture/1\"")
        assertContains(json, "\"vin\": null")
        assertContains(json, "\"createdIso\": \"2023-11-14T22:13:20Z\"")
        assertContains(json, "\\\"SteeringAngle\\\"")   // embedded quotes escaped
        assertContains(json, "hum at 40mph\\nline2")     // newline escaped
        assertContains(json, "\"key\": \"steering_angle\"")
    }

    @Test
    fun `manifest records the pass-filter id set in hex, and omits it when unfiltered`() {
        fun manifest(ids: List<Int>?) = CaptureManifest(
            appVersion = "0.3", createdEpochMs = 0L, vehicle = null, vin = null, protocol = null,
            dbc = null, audioFile = "audio.wav", audioSampleRate = 48000, audioChannels = 1,
            durationSeconds = 1.0, channels = emptyList(), notes = null, files = listOf("audio.wav"),
            filteredIds = ids,
        ).toJson()
        assertContains(manifest(listOf(0x215, 0x76)), "\"filteredIds\": [\"0x215\", \"0x076\"]")
        kotlin.test.assertFalse(manifest(null).contains("filteredIds"))
    }

    @Test
    fun `zip bundle round-trips its entries`() {
        val audio = Wav.encodePcm16(ShortArray(100) { (it % 7).toShort() }, 48000)
        val csv = "t_s,channel,value\n0.0000,rpm,1490\n".toByteArray()
        val manifest = "{}".toByteArray()
        val bytes = CaptureBundle.zip(listOf("audio.wav" to audio, "channels.csv" to csv, "manifest.json" to manifest))

        val got = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                got[e.name] = zin.readBytes()
            }
        }
        assertEquals(listOf("audio.wav", "channels.csv", "manifest.json"), got.keys.toList())
        assertTrue(got["audio.wav"]!!.contentEquals(audio))
        assertEquals("t_s,channel,value\n0.0000,rpm,1490\n", String(got["channels.csv"]!!))
    }

    @Test
    fun `signal matcher maps wheel-speed and steering names across styles`() {
        fun c(n: String) = NoiseSignals.channelFor(n)
        assertEquals(NoiseSignals.WHEEL_FL, c("WheelSpeed_FL"))
        assertEquals(NoiseSignals.WHEEL_FR, c("WheelSpeed_FR"))
        assertEquals(NoiseSignals.WHEEL_RL, c("WheelSpeed_RL"))
        assertEquals(NoiseSignals.WHEEL_RR, c("WheelSpeed_RR"))
        // Abbreviated and reordered corner tokens.
        assertEquals(NoiseSignals.WHEEL_FL, c("WhlSpd_LF"))
        assertEquals(NoiseSignals.WHEEL_RR, c("Whl_Spd_RR"))
        // Spelled-out corners.
        assertEquals(NoiseSignals.WHEEL_FL, c("WheelSpeedFrontLeft"))
        assertEquals(NoiseSignals.WHEEL_RL, c("Wheel_Speed_Rear_Left"))
        // Steering angle, not rate/speed, even though it contains "wheel".
        assertEquals(NoiseSignals.STEERING_ANGLE, c("SteeringWheelAngle"))
        assertEquals(NoiseSignals.STEERING_ANGLE, c("Steering_Angle"))
        assertNull(c("SteeringAngleRate"))
        assertNull(c("SteeringAngleSpeed"))
        // Non-matches for the wheel/steering matcher.
        assertNull(c("FuelRailPressure"))
        assertNull(c("EngineRPM"))
        assertNull(c("WheelTorque"))        // wheelish but no corner
        assertNull(c("VehicleSpeed"))
    }

    @Test
    fun `channelForAny also maps engine rpm and vehicle speed, but a wheel wins over generic speed`() {
        fun a(n: String) = NoiseSignals.channelForAny(n)
        assertEquals(NoiseSignals.RPM, a("EngineRPM"))
        assertEquals(NoiseSignals.RPM, a("Engine_Speed"))
        assertEquals(NoiseSignals.VEHICLE_SPEED, a("VehicleSpeed"))
        assertEquals(NoiseSignals.VEHICLE_SPEED, a("VehSpd"))
        assertEquals(NoiseSignals.VEHICLE_SPEED, a("Speed"))
        // A per-wheel speed must still map to its corner, not to vehicle speed.
        assertEquals(NoiseSignals.WHEEL_FR, a("WheelSpeed_FR"))
        assertNull(a("FuelRailPressure"))
    }

    @Test
    fun `nan values serialize as empty cells`() {
        val log = CaptureLog(0L)
        log.defineChannel(CaptureChannel(NoiseSignals.STEERING_ANGLE, "deg", "steering", "CAN"))
        log.add(NoiseSignals.STEERING_ANGLE, 0.0, Double.NaN)
        assertEquals("0.0000,steering_angle,", log.toCsv().trim().lines()[1])
    }
}
