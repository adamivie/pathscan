package com.pathscan.core

import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Parser for Ford's official "As-Built" data file (`<VIN>.ab`), downloaded free per-VIN from
 * motorcraftservice.com. This is the authoritative factory configuration straight from Ford — a
 * better source than community tables — and PathScan decodes it with the same field definitions
 * used for live as-built reads.
 *
 * Format (XML): AS_BUILT_DATA > VEHICLE[@VIN] > {F-code part numbers, (BCE|PCM|…)_MODULE} , each
 * module holding DATA rows labelled "AAA-BB-CC" (module address, block, row — block/row decimal).
 * Each DATA row is a list of 2-byte CODE words; the final byte of the row is a checksum, the rest
 * is configuration data. A block's bytes are its rows' data concatenated in row order, and block N
 * maps to UDS DID 0xDE00+(N-1), so the existing [AsBuilt] field decoder applies unchanged.
 *
 * Read-only: this parses a file; it performs no vehicle communication.
 */
data class AsBuiltModule(val address: Int, val blocks: Map<Int, IntArray>) {
    /** Block number -> UDS DID (0xDE00-based), for the field-decode engine. */
    fun didBlocks(): Map<Int, IntArray> = blocks.entries.associate { (block, bytes) -> (0xDE00 + (block - 1)) to bytes }
}

data class AsBuiltFile(
    val vin: String?,
    val modules: List<AsBuiltModule>,
    /** F-code part numbers (e.g. "F113" -> "JX7T-14C689-AE"), in file order. */
    val partNumbers: List<Pair<String, String>>,
    val rowsParsed: Int,
    val checksumFailures: Int,
) {
    val checksumOk: Boolean get() = rowsParsed > 0 && checksumFailures == 0
    fun module(address: Int): AsBuiltModule? = modules.firstOrNull { it.address == address }
}

object AsBuiltFileParser {
    private data class Row(val module: Int, val block: Int, val row: Int, val data: IntArray, val checksumOk: Boolean)

    /** Parses a Ford `.ab` XML string. Throws IllegalArgumentException if it is not a usable .ab. */
    fun parse(xml: String): AsBuiltFile {
        val doc = try {
            val factory = DocumentBuilderFactory.newInstance()
            // Best-effort XXE hardening: not every platform (e.g. Android) supports every feature,
            // so ignore the ones that aren't available rather than failing to parse.
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { factory.isExpandEntityReferences = false }
            runCatching { factory.isXIncludeAware = false }
            factory.newDocumentBuilder().parse(xml.byteInputStream(Charsets.UTF_8))
        } catch (e: Exception) {
            throw IllegalArgumentException("Not a readable .ab XML file: ${e.message}")
        }
        val vehicle = doc.getElementsByTagName("VEHICLE").item(0) as? Element
            ?: throw IllegalArgumentException("No <VEHICLE> element — is this a Ford .ab file?")
        // VIN is a <VIN> child element in real Ford files (and an attribute in some tools' exports).
        val vin = (vehicle.getAttribute("VIN").ifBlank { null }
            ?: (vehicle.getElementsByTagName("VIN").item(0) as? Element)?.textContent?.trim())
            ?.ifBlank { null }

        val partNumbers = ArrayList<Pair<String, String>>()
        val rows = ArrayList<Row>()
        val children = vehicle.childNodes
        for (i in 0 until children.length) {
            val el = children.item(i) as? Element ?: continue
            val tag = el.tagName
            when {
                // F-code part numbers, e.g. <F113>JX7T-14C689-AE</F113>.
                tag.matches(Regex("F\\d+")) -> el.textContent?.trim()?.takeIf { it.isNotBlank() }?.let { partNumbers += tag to it }
                // A module block holder (BCE_MODULE, PCM_MODULE, …).
                tag.endsWith("_MODULE") -> rows += parseModule(el)
            }
        }
        if (rows.isEmpty() && partNumbers.isEmpty()) {
            throw IllegalArgumentException("No module data found — is this a Ford .ab file?")
        }

        // Group rows by (module, block); concatenate each block's rows' data in row order.
        val byModule = rows.groupBy { it.module }
        val modules = byModule.map { (addr, modRows) ->
            val blocks = modRows.groupBy { it.block }.mapValues { (_, blockRows) ->
                blockRows.sortedBy { it.row }.flatMap { it.data.toList() }.toIntArray()
            }
            AsBuiltModule(addr, blocks.toSortedMap())
        }.sortedBy { it.address }

        return AsBuiltFile(vin, modules, partNumbers, rows.size, rows.count { !it.checksumOk })
    }

    private fun parseModule(moduleEl: Element): List<Row> {
        val out = ArrayList<Row>()
        val data = moduleEl.getElementsByTagName("DATA")
        for (i in 0 until data.length) {
            val dataEl = data.item(i) as? Element ?: continue
            parseRow(dataEl)?.let { out += it }
        }
        return out
    }

    private fun parseRow(dataEl: Element): Row? {
        val label = dataEl.getAttribute("LABEL").ifBlank { return null }
        val parts = label.split('-')
        if (parts.size < 3) return null
        val module = parts[0].toIntOrNull(16) ?: return null
        // The block/row digits index the blocks in decimal, but in the checksum they are BCD bytes:
        // block "42" contributes 0x42, "10" contributes 0x10 (verified against real Ford as-built).
        val blockIndex = parts[1].toIntOrNull() ?: return null
        val rowIndex = parts[2].toIntOrNull() ?: return null
        val blockByte = parts[1].toIntOrNull(16) ?: return null
        val rowByte = parts[2].toIntOrNull(16) ?: return null

        val codes = dataEl.getElementsByTagName("CODE")
        val bytes = ArrayList<Int>()
        for (j in 0 until codes.length) {
            val word = codes.item(j).textContent?.trim() ?: continue
            // Each CODE is up to 4 hex digits = up to 2 bytes.
            word.chunked(2).forEach { b -> b.toIntOrNull(16)?.let { bytes += it } }
        }
        if (bytes.isEmpty()) return null
        val stored = bytes.last()            // last byte of the row is the checksum
        val payload = bytes.dropLast(1).toIntArray()
        val computed = checksum(module, blockByte, rowByte, payload)
        return Row(module, blockIndex, rowIndex, payload, checksumOk = computed == stored)
    }

    /**
     * Ford row checksum: (rowByte + blockByte + addrLow + addrHigh + sum(data)) & 0xFF, where
     * blockByte/rowByte are the BCD bytes of the block/row labels (block "42" -> 0x42).
     */
    fun checksum(module: Int, blockByte: Int, rowByte: Int, data: IntArray): Int {
        val addrLow = module and 0xFF          // "726" -> 0x26
        val addrHigh = (module shr 8) and 0xFF // "726" -> 0x07
        var sum = rowByte + blockByte + addrLow + addrHigh
        for (b in data) sum += b
        return sum and 0xFF
    }
}
