package com.pathscan.core

/**
 * A verified, user-supplied definition for decoding a vehicle's manufacturer "as-built"
 * configuration blocks into plain-language settings.
 *
 * PathScan does NOT ship manufacturer bit meanings: those are reverse-engineered per model and
 * guessing them would be misinformation. Instead the owner imports a definition from a source
 * they trust (e.g. a FORScan as-built export or a checked community table), and this engine
 * applies it. The engine here is pure decoding over raw bytes; it performs no writes and needs no
 * security unlock (as-built blocks are read with UDS 0x22, which is read-only).
 *
 * A field is described the way community tables usually give it: a byte index into the block, a
 * byte width (1-4, big-endian), and an AND-mask. The value is the masked bits shifted down to
 * zero, then mapped to a label when the definition lists one.
 */
data class FieldDef(
    val name: String,
    val byteIndex: Int,
    val mask: Long,
    val width: Int = 1,
    /** Decoded numeric value -> label (e.g. 0 -> "disabled", 1 -> "enabled"). */
    val values: Map<Long, String> = emptyMap(),
    val notes: String? = null,
    /** Optional role, e.g. "odometer", so features can find the field across modules. */
    val role: String? = null,
    /** Unit the decoded value is in ("km" or "mi") when role needs one. */
    val unit: String? = null,
    /** Multiplier from the raw decoded value to [unit] (e.g. 0.1 km per count). */
    val scale: Double = 1.0,
)

data class BlockDef(val did: Int, val name: String, val fields: List<FieldDef>) {
    val didHex: String get() = "%04X".format(did)
}

/** Which modules a set of blocks applies to. Any non-null criterion must match. */
data class ModuleMatch(val make: String? = null, val address: Int? = null, val name: String? = null) {
    fun matches(module: ModuleScanner.Module): Boolean {
        if (make != null && !make.equals(module.make, ignoreCase = true)) return false
        if (address != null && address != module.address) return false
        if (name != null) {
            val moduleName = module.config?.identity?.firstOrNull { it.name == "Module name" }?.decoded
                ?: module.identification
            if (moduleName == null || !moduleName.contains(name, ignoreCase = true)) return false
        }
        return true
    }
}

data class ModuleDef(val match: ModuleMatch, val blocks: List<BlockDef>)

data class AsBuiltDefinition(val name: String, val source: String?, val modules: List<ModuleDef>) {
    /** Blocks that apply to [module], in order. */
    fun blocksFor(module: ModuleScanner.Module): List<BlockDef> =
        modules.filter { it.match.matches(module) }.flatMap { it.blocks }

    /** Every distinct DID that any applicable block reads from [module]. */
    fun didsFor(module: ModuleScanner.Module): List<Int> = blocksFor(module).map { it.did }.distinct()

    /** (block, field) pairs on [module] whose field role is in [roles] (case-insensitive). */
    fun fieldsWithRole(module: ModuleScanner.Module, roles: Set<String>): List<Pair<BlockDef, FieldDef>> {
        val wanted = roles.map { it.lowercase() }.toSet()
        return blocksFor(module).flatMap { b -> b.fields.filter { it.role?.lowercase() in wanted }.map { b to it } }
    }

    /** Modules (from [modules]) that have at least one field in [roles]. */
    fun modulesWithRole(scanned: List<ModuleScanner.Module>, roles: Set<String>): List<ModuleScanner.Module> =
        scanned.filter { fieldsWithRole(it, roles).isNotEmpty() }
}

/** One decoded setting: the field, its raw value, and the label (or the number when unmapped). */
data class DecodedField(val field: FieldDef, val value: Long, val label: String)

data class DecodedBlock(val block: BlockDef, val raw: IntArray, val fields: List<DecodedField>)

object AsBuilt {
    /** Decodes one block's raw bytes against its definition. Fields past the data are skipped. */
    fun decodeBlock(def: BlockDef, raw: IntArray): DecodedBlock {
        val decoded = def.fields.mapNotNull { f ->
            val v = extract(raw, f) ?: return@mapNotNull null
            DecodedField(f, v, f.values[v] ?: v.toString())
        }
        return DecodedBlock(def, raw, decoded)
    }

    /**
     * Returns a copy of [block] with [field]'s bits set to [value]. Only the masked bits change;
     * every other bit is preserved. Throws when the field or value does not fit.
     */
    fun applyField(block: IntArray, field: FieldDef, value: Long): IntArray {
        require(field.width in 1..4) { "field width must be 1-4 bytes" }
        require(field.byteIndex >= 0 && field.byteIndex + field.width <= block.size) { "field does not fit the block" }
        require(field.mask != 0L) { "field has no mask" }
        val shift = java.lang.Long.numberOfTrailingZeros(field.mask)
        require((value shl shift) and field.mask.inv() == 0L) { "value $value does not fit the mask" }
        var word = 0L
        for (i in 0 until field.width) word = (word shl 8) or (block[field.byteIndex + i].toLong() and 0xFF)
        word = (word and field.mask.inv()) or ((value shl shift) and field.mask)
        val out = block.copyOf()
        for (i in 0 until field.width) {
            out[field.byteIndex + field.width - 1 - i] = ((word ushr (i * 8)) and 0xFF).toInt()
        }
        return out
    }

    /** Big-endian masked extraction; null when the field runs past the available bytes. */
    fun extract(raw: IntArray, f: FieldDef): Long? {
        if (f.width < 1 || f.width > 4) return null
        if (f.byteIndex < 0 || f.byteIndex + f.width > raw.size) return null
        if (f.mask == 0L) return null
        var word = 0L
        for (i in 0 until f.width) word = (word shl 8) or (raw[f.byteIndex + i].toLong() and 0xFF)
        val shift = java.lang.Long.numberOfTrailingZeros(f.mask)
        return (word and f.mask) ushr shift
    }
}
