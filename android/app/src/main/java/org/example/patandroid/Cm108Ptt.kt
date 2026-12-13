package org.example.patandroid

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * PTT through the GPIO pins of a CM108-family USB sound card (CM108/CM119,
 * SSS1621/1623 and the AIOC, which emulates CM108 GPIO).
 *
 * The chip exposes a HID interface. Writing the 4-byte HID output report
 * [0x00, gpioMask, gpioState, 0x00] sets the pins. This is the same report
 * Direwolf writes through hidraw on Linux. Unrooted Android has no hidraw
 * access, so we send it as a HID SET_REPORT control transfer instead.
 *
 * Implements patmobile.PttDriver, so the Go rigctld stand-in calls setPtt()
 * whenever Pat keys or unkeys the radio.
 */
class Cm108Ptt(private val ctx: Context, gpio: Int) : patmobile.PttDriver {

    private val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
    private val mask: Byte = (1 shl (gpio.coerceIn(1, 8) - 1)).toByte()

    private var device: UsbDevice? = null
    private var conn: UsbDeviceConnection? = null
    private var hid: UsbInterface? = null
    @Volatile var keyed = false
        private set

    /** First attached CM108-compatible device, if any. */
    fun findDevice(): UsbDevice? = usb.deviceList.values.firstOrNull { isCm108(it) }

    fun hasPermission(): Boolean = findDevice()?.let { usb.hasPermission(it) } ?: false

    /** Shows the system "allow access" dialog; [onResult] runs on the main thread. */
    fun requestPermission(onResult: (Boolean) -> Unit) {
        val dev = findDevice() ?: return onResult(false)
        if (usb.hasPermission(dev)) return onResult(true)
        val action = "${ctx.packageName}.USB_PERMISSION"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                ctx.unregisterReceiver(this)
                onResult(i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        // The system fills in extras, so the intent must be mutable on Android 12+.
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(ctx, 0, Intent(action).setPackage(ctx.packageName), flags)
        usb.requestPermission(dev, pi)
    }

    /** Opens the device and claims its HID interface. Throws with a readable reason. */
    @Synchronized fun open() {
        if (conn != null) return
        val dev = findDevice() ?: throw IllegalStateException("No CM108-compatible USB sound card attached")
        if (!usb.hasPermission(dev)) throw IllegalStateException("USB permission not granted for ${dev.productName ?: dev.deviceName}")
        val intf = (0 until dev.interfaceCount).map { dev.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID }
            ?: throw IllegalStateException("Device has no HID interface (no GPIO control)")
        val c = usb.openDevice(dev) ?: throw IllegalStateException("Could not open USB device")
        // force=true detaches the kernel HID driver from this interface only.
        // The audio interfaces stay with the system for the sound card itself.
        if (!c.claimInterface(intf, true)) {
            c.close(); throw IllegalStateException("Could not claim HID interface")
        }
        device = dev; conn = c; hid = intf
        Log.i(TAG, "CM108 PTT ready: ${dev.manufacturerName} ${dev.productName} " +
            "(%04x:%04x), GPIO mask 0x%02x".format(dev.vendorId, dev.productId, mask))
        writeGpio(false) // make sure we start unkeyed
    }

    /** Called from Go (rigctld stand-in) on a background thread. */
    @Synchronized override fun setPtt(on: Boolean) {
        if (conn == null) open()
        writeGpio(on)
        if (on != keyed) Log.i(TAG, if (on) "PTT on (GPIO mask 0x%02x)".format(mask) else "PTT off")
        keyed = on
    }

    private fun writeGpio(on: Boolean) {
        val c = conn ?: throw IllegalStateException("CM108 not open")
        val zero: Byte = 0
        val report = byteArrayOf(zero, mask, if (on) mask else zero, zero)
        val n = c.controlTransfer(
            REQTYPE_CLASS_INTERFACE_OUT, HID_SET_REPORT,
            (REPORT_TYPE_OUTPUT shl 8) or 0x00, // output report, report ID 0
            hid!!.id, report, report.size, 500
        )
        if (n < 0) {
            // A failed write probably means the device went away. Drop the
            // connection so the next call reopens it.
            closeQuietly()
            throw java.io.IOException("CM108 HID write failed (device unplugged?)")
        }
    }

    @Synchronized fun close() {
        runCatching { if (keyed) writeGpio(false) }
        keyed = false
        closeQuietly()
    }

    private fun closeQuietly() {
        runCatching { hid?.let { conn?.releaseInterface(it) } }
        runCatching { conn?.close() }
        conn = null; hid = null; device = null
    }

    companion object {
        private const val TAG = "Cm108Ptt"
        private const val REQTYPE_CLASS_INTERFACE_OUT = 0x21 // host->device, class, interface
        private const val HID_SET_REPORT = 0x09
        private const val REPORT_TYPE_OUTPUT = 0x02

        // Known CM108-GPIO-compatible devices (same list as Direwolf's cm108.c).
        private const val CMEDIA = 0x0D8C
        private val CMEDIA_PIDS = (0x0008..0x000F).toSet() + setOf(0x0013, 0x0014, 0x0139, 0x013A, 0x013C)
        private const val SSS = 0x0C76
        private val SSS_PIDS = setOf(0x1605, 0x1607, 0x160B)
        private const val AIOC_VID = 0x1209
        private const val AIOC_PID = 0x7388

        fun isCm108(d: UsbDevice): Boolean = when (d.vendorId) {
            CMEDIA -> d.productId in CMEDIA_PIDS
            SSS -> d.productId in SSS_PIDS
            AIOC_VID -> d.productId == AIOC_PID
            else -> false
        }
    }
}
