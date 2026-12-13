package org.example.patandroid

import android.content.Context
import android.media.AudioManager
import android.util.Log
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The Mercury HF modem (third_party/mercury, GPL-3.0), run for Pat's `varahf`
 * transport: it speaks the VARA TNC protocol, but only to other Mercury stations.
 * It is a separate program, run as its own process and reached over TCP only
 * (command 8300, data 8301, on this phone). It keys the radio itself through our
 * rigctld stand-in (CM108 PTT), which unkeys when Mercury's connection closes.
 */
object MercuryModem {
    private const val TAG = "PatMercury"
    private const val PORT = 8300
    private const val TUNE_MS = 20_000L
    private const val STOP_MS = 4_000L

    @Volatile private var proc: Process? = null
    @Volatile private var tuneGen = 0
    @Volatile private var driveDb = -15
    /** The sound card, from Mercury's log: input open, output open, or the error. */
    @Volatile private var hears = false
    @Volatile private var plays = false
    @Volatile private var audioError: String? = null

    val running: Boolean get() = proc?.isAlive == true

    /** Android installs it here from jniLibs, the one place an app may run programs from. */
    private fun program(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libmercury.so")

    fun available(ctx: Context): Boolean = program(ctx).canExecute()

    /**
     * Starts Mercury on the USB sound card. [rigctlAddr] is the PTT server, or null for VOX.
     * Throws with a readable message if it cannot start.
     */
    @Synchronized
    fun start(ctx: Context, s: RadioSettings, rigctlAddr: String?) {
        check(available(ctx)) { "this build has no Mercury modem" }
        stop()
        val am = ctx.getSystemService(AudioManager::class.java)
        val input = XaraModem.usb(am, AudioManager.GET_DEVICES_INPUTS) ?: error("Android shows no USB sound card input: unplug the sound card and plug it back in")
        val output = XaraModem.usb(am, AudioManager.GET_DEVICES_OUTPUTS) ?: error("Android shows no USB sound card output: unplug the sound card and plug it back in")
        val dir = File(ctx.filesDir, "mercury").apply { mkdirs() }
        val ini = File(dir, "mercury.ini").apply { writeText(config(s.varaDriveDb, s.varaPttLeadMs)) }
        driveDb = s.varaDriveDb
        hears = false; plays = false; audioError = null

        val args = buildList {
            add(program(ctx).path)
            addAll(listOf("-C", ini.path))
            addAll(listOf("-x", "aaudio", "-i", "dev:${input.id}", "-o", "dev:${output.id}"))
            addAll(listOf("-p", "$PORT"))
            // Hamlib's "NET rigctl" model number; see patches/mercury.
            if (rigctlAddr != null) addAll(listOf("-R", "2", "-A", rigctlAddr)) else addAll(listOf("-P", "none"))
        }
        PatState.appendLog("Mercury HF: starting on ${input.productName}")
        val p = ProcessBuilder(args).directory(dir).redirectErrorStream(true).start()
        proc = p
        thread(name = "mercury-log", isDaemon = true) {
            runCatching {
                p.inputStream.bufferedReader().forEachLine {
                    Log.i(TAG, it)
                    PatState.appendLog("mercury: $it")
                    audioLine(it)
                }
            }
            // Still ours: nobody stopped it.
            if (proc === p) {
                proc = null
                PatState.varaStatus = "Failed: Mercury stopped by itself (see Terminal Output)"
                PatState.appendLog("Mercury HF: stopped by itself")
            }
        }
        // Up when its command port answers and both sides of the sound card are open:
        // Mercury itself goes on without them, deaf or mute.
        val deadline = System.nanoTime() + 8_000_000_000L
        while (true) {
            if (!p.isAlive) { proc = null; error("Mercury stopped at start (see Terminal Output)") }
            val up = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", PORT), 300) } }.isSuccess
            audioError?.let { stop(); Log.w(TAG, "sound card: $it"); error("Mercury could not open the sound card. If another app is using it (such as a packet or APRS app), stop that app and try again") }
            if (up && hears && plays) break
            if (System.nanoTime() > deadline) { stop(); error("Mercury did not start in time") }
            Thread.sleep(100)
        }
    }

    private fun audioLine(line: String) {
        when {
            "[audio-cap] I/O capture" in line -> hears = true
            "[audio-play] I/O playback" in line -> plays = true
            "[ERR] [audio-" in line -> if (!hears || !plays) audioError = line.substringAfter("[audio-").substringAfter("] ")
        }
    }

    /** Stops the modem (it ends a session and releases PTT first). Safe to call when not running. */
    @Synchronized
    fun stop() {
        val p = proc ?: return
        proc = null
        tuneGen++
        runCatching { p.outputStream.close() } // Mercury shuts down when its stdin closes
        if (!p.waitFor(STOP_MS, TimeUnit.MILLISECONDS)) {
            // Its PTT connection closes with it, and our rigctld then unkeys.
            Log.w(TAG, "not stopped in time: killed")
            p.destroyForcibly()
            p.waitFor(1, TimeUnit.SECONDS)
        }
    }

    /** Tune carrier on/off (at most 20 s), for setting TX drive. */
    fun tune(on: Boolean): Boolean {
        val gen = ++tuneGen
        if (!send(if (on) "TUNE ${peakDb(driveDb)}" else "TUNE OFF")) return false
        if (on) thread(name = "mercury-tune", isDaemon = true) {
            Thread.sleep(TUNE_MS)
            if (tuneGen == gen) send("TUNE OFF")
        }
        return true
    }

    private fun send(line: String): Boolean {
        val p = proc?.takeIf { it.isAlive } ?: return false
        return runCatching { synchronized(p) { p.outputStream.write("$line\n".toByteArray()); p.outputStream.flush() } }.isSuccess
    }

    /** Mercury's signal peaks at -2 dBFS with no gain, and its gain goes down to -20 dB. */
    internal fun gainDb(drive: Int) = (drive + 2).coerceIn(-20, 2)
    internal fun peakDb(drive: Int) = gainDb(drive) - 2

    internal fun config(drive: Int, leadMs: Int) = """
        [main]
        ui_enabled = false
        [audio]
        tx_gain_db = ${gainDb(drive)}.0
        tx_delay_ms = ${leadMs.coerceIn(10, 1000)}
        [arq]
        ; Winlink gateways scan, and never catch the 27 s calls this would add.
        call_mfsk500 = false
    """.trimIndent() + "\n"
}
