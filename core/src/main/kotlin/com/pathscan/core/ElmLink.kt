package com.pathscan.core

import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Errors the ELM327/STN reports in place of data. */
enum class ElmError(val description: String) {
    NO_DATA("No response from the vehicle"),
    UNABLE_TO_CONNECT("Adapter could not find a supported protocol"),
    BUS_INIT("Bus initialisation failed (module did not answer the wake-up)"),
    CAN_ERROR("CAN bus error (no CAN bus on the connector, or wrong speed)"),
    BUS_ERROR("Bus error"),
    BUS_BUSY("Bus busy"),
    DATA_ERROR("Corrupt response (checksum/framing)"),
    BUFFER_FULL("Adapter buffer full"),
    STOPPED("Request was interrupted"),
    UNKNOWN_COMMAND("Adapter did not understand the command"),
    LOW_VOLTAGE("Adapter reset on low voltage"),
    INTERNAL("Adapter internal error"),
}

/** One request/response exchange, already split into non-empty lines with noise removed. */
data class ElmReply(
    val command: String,
    val lines: List<String>,
    val error: ElmError?,
    /** Frames the adapter marked as corrupt and that were dropped. */
    val corruptFrames: Int = 0,
) {
    val ok: Boolean get() = error == null
    val text: String get() = lines.joinToString(" | ")
}

class ElmTimeoutException(command: String, timeoutMs: Long) :
    IOException("No prompt from adapter within ${timeoutMs}ms after \"$command\"")

class AdapterDisconnectedException(cause: Throwable?) : IOException("Adapter connection lost", cause)

/**
 * Line protocol to an ELM327-compatible adapter (the OBDLink MX+ uses an STN chip that speaks it).
 *
 * Every command is written as text + CR, and the adapter answers with lines ending in a '>'
 * prompt. A dedicated reader coroutine drains the transport into a channel so that waiting for
 * the prompt can time out cleanly even though Bluetooth reads block.
 */
