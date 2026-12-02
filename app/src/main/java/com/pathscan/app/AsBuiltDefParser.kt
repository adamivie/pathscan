package com.pathscan.app

import com.pathscan.core.AsBuiltDefinition
import com.pathscan.core.BlockDef
import com.pathscan.core.FieldDef
import com.pathscan.core.ModuleDef
import com.pathscan.core.ModuleMatch
import org.json.JSONObject

/**
 * Parses a user-imported as-built definition (JSON). The schema mirrors how community tables are
 * written: modules matched by make/address/name, each with blocks (a DID) and fields (byte, mask,
 * optional value labels). Nothing here is bundled Ford data; the file comes from the owner.
 */
object AsBuiltDefParser {
    class FormatException(message: String) : IllegalArgumentException(message)

    fun parse(json: String): AsBuiltDefinition {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            throw FormatException("Not valid JSON: ${e.message}")
        }
        val name = root.optString("name").ifBlank { "Imported definition" }
        val source = root.optString("source").ifBlank { null }
        val modulesJson = root.optJSONArray("modules") ?: throw FormatException("Missing \"modules\" list")
        val modules = (0 until modulesJson.length()).map { i ->
            val mo = modulesJson.getJSONObject(i)
            val match = mo.optJSONObject("match") ?: JSONObject()
            val blocksJson = mo.optJSONArray("blocks") ?: throw FormatException("Module ${i + 1} has no \"blocks\"")
            ModuleDef(
                match = ModuleMatch(
                    make = match.optString("make").ifBlank { null },
                    address = match.optString("address").ifBlank { null }?.let { parseInt(it) },
                    name = match.optString("name").ifBlank { null },
                ),
                blocks = (0 until blocksJson.length()).map { parseBlock(blocksJson.getJSONObject(it)) },
            )
        }
        if (modules.isEmpty()) throw FormatException("No modules in the definition")
        return AsBuiltDefinition(name, source, modules)
    }

    private fun parseBlock(o: JSONObject): BlockDef {
        val did = o.optString("did").ifBlank { null }?.let { parseInt(it) }
            ?: throw FormatException("A block is missing its \"did\"")
        val fieldsJson = o.optJSONArray("fields") ?: throw FormatException("Block ${"%04X".format(did)} has no \"fields\"")
        val fields = (0 until fieldsJson.length()).map { i ->
            val f = fieldsJson.getJSONObject(i)
            val values = HashMap<Long, String>()
            f.optJSONObject("values")?.let { vo ->
                vo.keys().forEach { k -> k.toLongOrNull()?.let { values[it] = vo.getString(k) } }
            }
            FieldDef(
                name = f.optString("name").ifBlank { "field ${i + 1}" },
                byteIndex = f.optInt("byte", 0),
                mask = f.optString("mask").ifBlank { "0xFF" }.let { parseLong(it) },
                width = f.optInt("width", 1),
                values = values,
                notes = f.optString("notes").ifBlank { null },
                role = f.optString("role").ifBlank { null },
                unit = f.optString("unit").ifBlank { null },
                scale = if (f.has("scale")) f.optDouble("scale", 1.0) else 1.0,
            )
        }
        return BlockDef(did, o.optString("name").ifBlank { "Block ${"%04X".format(did)}" }, fields)
    }

    private fun parseInt(s: String): Int = parseLong(s).toInt()

    private fun parseLong(s: String): Long {
        val t = s.trim()
        return try {
            if (t.startsWith("0x", true)) t.substring(2).toLong(16) else t.toLong()
        } catch (e: Exception) {
            throw FormatException("Not a number: \"$s\"")
        }
    }

    /** A small, clearly-labelled example so people can see the format. Not real Ford data. */
    val template: String = """
        {
          "name": "Example definition (replace with a verified table)",
          "source": "where you got the bit meanings",
          "modules": [
            {
              "match": { "make": "Ford", "name": "RCM" },
              "blocks": [
                {
                  "did": "0xDE00",
                  "name": "Example config block",
                  "fields": [
                    { "name": "Example setting", "byte": 3, "mask": "0x01",
                      "values": { "0": "disabled", "1": "enabled" },
                      "notes": "Replace byte/mask/values with verified data for your module" }
                  ]
                }
              ]
            },
            {
              "match": { "name": "HVAC" },
              "blocks": [
                {
                  "did": "0xD150",
                  "name": "Climate live",
                  "fields": [
                    { "name": "Cabin temperature", "byte": 0, "mask": "0xFF",
                      "role": "hvac", "unit": "C", "scale": 0.5,
                      "notes": "role 'hvac' shows this on the HVAC tab, read live (0x22). Use verified byte/scale." },
                    { "name": "Blower level", "byte": 1, "mask": "0x0F", "role": "hvac" }
                  ]
                }
              ]
            },
            {
              "match": { "name": "BCM" },
              "blocks": [
                {
                  "did": "0xD100",
                  "name": "Immobilizer status",
                  "fields": [
                    { "name": "Keys programmed", "byte": 0, "mask": "0xFF", "role": "pats_keys",
                      "notes": "role 'pats_keys'/'pats_status' shows on the PATS tab (read-only). Replace with verified data." },
                    { "name": "PATS state", "byte": 1, "mask": "0x01", "role": "pats_status",
                      "values": { "0": "not armed", "1": "armed" } }
                  ]
                }
              ]
            }
          ]
        }
    """.trimIndent()
}
