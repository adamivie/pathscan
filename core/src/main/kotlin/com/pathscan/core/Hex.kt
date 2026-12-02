package com.pathscan.core

/** Small helpers for the hex text the ELM327 speaks. */
object Hex {
    fun byte(value: Int): String = "%02X".format(value and 0xFF)

    fun bytes(values: IntArray, separator: String = " "): String =
        values.joinToString(separator) { byte(it) }

    fun isHexByteToken(token: String): Boolean =
        token.length == 2 && token.all { it.isHexDigitChar() }

    /** Parses "18 02 FF 00" or "1802FF00" into bytes. Throws on odd length or non-hex input. */
    fun parse(text: String): IntArray {
        val compact = text.filterNot { it.isWhitespace() }
        require(compact.isNotEmpty()) { "empty hex string" }
        require(compact.length % 2 == 0) { "odd number of hex digits in \"$text\"" }
        require(compact.all { it.isHexDigitChar() }) { "non-hex characters in \"$text\"" }
        return IntArray(compact.length / 2) { i -> compact.substring(i * 2, i * 2 + 2).toInt(16) }
    }

    private fun Char.isHexDigitChar(): Boolean =
        this in '0'..'9' || this in 'A'..'F' || this in 'a'..'f'
}
