package com.pathscan.core

import java.io.IOException

/**
 * A byte stream to the OBD adapter (Bluetooth RFCOMM socket on Android, a simulator in tests).
 *
 * [read] may block; it is only ever called from one dedicated reader coroutine on an IO thread.
 * [close] must unblock a pending [read].
 */
interface Transport {
    @Throws(IOException::class)
    fun write(bytes: ByteArray)

    /** Reads up to [buffer].size bytes. Returns -1 at end of stream. */
    @Throws(IOException::class)
    fun read(buffer: ByteArray): Int

    fun close()
}
