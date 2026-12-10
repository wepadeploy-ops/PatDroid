package org.example.patandroid

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Relays bytes between a Bluetooth Classic (SPP/RFCOMM) KISS TNC, such as a
 * Mobilinkd TNC3/TNC4 or a radio with built-in KISS over Bluetooth, and the
 * Go packet TNC's local KISS socket (patmobile.DefaultKissAddr).
 *
 * The bytes pass through unchanged; the Go side does all KISS/AX.25 work.
 * Reconnects with backoff whenever either side drops.
 *
 * Bluetooth LE KISS TNCs (Mobilinkd TNC4 in BLE mode) are not handled here yet.
 */
class BluetoothKissBridge(
    private val ctx: Context,
    private val macAddress: String,
    private val kissAddr: String,               // "127.0.0.1:8001"
    private val onStatus: (String) -> Unit,
) {
    @Volatile private var running = false
    private var worker: Thread? = null
    @Volatile private var open = mutableListOf<Closeable>()

    fun start() {
        if (running) return
        running = true
        worker = thread(name = "bt-kiss") { loop() }
    }

    fun stop() {
        running = false
        closeAll()
        worker?.interrupt()
        worker = null
    }

    private fun loop() {
        var backoffMs = 2_000L
        while (running) {
            try {
                onStatus("Connecting to Bluetooth TNC…")
                val bt = connectBluetooth()
                val tcp = connectKiss()
                synchronized(this) { open = mutableListOf(bt, tcp) }
                onStatus("Bluetooth TNC connected")
                Log.i(TAG, "bridge up: $macAddress <-> $kissAddr")
                backoffMs = 2_000L

                val up = pump(bt.inputStream, tcp.getOutputStream(), "bt->kiss")
                val down = pump(tcp.getInputStream(), bt.outputStream, "kiss->bt")
                up.join(); down.join() // either side failing closes both
            } catch (e: SecurityException) {
                onStatus("Bluetooth permission missing")
                Log.w(TAG, "permission", e)
                running = false
            } catch (e: Exception) {
                if (running) {
                    onStatus("Bluetooth TNC: ${e.message ?: e.javaClass.simpleName} (retrying)")
                    Log.w(TAG, "bridge error", e)
                }
            } finally {
                closeAll()
            }
            if (running) {
                try { Thread.sleep(backoffMs) } catch (_: InterruptedException) {}
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            }
        }
        onStatus("Bluetooth TNC stopped")
    }

    @SuppressLint("MissingPermission") // checked by the settings screen; SecurityException handled above
    private fun connectBluetooth(): BluetoothSocket {
        val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            ?: throw IllegalStateException("No Bluetooth adapter")
        if (!adapter.isEnabled) throw IllegalStateException("Bluetooth is off")
        val dev = adapter.getRemoteDevice(macAddress)
        adapter.cancelDiscovery()
        val sock = try {
            dev.createRfcommSocketToServiceRecord(SPP_UUID).also { it.connect() }
        } catch (e: Exception) {
            // Some TNCs only accept insecure RFCOMM.
            dev.createInsecureRfcommSocketToServiceRecord(SPP_UUID).also { it.connect() }
        }
        return sock
    }

    private fun connectKiss(): Socket {
        val (host, port) = kissAddr.substringBeforeLast(':') to kissAddr.substringAfterLast(':').toInt()
        return Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(host, port), 3_000)
        }
    }

    private fun pump(input: InputStream, output: OutputStream, name: String): Thread = thread(name = name) {
        val buf = ByteArray(1024)
        try {
            while (running) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
        } finally {
            closeAll() // unblock the other direction
        }
    }

    @Synchronized private fun closeAll() {
        open.forEach { runCatching { it.close() } }
        open = mutableListOf()
    }

    companion object {
        private const val TAG = "BtKiss"
        /** Standard Serial Port Profile UUID used by Bluetooth KISS TNCs. */
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
