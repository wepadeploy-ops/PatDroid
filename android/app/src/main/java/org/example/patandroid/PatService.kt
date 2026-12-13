package org.example.patandroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

/**
 * Foreground service that owns the Go runtime running Pat.
 * Keeps sessions alive while the screen is off or the UI is closed.
 */
class PatService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        EmsHub.init(this)
        goForeground()
        when (intent?.action) {
            ACTION_STOP -> { stopPat(); return START_NOT_STICKY }
            ACTION_RESTART -> startPat(restart = true)
            else -> startPat(restart = false)
        }
        return START_STICKY
    }

    // All Go calls that can block run off the main thread to avoid ANRs.
    private fun startPat(restart: Boolean) {
        if (!restart && patmobile.Patmobile.isRunning()) {
            PatState.set(PatState.Status.RUNNING); return
        }
        PatState.set(PatState.Status.STARTING)
        val dataDir = filesDir.absolutePath
        thread(name = "pat-start") {
            if (restart) {
                patmobile.Patmobile.stop(10_000)
                stopRadio()
            }
            try {
                // Radio services first: Pat connects to rigctld when it loads.
                startRadio(dataDir)
                patmobile.Patmobile.start(dataDir, PatState.HTTP_ADDR, object : patmobile.Listener {
                    override fun onLog(line: String) {
                        Log.i(TAG, line)
                        PatState.appendLog(line)
                    }
                    override fun onStopped(errMsg: String) {
                        if (errMsg.isEmpty()) PatState.set(PatState.Status.STOPPED)
                        else PatState.set(PatState.Status.FAILED, errMsg)
                    }
                })
                if (patmobile.Patmobile.waitReady(15_000)) {
                    acquireWakeLock()
                    PatState.set(PatState.Status.RUNNING)
                    EmsHub.applyServer(true) // public emergency page, if switched on
                    RemoteAccess.apply(this, true) // Pat on Wi-Fi, if switched on
                } else {
                    PatState.set(PatState.Status.FAILED, "HTTP server did not come up.\n" + PatState.recentLog().takeLast(800))
                }
            } catch (e: Exception) {
                Log.e(TAG, "start failed", e)
                PatState.set(PatState.Status.FAILED, e.message ?: e.toString())
            }
        }
    }

    private fun stopPat() {
        thread(name = "pat-stop") {
            patmobile.Patmobile.stop(10_000)
            stopRadio()
            EmsHub.applyServer(false)
            RemoteAccess.apply(this, false)
            PatState.set(PatState.Status.STOPPED)
            ContextCompat.getMainExecutor(this).execute {
                releaseWakeLock()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        EmsHub.applyServer(false)
        RemoteAccess.apply(this, false)
        releaseWakeLock()
        thread { patmobile.Patmobile.stop(5_000); stopRadio() }
        super.onDestroy()
    }

    // ---- packet TNC + PTT ---------------------------------------------------

    private var btBridge: BluetoothKissBridge? = null
    private var usbModem: UsbAudioModem? = null
    /** False if Android refused the microphone service type (app was in the background). */
    @Volatile private var micAllowed = true

    /** The CM108 HID interface can be claimed once: the modem and rigctl share it. */
    private fun sharedPtt(s: RadioSettings): Cm108Ptt =
        activePtt ?: Cm108Ptt(this, s.cm108Gpio).also { it.open(); activePtt = it }

    /**
     * Runs [open] on its own thread and waits at most [ms]. When Android's USB
     * audio is stuck, opening the sound card can hang for good, which would
     * stop Pat from starting at all. On a timeout this throws, and [late] runs
     * if the open ever finishes after all, to close what it opened.
     */
    private fun openWithin(what: String, ms: Long = 8_000, late: () -> Unit, open: () -> Unit) {
        val lock = Object()
        var finished = false
        var gaveUp = false
        var error: Throwable? = null
        thread(name = "open-sound-card", isDaemon = true) {
            val e = runCatching(open).exceptionOrNull()
            synchronized(lock) {
                error = e; finished = true; lock.notifyAll()
                if (gaveUp && e == null) runCatching(late)
            }
        }
        synchronized(lock) {
            val until = System.currentTimeMillis() + ms
            while (!finished) {
                val left = until - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
            if (!finished) {
                gaveUp = true
                throw IllegalStateException(
                    "Android did not open $what (its USB audio is stuck). Restart the phone, then Save & restart Pat."
                )
            }
        }
        error?.let { throw it }
    }

    /** Starts the packet TNC and CM108 PTT per RadioSettings, and syncs Pat's config. */
    private fun startRadio(dataDir: String) {
        // Fresh status lines, so results of an earlier start never linger.
        PatState.packetStatus = "Starting…"; PatState.pttStatus = "Starting…"; PatState.varaStatus = "Starting…"
        val s = RadioSettings(this)
        val pm = patmobile.Patmobile.DefaultAGWPEAddr
        // VARA (xara) and the packet sound card modem need the same sound card.
        val packetMode = if (s.varaEnabled && s.packetMode == RadioSettings.PacketMode.SOUNDCARD) {
            PatState.packetStatus = "Off: the sound card is used by ${s.varaModeName}"
            null
        } else s.packetMode

        when (packetMode) {
            null -> {}
            RadioSettings.PacketMode.SOUNDCARD -> try {
                check(ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED) { "microphone permission not granted" }
                check(micAllowed) { "open the app to start the sound card modem" }
                val modem = UsbAudioModem(this, sharedPtt(s))
                usbModem = modem
                openWithin("the USB sound card input", late = { modem.stop() }) { modem.start() }
                patmobile.Patmobile.startSoundcardTNC(
                    pm, modem.inRate.toLong(), modem.outRate.toLong(), modem,
                    s.paclen.toLong(), 4L,
                    (if (s.txDelayMs > 0) s.txDelayMs else 300).toLong(), s.txLevelPct.toLong()
                )
                patmobile.Patmobile.configurePacket(dataDir, pm)
                PatState.packetStatus = "Sound card modem: ${modem.description}"
            } catch (e: Exception) {
                usbModem?.stop(); usbModem = null
                if (!s.pttEnabled) { activePtt?.close(); activePtt = null }
                PatState.packetStatus = "Failed: ${e.message}"
                Log.e(TAG, "sound card modem", e)
            }
            RadioSettings.PacketMode.OFF -> PatState.packetStatus = "Off"
            RadioSettings.PacketMode.BLUETOOTH, RadioSettings.PacketMode.NETWORK -> try {
                val bt = s.packetMode == RadioSettings.PacketMode.BLUETOOTH
                val kissAddr = if (bt) patmobile.Patmobile.DefaultKissAddr else s.networkKiss
                patmobile.Patmobile.startPacketTNC(
                    pm, if (bt) "listen" else "dial", kissAddr,
                    s.paclen.toLong(), 4L, s.baud.toLong(), s.txDelayMs.toLong()
                )
                patmobile.Patmobile.configurePacket(dataDir, pm)
                if (bt) {
                    btBridge = BluetoothKissBridge(this, s.btAddress, kissAddr) { msg ->
                        PatState.packetStatus = "${s.btName}: $msg"
                    }.also { it.start() }
                } else {
                    PatState.packetStatus = "Network TNC ${s.networkKiss}"
                }
            } catch (e: Exception) {
                PatState.packetStatus = "Failed: ${e.message}"
                Log.e(TAG, "packet TNC", e)
            }
        }

        var pttOk = false
        if (s.pttEnabled) {
            try {
                val ptt = sharedPtt(s)
                patmobile.Patmobile.startRigctl(
                    patmobile.Patmobile.DefaultRigctlAddr, ptt, s.pttWatchdogSec.toLong(),
                    object : patmobile.PttListener {
                        override fun onPtt(on: Boolean) { PatState.transmitting = on }
                    }
                )
                pttOk = true
                PatState.pttStatus = "CM108 GPIO${s.cm108Gpio} ready"
            } catch (e: Exception) {
                if (usbModem == null) { activePtt?.close(); activePtt = null } // keep it if the modem uses it
                PatState.pttStatus = "Failed: ${e.message}"
                Log.e(TAG, "CM108 PTT", e)
            }
        } else {
            PatState.pttStatus = "Off"
        }
        // Only point Pat at our rig if it is actually up. Otherwise Pat
        // would refuse ARDOP/VARA connects with "PTT rig not loaded".
        runCatching { patmobile.Patmobile.configurePtt(dataDir, patmobile.Patmobile.DefaultRigctlAddr, pttOk) }

        startVara(dataDir, s, pttOk)
        startListening(s)
    }

    /** Hear the radio, when switched on and a sound card modem runs. */
    private fun startListening(s: RadioSettings) {
        AudioMonitor.stop()
        if (!s.listenEnabled) return
        val packet = usbModem != null
        val vara = XaraModem.running
        if (!packet && !vara) {
            if (MercuryModem.running) PatState.appendLog("Hear the radio: not available with Mercury HF yet")
            return
        }
        try {
            AudioMonitor.start(this, s.listenVolumePct)
            if (vara) AudioMonitor.startXara()
            PatState.appendLog("Hear the radio: on, on the phone speaker at ${s.listenVolumePct}%")
        } catch (e: Exception) {
            AudioMonitor.stop()
            PatState.appendLog("Hear the radio: ${e.message}")
            Log.e(TAG, "monitor", e)
        }
    }

    /** VARA FM or HF through xara, or Mercury HF, if switched on; they key the radio through our rigctld. */
    private fun startVara(dataDir: String, s: RadioSettings, pttOk: Boolean) {
        if (!s.varaEnabled) { PatState.varaStatus = "Off"; return }
        try {
            check(if (s.mercury) MercuryModem.available(this) else XaraModem.available) { "this build has no ${s.varaModeName} modem" }
            check(ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED) { "microphone permission not granted" }
            check(micAllowed) { "open the app to start ${s.varaModeName}" }
            val call = patmobile.Patmobile.getCallsign(dataDir)
            check(call.isNotBlank()) { "no callsign set" }
            // PTT switched on but not working: never fall back to VOX, or the modem
            // "transmits" with the radio unkeyed.
            check(pttOk || !s.pttEnabled) { "CM108 PTT is not working (${PatState.pttStatus})" }
            RadioVolume.hold(this)
            openWithin("the USB sound card", late = { XaraModem.stop(); MercuryModem.stop() }) {
                val ptt = if (pttOk) patmobile.Patmobile.DefaultRigctlAddr else null
                if (s.mercury) MercuryModem.start(this, s, ptt) else XaraModem.start(this, call, s, ptt)
            }
            setPatVara(dataDir, s)
            val mode = if (s.mercury) "Mercury HF ${s.varaHfBandwidth} Hz" else if (s.varaHf) "HF ${s.varaHfBandwidth} Hz" else if (s.varaFmWide) "FM wide" else "FM narrow"
            PatState.varaStatus = "Running ($mode" +
                (if (pttOk) ", CM108 PTT" else ", VOX") + (if (s.varaHighSpeed && !s.mercury) ", High Speed" else "") + ")"
        } catch (e: Exception) {
            XaraModem.stop(); MercuryModem.stop()
            RadioVolume.release(this)
            PatState.varaStatus = "Failed: ${e.message}"
            PatState.appendLog("${s.varaModeName}: ${e.message}")
            Log.e(TAG, s.varaModeName, e)
        }
    }

    /** Points Pat's varafm or varahf transport at the modem, and leaves PTT to it (no double keying). */
    private fun setPatVara(dataDir: String, s: RadioSettings) {
        val cfg = org.json.JSONObject(patmobile.Patmobile.getConfigJSON(dataDir))
        val key = if (s.varaHf) "varahf" else "varafm"
        val v = cfg.optJSONObject(key) ?: org.json.JSONObject()
        v.put("addr", XaraModem.COMMAND_ADDR)
        v.put("rig", "")
        v.put("ptt_ctrl", false)
        if (s.varaHf) v.put("bandwidth", s.varaHfBandwidth)
        cfg.put(key, v)
        patmobile.Patmobile.setConfigJSON(dataDir, cfg.toString(2))
    }

    private fun stopRadio() {
        AudioMonitor.stop()
        btBridge?.stop(); btBridge = null
        patmobile.Patmobile.stopPacketTNC()    // no new bursts after this
        usbModem?.stop(); usbModem = null      // ends any burst in progress, unkeys
        XaraModem.stop()                       // VARA: releases its PTT first
        MercuryModem.stop()                    // the same
        RadioVolume.release(this)
        patmobile.Patmobile.stopRigctl()       // forces PTT off through the driver
        activePtt?.close(); activePtt = null   // and once more directly, to be safe
        PatState.transmitting = false
    }

    /** Partial wake lock so HF/packet sessions survive screen-off. */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pat:server").apply {
            setReferenceCounted(false); acquire()
        }
    }
    private fun releaseWakeLock() { wakeLock?.takeIf { it.isHeld }?.release(); wakeLock = null }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, PatService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_pat)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notif_running))
            .setContentIntent(open)
            .addAction(0, getString(R.string.notif_stop), stop)
            .setOngoing(true)
            .build()
        val base = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        // The sound card modem records audio, which in the background needs
        // the microphone service type. Android only grants it while the app
        // is visible; if refused (e.g. a sticky restart), run without it.
        val rs = RadioSettings(this)
        val wantsMic = Build.VERSION.SDK_INT >= 30 &&
            (rs.packetMode == RadioSettings.PacketMode.SOUNDCARD || rs.varaEnabled) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        micAllowed = true
        if (wantsMic) {
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, n, base or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                return
            } catch (e: SecurityException) {
                Log.w(TAG, "microphone service type refused", e)
                micAllowed = false
            }
        }
        ServiceCompat.startForeground(this, NOTIF_ID, n, base)
    }

    companion object {
        private const val TAG = "Pat"
        private const val CHANNEL = "pat_server"
        private const val NOTIF_ID = 1
        const val ACTION_STOP = "org.example.patandroid.STOP"
        const val ACTION_RESTART = "org.example.patandroid.RESTART"

        /** The CM108 device while PTT is live (shared with the PTT test button). */
        @Volatile var activePtt: Cm108Ptt? = null
            private set

        fun start(ctx: Context, action: String? = null) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, PatService::class.java).setAction(action))
        }
    }
}
