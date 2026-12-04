package com.pathscan.core

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds a self-contained "noise capture" bundle: synchronized cabin audio plus timestamped
 * vehicle data (RPM, speed, per-wheel speed, steering angle, …), zipped for off-device analysis.
 *
 * The app only captures and packages — no DSP happens on the phone. Everything here is pure JVM
 * (no Android dependencies) so the serialization and framing are unit-testable without a device.
 *
 * Time base: every sample's time is **seconds since capture start**, and audio sample 0 is also
 * t = 0. The manifest records the wall-clock epoch of t = 0 so an analyst can line the WAV up with
 * the channel rows exactly.
 */

/** Encodes 16-bit PCM to a canonical little-endian WAV (RIFF) container. */
object Wav {
    fun encodePcm16(samples: ShortArray, sampleRate: Int, channels: Int = 1): ByteArray {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(channels in 1..2) { "channels must be 1 or 2" }
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = samples.size * 2
        val out = ByteArrayOutputStream(44 + dataSize)

        fun str(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun le16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
        fun le32(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF); out.write((v ushr 16) and 0xFF); out.write((v ushr 24) and 0xFF) }

        str("RIFF"); le32(36 + dataSize); str("WAVE")
        str("fmt "); le32(16); le16(1 /* PCM */); le16(channels)
        le32(sampleRate); le32(byteRate); le16(blockAlign); le16(bitsPerSample)
        str("data"); le32(dataSize)
        for (s in samples) { out.write(s.toInt() and 0xFF); out.write((s.toInt() ushr 8) and 0xFF) }
        return out.toByteArray()
    }
}

/**
 * A channel the capture records over time. [key] is the stable machine name used in the CSV
 * (e.g. "wheel_fl"); [role] groups channels for the analyzer ("wheel_speed", "steering", "engine").
 */
data class CaptureChannel(
    val key: String,
    val unit: String,
    val role: String,
    /** Where the value came from, for the manifest: e.g. "OBD PID 010C" or "CAN 0x215 WheelSpeed_FL". */
    val source: String,
)

/**
 * Accumulates timestamped samples for any number of channels and serializes them. Thread-safety is
 * the caller's concern (the app feeds it from one capture coroutine); methods are deterministic.
 */
class CaptureLog(val startEpochMs: Long) {
    private val channels = LinkedHashMap<String, CaptureChannel>()
    private data class Row(val t: Double, val key: String, val value: Double)
    private val rows = ArrayList<Row>()

    fun defineChannel(ch: CaptureChannel) { channels[ch.key] = ch }

    val channelDefs: List<CaptureChannel> get() = channels.values.toList()
    val sampleCount: Int get() = rows.size

    /** Records one reading. [tSeconds] is seconds since capture start; unknown keys are rejected. */
    fun add(key: String, tSeconds: Double, value: Double) {
        require(channels.containsKey(key)) { "undefined channel: $key" }
        rows.add(Row(tSeconds, key, value))
    }

    fun firstTime(): Double? = rows.minByOrNull { it.t }?.t
    fun lastTime(): Double? = rows.maxByOrNull { it.t }?.t
    fun countFor(key: String): Int = rows.count { it.key == key }

    /**
     * Long-format CSV: one row per reading, sorted by time. Long format avoids inventing a common
     * sample grid (the channels run at different rates) and re-parses trivially for analysis.
     */
    fun toCsv(): String = buildString {
        append("t_s,channel,value\n")
        for (r in rows.sortedWith(compareBy({ it.t }, { it.key }))) {
            append("%.4f".format(r.t)); append(','); append(r.key); append(','); append(fmt(r.value)); append('\n')
        }
    }

    private fun fmt(v: Double): String =
        if (v.isNaN()) "" else if (v == Math.rint(v) && kotlin.math.abs(v) < 1e15) "%.0f".format(v)
        else "%.4f".format(v).trimEnd('0').trimEnd('.')
}

