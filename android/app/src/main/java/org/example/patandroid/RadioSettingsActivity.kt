package org.example.patandroid

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import kotlin.concurrent.thread
import org.example.patandroid.SettingsUi.Kind

/** Radio settings: one modem choice, then only the settings that modem uses. */
class RadioSettingsActivity : AppCompatActivity() {

    private lateinit var s: RadioSettings
    private lateinit var ui: SettingsUi
    private lateinit var status: TextView
    private lateinit var save: MaterialButton
    private lateinit var usbInfo: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var bonded: List<Pair<String, String>> = emptyList() // name, mac

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = SettingsUi(this)
        s = RadioSettings(this)

        // ---- Modem: one choice --------------------------------------------
        val modeOff = ui.choice("Off", "No packet, VARA or Mercury modem")
        val modeUsb = ui.choice("Packet on the USB sound card", "Built-in 1200 baud modem, no TNC needed")
        val modeVara = ui.choice(
            "VARA FM on the USB sound card",
            if (XaraModem.available) "xara modem ${XaraModem.version() ?: ""}".trim() else "Not in this build"
        ).apply { isEnabled = XaraModem.available }
        val modeVaraHf = ui.choice(
            "VARA HF on the USB sound card",
            if (XaraModem.available) "SSB radio, same xara modem" else "Not in this build"
        ).apply { isEnabled = XaraModem.available }
        val mercuryOk = MercuryModem.available(this)
        val modeMercury = ui.choice(
            "Mercury HF on the USB sound card",
            if (mercuryOk) "Open HF modem, SSB radio. Experimental; reaches Mercury gateways only" else "Not in this build"
        ).apply { isEnabled = mercuryOk }
        val modeBt = ui.choice("Packet via a Bluetooth TNC", "KISS TNC such as a Mobilinkd")
        val modeNet = ui.choice("Packet via a network TNC", "KISS over TCP, such as Direwolf")
        val modes = ui.choices(modeOff, modeUsb, modeVara, modeVaraHf, modeMercury, modeBt, modeNet)
        modes.check(when {
            s.varaEnabled && s.mercury && mercuryOk -> modeMercury.id
            s.varaEnabled && !s.mercury && XaraModem.available -> if (s.varaHf) modeVaraHf.id else modeVara.id
            s.packetMode == RadioSettings.PacketMode.SOUNDCARD -> modeUsb.id
            s.packetMode == RadioSettings.PacketMode.BLUETOOTH -> modeBt.id
            s.packetMode == RadioSettings.PacketMode.NETWORK -> modeNet.id
            else -> modeOff.id
        })

        // ---- USB sound card (both sound card modems) ----------------------
        usbInfo = ui.body()
        val grant = ui.outlinedButton("Allow USB")
        val test = ui.outlinedButton("Test PTT")
        val gpio = ui.field("PTT GPIO pin", s.cm108Gpio.toString(), Kind.NUMBER, help = "Usually 3")
        val watchdog = ui.field("TX watchdog", s.pttWatchdogSec.toString(), Kind.NUMBER, help = "Max key time", suffix = "s")
        val listen = ui.switch(
            "Hear the radio",
            "Plays what the modem hears, and what it sends, on the phone's speaker. Keep the phone away from the radio's microphone. Not with Mercury yet.",
            s.listenEnabled
        )
        val listenVol = ui.field("Listen volume", s.listenVolumePct.toString(), Kind.NUMBER, suffix = "%", help = "1-100, separate from media volume")

        // ---- Packet --------------------------------------------------------
        val btSpinner = Spinner(this)
        val netAddr = ui.field("Network TNC address", s.networkKiss, help = "host:port, e.g. 192.168.1.20:8001")
        val baud = ui.field("On-air baud", s.baud.toString(), Kind.NUMBER, help = "1200 or 9600")
        val txLevel = ui.field(
            "TX audio level", s.txLevelPct.toString(), Kind.NUMBER, suffix = "%",
            help = "1-100. Set the radio's input with this and the phone's media volume."
        )
        val txDelay = ui.field("TXDELAY", s.txDelayMs.toString(), Kind.NUMBER, suffix = "ms", help = "0 = TNC default; sound card 300")
        val paclen = ui.field("Paclen", s.paclen.toString(), Kind.NUMBER, suffix = "bytes")

