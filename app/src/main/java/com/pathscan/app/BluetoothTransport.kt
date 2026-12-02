package com.pathscan.app

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import androidx.annotation.RequiresPermission
import com.pathscan.core.Transport
import java.io.IOException
import java.util.UUID

/**
 * Bluetooth Classic serial (SPP/RFCOMM) link to a paired adapter such as the OBDLink MX+.
 */
class BluetoothTransport private constructor(private val socket: BluetoothSocket) : Transport {

    private val input = socket.inputStream
    private val output = socket.outputStream

    override fun write(bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }

    override fun read(buffer: ByteArray): Int = input.read(buffer)

    override fun close() {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        /** Standard Serial Port Profile service UUID. */
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        /**
         * Opens the serial channel. Blocking; call from an IO thread. Tries the normal
         * authenticated socket first, then the insecure variant some adapters/phones need.
         */
        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        fun connect(device: BluetoothDevice): BluetoothTransport {
            val attempts = listOf<() -> BluetoothSocket>(
                { device.createRfcommSocketToServiceRecord(SPP) },
                { device.createInsecureRfcommSocketToServiceRecord(SPP) },
            )
            var last: IOException? = null
            for (make in attempts) {
                val socket = make()
                try {
                    socket.connect()
                    return BluetoothTransport(socket)
                } catch (e: IOException) {
                    last = e
                    try {
                        socket.close()
                    } catch (_: IOException) {
                    }
                }
            }
            throw IOException("Could not open a serial connection to ${device.address}: ${last?.message}", last)
        }
    }
}
