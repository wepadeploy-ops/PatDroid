package org.example.patandroid

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.util.Log
import io.github.x0rro.xara.Native
import java.io.File
import kotlin.concurrent.thread

/**
 * The xara VARA-compatible modem (third_party/xara), run for Pat's `varafm`
 * or `varahf` transport. Pat talks to it on the usual VARA ports (command 8300, data 8301).
 * xara keys the radio itself through our rigctld stand-in (CM108 PTT), so Pat's
 * own VARA PTT control is switched off while it runs.
 */
object XaraModem {
    private const val TAG = "PatXara"
    const val COMMAND_ADDR = "127.0.0.1:8300"
    /** xara's own web page (levels, link status); not 8080, which other apps use. */
    const val UI_PORT = 28300

    @Volatile private var handle = 0L
    @Volatile private var pump: Thread? = null

    val available: Boolean get() = Native.available
    val running: Boolean get() = handle != 0L && runCatching { Native.running(handle) }.getOrDefault(false)

    /** "VARA HF" or "VARA FM", for messages. */
    fun modeName(s: RadioSettings) = if (s.varaHf) "VARA HF" else "VARA FM"

    /** The xara version, or null when this build has no modem library. */
    fun version(): String? = if (available) runCatching { Native.version() }.getOrNull() else null

    /**
     * Starts xara on the USB sound card. [rigctlAddr] is the PTT server, or null for VOX.
     * Throws with a readable message if it cannot start.
     */
    @Synchronized
    fun start(ctx: Context, call: String, s: RadioSettings, rigctlAddr: String?) {
        check(available) { "this build has no VARA modem (xara) library" }
        stop()
        val am = ctx.getSystemService(AudioManager::class.java)
        val input = usb(am, AudioManager.GET_DEVICES_INPUTS) ?: error("Android shows no USB sound card input: unplug the sound card and plug it back in")
        val output = usb(am, AudioManager.GET_DEVICES_OUTPUTS) ?: error("Android shows no USB sound card output: unplug the sound card and plug it back in")
        val state = File(ctx.filesDir, "xara").apply { mkdirs() }

        val args = buildList {
            addAll(listOf("--call", call.uppercase()))
            if (s.varaHf) addAll(listOf("--hf", "${s.varaHfBandwidth}"))
            else addAll(listOf("--fm", if (s.varaFmWide) "wide" else "narrow"))
            addAll(listOf("--audio", "aaudio", "--capture", "${input.id}", "--playback", "${output.id}"))
            add("--radio")
            if (rigctlAddr != null) {
                addAll(listOf("--ptt", "rigctld:$rigctlAddr"))
                if (s.varaPttLeadMs > 0) addAll(listOf("--ptt-lead-ms", "${s.varaPttLeadMs}"))
            } else {
                addAll(listOf("--ptt", "vox"))
            }
            addAll(listOf("--drive-db", "${s.varaDriveDb}"))
            if (s.varaLatencyMs > 0) addAll(listOf("--audio-latency-ms", "${s.varaLatencyMs}"))
            addAll(listOf("--addr", "127.0.0.1", "--port", "8300", "--kiss-port", "off"))
            addAll(listOf("--ui-port", "$UI_PORT", "--ui-addr", "127.0.0.1"))
            // High Speed = xara's "registered" levels: only for a user who holds a VARA licence.
            if (s.varaHighSpeed) add("--registered")
            addAll(listOf("--state-dir", state.path))
        }
        PatState.appendLog("${modeName(s)} (xara ${version() ?: "?"}): starting on ${input.productName}")
        val h = Native.start(args.toTypedArray())
        check(h != 0L) { "xara is already running" }
        handle = h
        startPump()
        // A bad option or audio failure stops it straight away: report that.
        Thread.sleep(300)
        if (!Native.running(h)) {
            drainLog()
            stop()
            error("xara stopped at start (see Terminal Output)")
        }
    }

    /** Stops the modem (it releases PTT first). Safe to call when not running. */
    @Synchronized
    fun stop() {
        val h = handle
        if (h == 0L) return
        handle = 0L
        runCatching { Native.stop(h) }.onFailure { Log.e(TAG, "stop", it) }
        pump?.join(1500); pump = null
        drainLog()
    }

    /** Tune carrier on/off (at most 20 s), for setting TX drive and deviation. */
    fun tune(on: Boolean): Boolean = running && Native.tune(on)

    /** Changes TX drive while running. */
    fun setDrive(db: Int): Boolean = running && Native.setDrive(db.toDouble())

    private fun startPump() {
        pump = thread(name = "xara-log", isDaemon = true) {
            while (handle != 0L) {
                if (!drainLog()) Thread.sleep(200)
            }
        }
    }

    /** Moves xara's log lines into Pat's Terminal Output. True if there were any. */
    private fun drainLog(): Boolean {
        if (!available) return false
        var any = false
        while (true) {
            val line = runCatching { Native.nextLog() }.getOrNull() ?: break
            any = true
            Log.i(TAG, line)
            PatState.appendLog("xara: $line")
        }
        return any
    }

    internal fun usb(am: AudioManager, kind: Int): AudioDeviceInfo? = am.getDevices(kind).firstOrNull {
        it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
    }
}