        // ---- VARA (FM and HF) ---------------------------------------------
        val fmNarrow = ui.choice("FM narrow", "Most radios, through the mic/speaker or data port")
        val fmWide = ui.choice("FM wide", "Radios with a flat 9600-baud data port; the gateway must be wide too")
        val fmMode = ui.choices(fmNarrow, fmWide)
        fmMode.check(if (s.varaFmWide) fmWide.id else fmNarrow.id)
        val hfChoices = RadioSettings.HF_BANDWIDTHS.map { ui.choice("$it Hz", HF_BW_HELP[it]) }
        val hfBw = ui.choices(*hfChoices.toTypedArray())
        hfBw.check(hfChoices[RadioSettings.HF_BANDWIDTHS.indexOf(s.varaHfBandwidth)].id)
        val drive = ui.field(
            "TX drive", s.varaDriveDb.toString(), Kind.SIGNED, suffix = "dB",
            help = "-30 to 0. Start at -15, then use Tune: on FM set the deviation, on HF keep the ALC near zero."
        )
        val lead = ui.field("PTT lead", s.varaPttLeadMs.toString(), Kind.NUMBER, suffix = "ms", help = "Radio TX switch time")
        val latency = ui.field("Audio latency", s.varaLatencyMs.toString(), Kind.NUMBER, suffix = "ms", help = "USB audio + radio")
        val highSpeed = ui.switch("High Speed", "Faster VARA levels. Only if you hold a VARA licence.", s.varaHighSpeed)
        val tune = ui.outlinedButton(TUNE)
        var tuning = false

        status = ui.body()
        save = ui.primaryButton("Save & restart Pat")

        val usbCard = ui.card(
            "USB sound card", "The CM108 / AIOC interface: audio to and from the radio, and PTT.",
            usbInfo, ui.buttons(grant, test), ui.row(gpio.layout, watchdog.layout), listen, listenVol.layout
        )
        val btGroup = ui.group(ui.help("Bluetooth TNC (pair it in Android settings first)"), btSpinner)
        val netGroup = ui.group(netAddr.layout)
        val baudGroup = ui.group(baud.layout)
        val levelGroup = ui.group(txLevel.layout)
        val packetCard = ui.card(
            "Packet", null,
            btGroup, netGroup, baudGroup, levelGroup, ui.row(txDelay.layout, paclen.layout)
        )
        val fmGroup = ui.group(ui.help("In Pat's Connect dialog choose the varafm transport."), fmMode)
        val hfGroup = ui.group(
            ui.help(
                "Set the radio to USB (upper sideband) data and the gateway's dial frequency yourself; the app does not " +
                    "control the radio. In Pat's Connect dialog choose the varahf transport. Pat uses the bandwidth the RMS " +
                    "list gives for each gateway; this one is for listening and for calls without one. " +
                    "HF data needs a General class licence or your country's equivalent."
            ),
            hfBw
        )
        val mercuryHelp = ui.help(
            "Mercury reaches only other Mercury stations, not VARA ones, and both ends need a matching version " +
                "(this is 1.9.28). In Pat's gateway list pick one marked Mercury."
        )
        val xaraGroup = ui.group(latency.layout, highSpeed)
        val varaCard = ui.card(
            "VARA and Mercury", null,
            mercuryHelp, fmGroup, hfGroup, drive.layout, lead.layout, xaraGroup, ui.buttons(tune)
        )

