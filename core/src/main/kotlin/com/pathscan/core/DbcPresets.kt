package com.pathscan.core

/**
 * DBC files bundled with the app for one-tap loading in the CAN monitor, so the owner does not
 * have to track files down. Sourced from comma.ai's opendbc (MIT licensed; see
 * THIRD_PARTY_NOTICES). These are reverse-engineered and partial — decoded signals are correct,
 * unmapped messages stay raw — and bit positions can vary by exact model/year, so a known value
 * should be sanity-checked before the rest is trusted.
 */
object DbcPresets {
    data class Preset(
        val id: String,
        val label: String,
        val note: String,
        /** The bus this DBC describes, so the UI can hint which bus to monitor. */
        val bus: CanBus,
        val resource: String,
    )

    val all: List<Preset> = listOf(
        Preset(
            "ford_cgea12_pt", "Ford 2011–2014 · powertrain",
            "CGEA1.2 high-speed CAN (pins 6/14). Edge/Fusion/Focus-era Fords. Includes PATS broadcast messages.",
            CanBus.HS, "/dbc/ford_cgea1_2_ptcan_2011.dbc",
        ),
        Preset(
            "ford_cgea12_body", "Ford 2011–2014 · body",
            "CGEA1.2 medium-speed CAN (pins 3/11).",
            CanBus.MS, "/dbc/ford_cgea1_2_bodycan_2011.dbc",
        ),
        Preset(
            "nissan_xterra", "Nissan 2005–2012 · HS-CAN",
            "Xterra/Frontier/Pathfinder-era (F-Alpha) high-speed CAN. Small and partial.",
            CanBus.HS, "/dbc/nissan_xterra_2011.dbc",
        ),
    )

    fun find(id: String): Preset? = all.firstOrNull { it.id == id }

    /** The raw DBC text for a preset, or null if the id is unknown or the resource is missing. */
    fun text(id: String): String? {
        val p = find(id) ?: return null
        return DbcPresets::class.java.getResourceAsStream(p.resource)
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
    }
}
