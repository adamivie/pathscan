package com.pathscan.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Timestamped record of everything sent to and received from the adapter, plus notes from the
 * higher layers. This is the main tool for working out what an unknown module is doing, so it is
 * kept verbatim and can be exported from the app.
 */
class ProtocolLog(
    private val maxEntries: Int = 20_000,
    private val clock: () -> Instant = Instant::now,
) {
    enum class Kind(val tag: String) { TX(">>"), RX("<<"), INFO("--"), WARN("!!"), ERROR("XX") }

    data class Entry(val time: Instant, val kind: Kind, val text: String)

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    fun tx(text: String) = add(Kind.TX, text)
    fun rx(text: String) = add(Kind.RX, text)
    fun info(text: String) = add(Kind.INFO, text)
    fun warn(text: String) = add(Kind.WARN, text)
    fun error(text: String) = add(Kind.ERROR, text)

    fun clear() = _entries.update { emptyList() }

    private fun add(kind: Kind, text: String) {
        val entry = Entry(clock(), kind, text)
        _entries.update { current ->
            val next = if (current.size >= maxEntries) current.drop(current.size - maxEntries + 1) else current
            next + entry
        }
    }

    fun export(header: String = ""): String = buildString {
        if (header.isNotBlank()) {
            appendLine(header.trimEnd())
            appendLine()
        }
        for (e in _entries.value) appendLine(format(e))
    }

    companion object {
        private val timeFormat: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

        fun format(e: Entry): String =
            "${timeFormat.format(e.time)} ${e.kind.tag} ${e.text.replace("\r", "\\r").replace("\n", "\\n")}"
    }
}