        fun show() {
            val m = modes.checkedRadioButtonId
            fun View.on(b: Boolean) { visibility = if (b) View.VISIBLE else View.GONE }
            val vara = m == modeVara.id || m == modeVaraHf.id || m == modeMercury.id
            usbCard.on(m == modeUsb.id || vara)
            packetCard.on(m == modeUsb.id || m == modeBt.id || m == modeNet.id)
            btGroup.on(m == modeBt.id)
            netGroup.on(m == modeNet.id)
            baudGroup.on(m == modeBt.id || m == modeNet.id)
            levelGroup.on(m == modeUsb.id)
            varaCard.on(vara)
            fmGroup.on(m == modeVara.id)
            hfGroup.on(m == modeVaraHf.id || m == modeMercury.id)
            mercuryHelp.on(m == modeMercury.id)
            xaraGroup.on(m != modeMercury.id)
        }
        modes.setOnCheckedChangeListener { _, _ -> show() }
        show()

        ui.page(
            "Radio",
            listOf(
                ui.card("Modem", "Pick how Pat reaches the radio.", modes),
                usbCard, packetCard, varaCard,
                ui.card("Status", null, status)
            ),
            footer = save
        )

        loadBondedDevices(btSpinner)
        refreshUsb()

        grant.setOnClickListener {
            Cm108Ptt(this, 3).requestPermission { ok ->
                notice(if (ok) "USB access granted" else "USB access denied or no device")
                refreshUsb()
            }
        }
        test.setOnClickListener { testPtt(gpio.int(3)) }
        tune.setOnClickListener {
            val mercury = MercuryModem.running
            if (!mercury && !XaraModem.running) { notice("The modem is not running: tap Save & restart Pat first"); return@setOnClickListener }
            tuning = !tuning
            if (!(if (mercury) MercuryModem.tune(tuning) else XaraModem.tune(tuning))) { tuning = false; notice("Could not tune") }
            tune.text = if (tuning) "Stop tuning" else TUNE
        }
        listenVol.edit.setOnFocusChangeListener { _, focused ->
            if (!focused) AudioMonitor.setVolume(listenVol.int(60))
        }
        drive.edit.setOnFocusChangeListener { _, focused ->
            // Live drive change while tuning, to set the radio's deviation.
            if (!focused && XaraModem.running) XaraModem.setDrive(drive.int(s.varaDriveDb).coerceIn(-30, 0))
        }

        save.setOnClickListener {
            val m = modes.checkedRadioButtonId
            s.mercury = m == modeMercury.id
            s.varaHf = m == modeVaraHf.id || s.mercury
            s.varaEnabled = m == modeVara.id || s.varaHf
            val soundCard = m == modeUsb.id || s.varaEnabled
            s.packetMode = when (m) {
                modeUsb.id -> RadioSettings.PacketMode.SOUNDCARD
                modeBt.id -> RadioSettings.PacketMode.BLUETOOTH
                modeNet.id -> RadioSettings.PacketMode.NETWORK
                else -> RadioSettings.PacketMode.OFF
            }
            // The sound card modems always key the radio with the CM108 GPIO.
            s.pttEnabled = soundCard
            bonded.getOrNull(btSpinner.selectedItemPosition)?.let { (name, mac) -> s.btName = name; s.btAddress = mac }
            s.networkKiss = netAddr.text
            s.paclen = paclen.int(128).coerceIn(32, 256)
            s.baud = baud.int(1200)
            s.txDelayMs = txDelay.int(0).coerceIn(0, 2550)
            s.txLevelPct = txLevel.int(50)
            s.cm108Gpio = gpio.int(3)
            s.pttWatchdogSec = watchdog.int(120)
            s.listenEnabled = listen.isChecked
            s.listenVolumePct = listenVol.int(60)
            s.varaFmWide = fmMode.checkedRadioButtonId == fmWide.id
            s.varaHfBandwidth = RadioSettings.HF_BANDWIDTHS[hfChoices.indexOfFirst { it.id == hfBw.checkedRadioButtonId }.let { if (it < 0) 1 else it }]
            s.varaDriveDb = drive.int(-15)
            s.varaPttLeadMs = lead.int(250)
            s.varaLatencyMs = latency.int(250)
            s.varaHighSpeed = highSpeed.isChecked

            netAddr.error = null
            if (s.packetMode == RadioSettings.PacketMode.BLUETOOTH && s.btAddress.isEmpty()) {
                notice("Pick a paired Bluetooth TNC"); return@setOnClickListener
            }
            if (s.packetMode == RadioSettings.PacketMode.NETWORK && !s.networkKiss.contains(':')) {
                netAddr.error = "Use host:port"; return@setOnClickListener
            }
            if (soundCard) {
                if (!UsbAudioModem.soundCardPresent(this)) {
                    notice("No USB sound card detected. Plug in the CM108 / AIOC interface."); return@setOnClickListener
                }
                if (!Cm108Ptt(this, s.cm108Gpio).hasPermission()) {
                    notice("Tap \"Allow USB\" first: the modem keys the radio through the sound card")
                    return@setOnClickListener
                }
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    // The modem listens to the radio through the sound card input.
                    ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                    return@setOnClickListener
                }
            }
            PatService.start(this, PatService.ACTION_RESTART)
            Toast.makeText(this, "Saved. Restarting Pat…", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUsb()
        tick()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacksAndMessages(null)
    }