/** Metadata written to manifest.json so a capture is self-describing. */
data class CaptureManifest(
    val appVersion: String,
    val createdEpochMs: Long,
    val vehicle: String?,
    val vin: String?,
    val protocol: String?,
    val dbc: String?,
    val audioFile: String,
    val audioSampleRate: Int,
    val audioChannels: Int,
    val durationSeconds: Double,
    val channels: List<CaptureChannel>,
    val notes: String?,
    val files: List<String>,
    /** The CAN identifiers the capture was pass-filtered to, or null if it listened to all. */
    val filteredIds: List<Int>? = null,
) {
    fun toJson(): String = buildString {
        append("{\n")
        append("  \"schema\": \"pathscan.noise-capture/1\",\n")
        append("  \"app\": \"PathScan\",\n")
        field("appVersion", appVersion)
        append("  \"createdEpochMs\": $createdEpochMs,\n")
        append("  \"createdIso\": \"${isoUtc(createdEpochMs)}\",\n")
        fieldNullable("vehicle", vehicle)
        fieldNullable("vin", vin)
        fieldNullable("protocol", protocol)
        fieldNullable("dbc", dbc)
        append("  \"audio\": { \"file\": \"${esc(audioFile)}\", \"format\": \"wav/pcm_s16le\", ")
        append("\"sampleRate\": $audioSampleRate, \"channels\": $audioChannels },\n")
        append("  \"durationSeconds\": ${"%.3f".format(durationSeconds)},\n")
        append("  \"channels\": [\n")
        channels.forEachIndexed { i, c ->
            append("    { \"key\": \"${esc(c.key)}\", \"unit\": \"${esc(c.unit)}\", ")
            append("\"role\": \"${esc(c.role)}\", \"source\": \"${esc(c.source)}\" }")
            append(if (i == channels.lastIndex) "\n" else ",\n")
        }
        append("  ],\n")
        append("  \"files\": [${files.joinToString(", ") { "\"${esc(it)}\"" }}]")
        filteredIds?.let { ids ->
            append(",\n  \"filteredIds\": [${ids.joinToString(", ") { "\"0x%03X\"".format(it) }}]")
        }
        notes?.let { append(",\n  \"notes\": \"${esc(it)}\"") }
        append("\n}\n")
    }

    private fun StringBuilder.field(k: String, v: String) { append("  \"$k\": \"${esc(v)}\",\n") }
    private fun StringBuilder.fieldNullable(k: String, v: String?) {
        if (v == null) append("  \"$k\": null,\n") else append("  \"$k\": \"${esc(v)}\",\n")
    }

    companion object {
        fun esc(s: String): String = buildString {
            for (c in s) when (c) {
                '\\' -> append("\\\\"); '"' -> append("\\\""); '\n' -> append("\\n")
                '\r' -> append("\\r"); '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }

        /** Minimal ISO-8601 UTC without pulling in java.time formatting locale quirks. */
        fun isoUtc(epochMs: Long): String {
            val d = java.util.Date(epochMs)
            val f = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
            f.timeZone = java.util.TimeZone.getTimeZone("UTC")
            return f.format(d)
        }
    }
}

/** Assembles the bundle's files into a single ZIP (deterministic order, no compression surprises). */
object CaptureBundle {
    /** [entries] maps archive filename -> bytes. Returns the ZIP as a byte array. */
    fun zip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                val e = ZipEntry(name)
                e.time = 0L // reproducible: don't leak capture wall-clock into entry metadata
                zip.putNextEntry(e)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}

/**
 * Maps a DBC signal name to the capture channel role it should fill, so wheel-speed and steering
 * signals are picked up automatically from whatever DBC the user loaded, across naming styles
 * (opendbc "WheelSpeed_FL", Ford "WhlSpd_LF", etc.). Returns a channel key or null.
 */
object NoiseSignals {
    /** Canonical channel keys the analyzer looks for. */
    const val RPM = "rpm"
    const val VEHICLE_SPEED = "vehicle_speed"
    const val WHEEL_FL = "wheel_fl"
    const val WHEEL_FR = "wheel_fr"
    const val WHEEL_RL = "wheel_rl"
    const val WHEEL_RR = "wheel_rr"
    const val STEERING_ANGLE = "steering_angle"

    private val norm = Regex("[^a-z]")
    private fun n(s: String) = s.lowercase().replace(norm, "")

    /** Returns the wheel/steering channel a DBC signal maps to, or null. */
    fun channelFor(signalName: String): String? {
        val s = n(signalName) // e.g. "wheelspeedfl", "whlspdlf", "steeringwheelangle"
        if (isSteering(s)) return STEERING_ANGLE
        if (!wheelish(s)) return null
        val corner = corner(s) ?: return null
        return when (corner) {
            "fl" -> WHEEL_FL; "fr" -> WHEEL_FR; "rl" -> WHEEL_RL; "rr" -> WHEEL_RR; else -> null
        }
    }

    /** Full mapping used during capture: wheel/steering first, then engine RPM and vehicle speed. */
    fun channelForAny(signalName: String): String? {
        channelFor(signalName)?.let { return it }
        val s = n(signalName)
        if (isEngineRpm(s)) return RPM
        if (isVehicleSpeed(s)) return VEHICLE_SPEED
        return null
    }

    fun isEngineRpm(normalized: String): Boolean =
        "rpm" in normalized || ("engine" in normalized && ("speed" in normalized || "spd" in normalized))

    /** Vehicle (ground) speed, distinct from a per-wheel speed (which [channelFor] claims first). */
    fun isVehicleSpeed(normalized: String): Boolean {
        if (wheelish(normalized)) return false
        return (("vehicle" in normalized || "veh" in normalized) && ("speed" in normalized || "spd" in normalized)) ||
            normalized == "speed" || normalized == "vehspd" || normalized == "vss"
    }

    private fun isSteering(s: String): Boolean =
        ("steer" in s) && ("angle" in s || "pos" in s) && "rate" !in s && "speed" !in s

    private fun wheelish(s: String): Boolean =
        "wheel" in s || "whl" in s || ("wheelspeed" in s)

    /** Finds the corner token (fl/fr/rl/rr) allowing left/right/front/rear spellings in any order. */
    private fun corner(s: String): String? {
        // Direct two-letter tokens first.
        for (t in listOf("fl", "lf", "fr", "rf", "rl", "lr", "rr")) {
            if (containsToken(s, t)) return when (t) {
                "fl", "lf" -> "fl"; "fr", "rf" -> "fr"; "rl", "lr" -> "rl"; "rr" -> "rr"; else -> null
            }
        }
        val front = "front" in s; val rear = "rear" in s
        val left = "left" in s; val right = "right" in s
        return when {
            front && left -> "fl"; front && right -> "fr"
            rear && left -> "rl"; rear && right -> "rr"
            else -> null
        }
    }

    /** True if [token] appears as a corner marker and not as an incidental substring run. */
    private fun containsToken(s: String, token: String): Boolean {
        var from = 0
        while (true) {
            val i = s.indexOf(token, from)
            if (i < 0) return false
            val before = if (i == 0) ' ' else s[i - 1]
            val after = if (i + token.length >= s.length) ' ' else s[i + token.length]
            // Accept when the pair is bounded by non-letters in the normalized string, or sits at an
            // edge — in a fully-letters normalized name, require it to be the trailing marker.
            if (!before.isLetter() || !after.isLetter() || i + token.length == s.length) return true
            from = i + 1
        }
    }
}
