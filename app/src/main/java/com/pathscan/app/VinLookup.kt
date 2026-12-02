package com.pathscan.app

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** NHTSA's public vehicle decoder (vPIC). Sends only the VIN. */
object VinLookup {
    private const val ENDPOINT = "https://vpic.nhtsa.dot.gov/api/vehicles/DecodeVinValues/"

    /** Blocking; call from an IO thread. */
    fun nhtsa(vin: String): ScannerController.VehicleDetails {
        require(vin.length == 17 && vin.all { it.isLetterOrDigit() }) { "not a valid VIN" }
        val conn = URL("$ENDPOINT$vin?format=json").openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("Accept", "application/json")
        try {
            if (conn.responseCode != 200) throw IOException("NHTSA answered HTTP ${conn.responseCode}")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return parse(vin, body)
        } finally {
            conn.disconnect()
        }
    }

    fun parse(vin: String, json: String): ScannerController.VehicleDetails {
        val r = JSONObject(json).getJSONArray("Results").getJSONObject(0)
        fun f(key: String): String? = r.optString(key).trim().takeIf { it.isNotEmpty() && it != "Not Applicable" }
        val engine = listOfNotNull(
            f("DisplacementL")?.let { d -> "%.1f L".format(d.toDoubleOrNull() ?: return@let d) },
            f("EngineCylinders")?.let { c -> if (c == "6" || c == "8" || c == "10" || c == "12") "V$c" else "$c-cyl" },
            f("EngineModel"),
        ).joinToString(" ").ifBlank { null }
        val fields = listOfNotNull(
            f("ModelYear")?.let { "Year" to it },
            f("Make")?.let { "Make" to it.lowercase().replaceFirstChar(Char::uppercase) },
            f("Model")?.let { "Model" to it },
            f("Trim")?.let { "Trim" to it },
            f("Series")?.let { "Series" to it },
            engine?.let { "Engine" to it },
            f("FuelTypePrimary")?.let { "Fuel" to it },
            f("DriveType")?.let { "Drive" to it },
            f("TransmissionStyle")?.let { "Transmission" to it },
            f("BodyClass")?.let { "Body" to it },
            listOfNotNull(f("PlantCity"), f("PlantCountry")).joinToString(", ").ifBlank { null }?.let { "Built in" to it.lowercase().split(" ").joinToString(" ") { w -> w.replaceFirstChar(Char::uppercase) } },
        )
        val code = f("ErrorCode")
        if (fields.isEmpty()) throw IOException("NHTSA could not decode this VIN" + (f("ErrorText")?.let { ": $it" } ?: ""))
        return ScannerController.VehicleDetails(vin, fields + if (code != null && code != "0") listOf("Note" to (f("ErrorText") ?: "decoded with warnings")) else emptyList())
    }
}