    private fun tick() {
        val modem = patmobile.Patmobile.modemStatus()
        status.text = ui.statusText(buildList {
            add("Packet: ${PatState.packetStatus}")
            if (modem.isNotEmpty()) add(modem)
            add("PTT: ${PatState.pttStatus}")
            add("${if (s.mercury) "Mercury" else "VARA"}: ${PatState.varaStatus}")
            if (PatState.transmitting) add("● TRANSMITTING")
        })
        handler.postDelayed({ if (!isFinishing) tick() }, 1000)
    }

    @SuppressLint("MissingPermission")
    private fun loadBondedDevices(spinner: Spinner) {
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
            return
        }
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        bonded = adapter?.bondedDevices.orEmpty()
            .map { (it.name ?: it.address) to it.address }
            .sortedBy { it.first }
        val labels = bonded.map { "${it.first} (${it.second})" }.ifEmpty { listOf("No paired devices") }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        bonded.indexOfFirst { it.second == s.btAddress }.takeIf { it >= 0 }?.let { spinner.setSelection(it) }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        val granted = results.firstOrNull() == PackageManager.PERMISSION_GRANTED
        if (code == REQ_BT && granted) recreate()
        if (code == REQ_MIC) {
            if (granted) save.performClick() else notice("The sound card modems need microphone access to hear the radio")
        }
    }

    private fun refreshUsb() {
        val d = Cm108Ptt(this, 3).findDevice()
        usbInfo.text = ui.statusText(listOf(
            if (d == null) "No CM108-compatible sound card detected"
            else "${d.productName?.trim() ?: d.deviceName} (%04x:%04x)".format(d.vendorId, d.productId) +
                if (Cm108Ptt(this, 3).hasPermission()) " · USB access ready" else " · USB access not granted"
        ))
    }

    private fun testPtt(gpioPin: Int) {
        if (patmobile.Patmobile.isRunning() && PatState.transmitting) { notice("Busy transmitting"); return }
        thread {
            // Reuse the service's open device if PTT is live (the HID interface
            // can only be claimed once); otherwise open a temporary one.
            val shared = PatService.activePtt
            val p = shared ?: Cm108Ptt(this, gpioPin)
            val msg = try {
                if (shared == null) p.open()
                p.setPtt(true); Thread.sleep(1000); p.setPtt(false); "PTT test OK"
            } catch (e: Exception) {
                runCatching { p.setPtt(false) }
                "PTT test failed: ${e.message}"
            } finally {
                if (shared == null) p.close()
            }
            handler.post { notice(msg) }
        }
    }

    /** Messages go in a dialog: Android 12+ cuts a toast off after two lines. */
    private fun notice(m: String) {
        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this).setMessage(m).setPositiveButton(android.R.string.ok, null).show()
            .findViewById<TextView>(android.R.id.message)?.textSize = 18f
    }

    companion object {
        private const val REQ_BT = 20; private const val REQ_MIC = 21
        private const val TUNE = "Tune (20 s max)"
        private val HF_BW_HELP = mapOf(
            500 to "Narrow, for weak signals and crowded bands",
            2300 to "Standard; most gateways",
            2750 to "Wide; only where the gateway lists 2750"
        )
    }
}