class ElmLink(
    private val transport: Transport,
    val log: ProtocolLog,
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Called once if the stream ends or fails on its own (not after [close]). */
    private val onLost: (() -> Unit)? = null,
) {
    private val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    private val mutex = Mutex()
    private val io = ioDispatcher

    @Volatile
    var closed: Boolean = false
        private set

    private val readerJob: Job = scope.launch(ioDispatcher) {
        val buffer = ByteArray(1024)
        try {
            while (isActive) {
                val n = transport.read(buffer)
                if (n < 0) break
                if (n > 0) incoming.trySend(buffer.copyOf(n))
            }
            incoming.close(AdapterDisconnectedException(null))
            if (!closed) onLost?.invoke()
        } catch (e: Exception) {
            incoming.close(AdapterDisconnectedException(e))
            if (!closed && e !is kotlinx.coroutines.CancellationException) onLost?.invoke()
        }
    }

    /** Sends an AT command (e.g. "E0", "SH 81 10 F1"); the "AT" prefix is added. */
    suspend fun at(command: String, timeoutMs: Long = 2_000): ElmReply {
        CommandPolicy.checkAt(command)
        return exchange("AT" + command.filterNot { it.isWhitespace() }, timeoutMs)
    }

    /** Sends an STN extension command (e.g. "DI"); the "ST" prefix is added. */
    suspend fun st(command: String, timeoutMs: Long = 2_000): ElmReply {
        CommandPolicy.checkSt(command)
        return exchange("ST" + command.filterNot { it.isWhitespace() }, timeoutMs)
    }

    /** Sends a diagnostic request to the vehicle. Refused by [CommandPolicy] unless read-only. */
    /**
     * [expectedResponses] (1-15) is appended as the ELM327 response-count hint: the adapter
     * returns as soon as that many replies arrived instead of waiting out its timeout, which
     * roughly halves the time per live-data request when the answering ECUs are known.
     */
    suspend fun request(
        payload: IntArray,
        timeoutMs: Long = 5_000,
        allowClear: Boolean = false,
        expectedResponses: Int? = null,
        allowWrite: Boolean = false,
    ): ElmReply {
        try {
            CommandPolicy.checkRequest(payload, allowClear, allowWrite)
        } catch (v: CommandPolicy.Violation) {
            log.error(v.message ?: "refused")
            throw v
        }
        val hint = expectedResponses?.takeIf { it in 1..15 }?.let { "%X".format(it) } ?: ""
        return exchange(Hex.bytes(payload, separator = "") + hint, timeoutMs)
    }

    /**
     * Streams a monitoring command (STM / STMA) line by line until the calling coroutine is
     * cancelled, then stops the adapter (any character stops it; it answers "STOPPED") and waits
     * for the prompt. Frames are not written to the protocol log: they would flood it.
     */
    suspend fun monitor(command: String, onLine: (String) -> Unit) {
        CommandPolicy.checkSt(command)
        val cmd = "ST" + command.filterNot { it.isWhitespace() }
        mutex.withLock {
            if (closed) throw AdapterDisconnectedException(null)
            drainStale()
            log.tx("$cmd (monitoring; frames not logged)")
            try {
                withContext(io) { transport.write((cmd + "\r").toByteArray(Charsets.US_ASCII)) }
            } catch (e: IOException) {
                throw AdapterDisconnectedException(e)
            }
            val pending = StringBuilder()
            try {
                while (true) {
                    val chunk = try {
                        incoming.receive()
                    } catch (e: ClosedReceiveChannelException) {
                        throw AdapterDisconnectedException(e)
                    }
                    val text = String(chunk, Charsets.ISO_8859_1)
                    if (text.contains('>')) {
                        // The adapter left monitoring on its own (count reached, buffer full...).
                        pending.append(text.substringBefore('>'))
                        pending.split('\r', '\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach(onLine)
                        log.info("monitoring ended by the adapter")
                        return@withLock
                    }
                    pending.append(text)
                    var nl = pending.indexOfAny(charArrayOf('\r', '\n'))
                    while (nl >= 0) {
                        val line = pending.substring(0, nl).trim()
                        pending.delete(0, nl + 1)
                        if (line.isNotEmpty()) onLine(line)
                        nl = pending.indexOfAny(charArrayOf('\r', '\n'))
                    }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) { resync() }
                log.info("monitoring stopped")
                throw e
            }
        }
    }

    /** Raw entry used by the console screen: routes to the right policy check first. */
    suspend fun console(input: String, allowClear: Boolean = false, allowWrite: Boolean = false): ElmReply {
        val trimmed = input.trim().uppercase()
        return when {
            trimmed.startsWith("AT") -> at(trimmed.removePrefix("AT"))
            trimmed.startsWith("ST") -> st(trimmed.removePrefix("ST"))
            else -> request(Hex.parse(trimmed), allowClear = allowClear, allowWrite = allowWrite)
        }
    }

    private suspend fun exchange(command: String, timeoutMs: Long): ElmReply = mutex.withLock {
        if (closed) throw AdapterDisconnectedException(null)
        drainStale()
        log.tx(command)
        try {
            withContext(io) { transport.write((command + "\r").toByteArray(Charsets.US_ASCII)) }
        } catch (e: IOException) {
            throw AdapterDisconnectedException(e)
        }
        val raw = try {
            withTimeout(timeoutMs) { readUntilPrompt() }
        } catch (e: TimeoutCancellationException) {
            log.warn("timeout after ${timeoutMs}ms waiting for prompt; interrupting adapter")
            withContext(NonCancellable) { resync() }
            throw ElmTimeoutException(command, timeoutMs)
        } catch (e: CancellationException) {
            // The user cancelled mid-command. Bring the adapter back to its prompt so the next
            // command is not swallowed by the abort.
            withContext(NonCancellable) { resync() }
            throw e
        }
        log.rx(raw.trimEnd())
        parseReply(command, raw)
    }

    private suspend fun readUntilPrompt(): String {
        val sb = StringBuilder()
        while (true) {
            val chunk = try {
                incoming.receive()
            } catch (e: ClosedReceiveChannelException) {
                throw AdapterDisconnectedException(e)
            } catch (e: AdapterDisconnectedException) {
                throw e
            }
            val text = String(chunk, Charsets.ISO_8859_1)
            val prompt = text.indexOf('>')
            if (prompt >= 0) {
                sb.append(text, 0, prompt)
                return sb.toString()
            }
            sb.append(text)
        }
    }

    /**
     * Brings the adapter back to its '>' prompt after a timeout or cancellation.
     *
     * Never sends a bare carriage return: the ELM327 treats an empty line as "repeat the last
     * command", which could re-send a clear-codes request. Instead a single non-hex character is
     * sent. If the adapter was busy, any character aborts it and it prints its prompt. If it was
     * idle, the character waits in its input buffer, so it is then terminated to form the
     * harmless unknown command "X", answered with "?".
     */
    private suspend fun resync() {
        try {
            withContext(io) { transport.write("X".toByteArray(Charsets.US_ASCII)) }
            val aborted = try {
                withTimeout(1_000) { readUntilPrompt() }
            } catch (e: TimeoutCancellationException) {
                null
            }
            if (aborted != null) {
                if (aborted.isNotBlank()) log.rx(aborted.trimEnd())
                return
            }
            withContext(io) { transport.write("\r".toByteArray(Charsets.US_ASCII)) }
            val answer = withTimeout(1_500) { readUntilPrompt() }
            if (answer.isNotBlank()) log.rx(answer.trimEnd())
        } catch (e: TimeoutCancellationException) {
            log.error("adapter did not return to the prompt after interrupt")
        } catch (e: IOException) {
            log.error("adapter link failed during resync: ${e.message}")
        }
    }

    private fun drainStale() {
        while (true) {
            val stale = incoming.tryReceive().getOrNull() ?: break
            log.warn("discarded unsolicited data: ${String(stale, Charsets.ISO_8859_1).trim()}")
        }
    }

    fun close() {
        closed = true
        readerJob.cancel()
        transport.close()
        incoming.close()
    }

    companion object {
        private val noiseLine = Regex("^(SEARCHING\\.*|BUS INIT:?\\s*\\.*\\s*OK|OK)$")

        /**
         * Splits adapter output into lines and classifies it.
         *
         * For vehicle requests, progress lines ("SEARCHING...", "BUS INIT: ...OK") are removed and
         * individual frames the adapter flagged as corrupt ("... <DATA ERROR", "... <RX ERROR")
         * are dropped and counted, so one bad frame does not discard the good ones. Errors that
         * replace the whole answer (NO DATA, BUS INIT ERROR, ...) set [ElmReply.error].
         */
        fun parseReply(command: String, raw: String): ElmReply {
            val lines = raw.replace("\u0000", "")
                .split('\r', '\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .filterIndexed { i, line -> !(i == 0 && line.equals(command, ignoreCase = true)) }
            val adapterCommand = command.startsWith("AT", true) || command.startsWith("ST", true)
            if (adapterCommand) {
                return ElmReply(command, lines, lines.firstNotNullOfOrNull { classify(it) })
            }
            val data = ArrayList<String>()
            var corrupt = 0
            var error: ElmError? = null
            for (line in lines) {
                val upper = line.uppercase()
                when {
                    noiseLine.matches(upper) -> Unit
                    line.contains('<') -> corrupt++ // frame flagged bad by the adapter
                    else -> {
                        val e = classify(line)
                        if (e != null) {
                            if (error == null) error = e
                        } else {
                            data += line
                        }
                    }
                }
            }
            if (error == null && data.isEmpty() && corrupt > 0) error = ElmError.DATA_ERROR
            return ElmReply(command, data, error, corrupt)
        }

        fun classify(line: String): ElmError? {
            val u = line.uppercase()
            return when {
                u == "?" -> ElmError.UNKNOWN_COMMAND
                u.contains("NO DATA") -> ElmError.NO_DATA
                u.contains("UNABLE TO CONNECT") -> ElmError.UNABLE_TO_CONNECT
                u.startsWith("BUS INIT") && u.contains("ERROR") -> ElmError.BUS_INIT
                u.contains("CAN ERROR") -> ElmError.CAN_ERROR
                u.contains("BUS ERROR") -> ElmError.BUS_ERROR
                u.contains("BUS BUSY") -> ElmError.BUS_BUSY
                u.contains("DATA ERROR") || u.contains("RX ERROR") || u.contains("FB ERROR") -> ElmError.DATA_ERROR
                u.contains("BUFFER FULL") -> ElmError.BUFFER_FULL
                u == "STOPPED" -> ElmError.STOPPED
                u.contains("LV RESET") -> ElmError.LOW_VOLTAGE
                u.matches(Regex("ERR\\d+")) -> ElmError.INTERNAL
                else -> null
            }
        }
    }
}
