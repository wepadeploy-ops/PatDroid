package org.example.patandroid

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

/** Packet TNC (Bluetooth / network KISS) and CM108 PTT settings. */
class RadioSettingsActivity : AppCompatActivity() {

    private lateinit var s: RadioSettings
    private lateinit var status: TextView
    private lateinit var save: Button
    private lateinit var usbInfo: TextView
    private val ui = Handler(Looper.getMainLooper())
    private var bonded: List<Pair<String, String>> = emptyList() // name, mac

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        s = RadioSettings(this)
        title = "Radio interfaces"

        // ---- Packet -------------------------------------------------------
        val modeOff = RadioButton(this).apply { text = "Off"; id = View.generateViewId() }
        val modeBt = RadioButton(this).apply { text = "Bluetooth KISS TNC (e.g. Mobilinkd)"; id = View.generateViewId() }
        val modeNet = RadioButton(this).apply { text = "Network KISS TNC (e.g. Direwolf)"; id = View.generateViewId() }
        val modeUsb = RadioButton(this).apply { text = "USB sound card: CM108 / AIOC (built-in 1200 baud modem, no TNC needed)"; id = View.generateViewId() }
        val modes = RadioGroup(this).apply { addView(modeOff); addView(modeBt); addView(modeNet); addView(modeUsb) }
        modes.check(when (s.packetMode) {
            RadioSettings.PacketMode.OFF -> modeOff.id
            RadioSettings.PacketMode.BLUETOOTH -> modeBt.id
            RadioSettings.PacketMode.NETWORK -> modeNet.id
            RadioSettings.PacketMode.SOUNDCARD -> modeUsb.id
        })
        val btSpinner = Spinner(this)
        val netAddr = edit("host:port", s.networkKiss)
        val paclen = edit("Paclen (bytes)", s.paclen.toString(), number = true)
        val baud = edit("On-air baud (1200 / 9600)", s.baud.toString(), number = true)
        val txDelay = edit("TXDELAY ms (0 = TNC default; sound card: 300)", s.txDelayMs.toString(), number = true)
        val txLevel = edit("Sound card TX audio level % (1-100)", s.txLevelPct.toString(), number = true)

        // ---- PTT ----------------------------------------------------------
        val ptt = CheckBox(this).apply {
            text = "Key radio with CM108 USB sound card GPIO (for ARDOP / VARA)"
            isChecked = s.pttEnabled
        }
        val gpio = edit("GPIO pin (usually 3)", s.cm108Gpio.toString(), number = true)
        val watchdog = edit("Transmit watchdog (seconds)", s.pttWatchdogSec.toString(), number = true)
        usbInfo = TextView(this)
        val grant = Button(this).apply { text = "Grant USB access" }
        val test = Button(this).apply { text = "Test PTT (key for 1 s)" }

        // ---- VARA FM (xara) -----------------------------------------------
        val vara = CheckBox(this).apply {
            text = "VARA FM through the xara modem (uses the USB sound card)"
            isChecked = s.varaEnabled && XaraModem.available
            isEnabled = XaraModem.available
        }
        val fmNarrow = RadioButton(this).apply { text = "FM narrow (most radios)"; id = View.generateViewId() }
        val fmWide = RadioButton(this).apply { text = "FM wide (radios with a flat 9600-baud data port)"; id = View.generateViewId() }
        val fmMode = RadioGroup(this).apply { addView(fmNarrow); addView(fmWide) }
        fmMode.check(if (s.varaFmWide) fmWide.id else fmNarrow.id)
        val drive = edit("TX drive, dB (-30 to 0; start at -15)", s.varaDriveDb.toString(), signed = true)
        val lead = edit("PTT lead, ms (radio's switch-to-TX time)", s.varaPttLeadMs.toString(), number = true)
        val latency = edit("Audio latency, ms (phone USB audio + radio)", s.varaLatencyMs.toString(), number = true)
        val highSpeed = CheckBox(this).apply {
            text = "High Speed (registered VARA levels)"
            isChecked = s.varaHighSpeed
        }
        val tune = Button(this).apply { text = "Tune: send a carrier (20 s max)" }
        var tuning = false

        status = TextView(this).apply { setPadding(0, 24, 0, 24) }
        save = Button(this).apply { text = "Save & restart Pat" }

        setFullScreenContent(ScrollView(this).apply {
            addView(LinearLayout(this@RadioSettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 48, 48, 48)
                addView(header("Packet (AX.25)"))
                addView(modes); addView(label("Bluetooth TNC (pair it in Android settings first)"))
                addView(btSpinner); addView(netAddr); addView(paclen); addView(baud); addView(txDelay)
                addView(label("Sound card modem: 1200 baud only. PTT uses the GPIO pin below. Set the radio's mic level with TX level and the phone's media volume; adjust RX so the level shows about 30-70% on a packet."))
                addView(txLevel)
                addView(header("PTT"))
                addView(ptt); addView(gpio); addView(watchdog); addView(usbInfo); addView(grant); addView(test)
                addView(header("VARA FM (xara)"))
                addView(label(
                    if (XaraModem.available) "Talks to VARA FM gateways with xara, an open-source VARA-compatible modem " +
                        "(${XaraModem.version() ?: "?"}). In Pat's Connect dialog choose the varafm transport. " +
                        "It uses the USB sound card, so the packet sound card modem is off while it is on. " +
                        "PTT: the CM108 GPIO above if switched on, otherwise VOX."
                    else "This build does not include the xara modem."
                ))
                addView(vara); addView(fmMode)
                addView(label("TX drive, dB (-30 to 0; start at -15 and set the radio's deviation with Tune)")); addView(drive)
                addView(label("PTT lead, ms: the radio's switch-to-transmit time")); addView(lead)
                addView(label("Audio latency, ms: phone USB audio plus the radio")); addView(latency)
                addView(highSpeed)
                addView(label("High Speed uses the faster VARA levels that VARA sells as a licence. " +
                    "Turn it on only if you hold a VARA licence."))
                addView(tune)
                addView(status); addView(save)
            })
        })

        loadBondedDevices(btSpinner)
        refreshUsb(usbInfo)

        grant.setOnClickListener {
            Cm108Ptt(this, 3).requestPermission { ok ->
                notice(if (ok) "USB access granted" else "USB access denied or no device")
                refreshUsb(usbInfo)
            }
        }
        test.setOnClickListener { testPtt(gpio.intOr(3)) }
        tune.setOnClickListener {
            if (!XaraModem.running) { notice("VARA FM is not running: save with it switched on first"); return@setOnClickListener }
            tuning = !tuning
            if (!XaraModem.tune(tuning)) { tuning = false; notice("Could not tune") }
            tune.text = if (tuning) "Stop tuning" else "Tune: send a carrier (20 s max)"
        }
        drive.setOnFocusChangeListener { _, focused ->
            // Live drive change while tuning, to set the radio's deviation.
            if (!focused && XaraModem.running) XaraModem.setDrive(drive.intOr(s.varaDriveDb).coerceIn(-30, 0))
        }

        save.setOnClickListener {
            s.packetMode = when (modes.checkedRadioButtonId) {
                modeBt.id -> RadioSettings.PacketMode.BLUETOOTH
                modeNet.id -> RadioSettings.PacketMode.NETWORK
                modeUsb.id -> RadioSettings.PacketMode.SOUNDCARD
                else -> RadioSettings.PacketMode.OFF
            }
            bonded.getOrNull(btSpinner.selectedItemPosition)?.let { (name, mac) -> s.btName = name; s.btAddress = mac }
            s.networkKiss = netAddr.text.toString().trim()
            s.paclen = paclen.intOr(128).coerceIn(32, 256)
            s.baud = baud.intOr(1200)
            s.txDelayMs = txDelay.intOr(0).coerceIn(0, 2550)
            s.txLevelPct = txLevel.intOr(50)
            s.pttEnabled = ptt.isChecked
            s.cm108Gpio = gpio.intOr(3)
            s.pttWatchdogSec = watchdog.intOr(120)
            s.varaEnabled = vara.isChecked
            s.varaFmWide = fmMode.checkedRadioButtonId == fmWide.id
            s.varaDriveDb = drive.intOr(-15)
            s.varaPttLeadMs = lead.intOr(250)
            s.varaLatencyMs = latency.intOr(250)
            s.varaHighSpeed = highSpeed.isChecked

            if (s.varaEnabled && s.packetMode == RadioSettings.PacketMode.SOUNDCARD) {
                notice("VARA FM and the packet sound card modem share the sound card: switch one off")
                return@setOnClickListener
            }
            if (s.varaEnabled && !UsbAudioModem.soundCardPresent(this)) {
                notice("No USB sound card detected. Plug in the CM108 / AIOC interface."); return@setOnClickListener
            }

            if (s.packetMode == RadioSettings.PacketMode.BLUETOOTH && s.btAddress.isEmpty()) {
                notice("Pick a paired Bluetooth TNC"); return@setOnClickListener
            }
            if (s.packetMode == RadioSettings.PacketMode.NETWORK && !s.networkKiss.contains(':')) {
                notice("Network TNC must be host:port"); return@setOnClickListener
            }
            if (s.varaEnabled &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                return@setOnClickListener
            }
            if (s.packetMode == RadioSettings.PacketMode.SOUNDCARD) {
                if (!UsbAudioModem.soundCardPresent(this)) {
                    notice("No USB sound card detected. Plug in the CM108 / AIOC interface."); return@setOnClickListener
                }
                if (!Cm108Ptt(this, s.cm108Gpio).hasPermission()) {
                    notice("Tap \"Grant USB access\" first: the modem keys PTT through the sound card"); return@setOnClickListener
                }
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    // The modem listens to the radio through the sound card input.
                    ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                    return@setOnClickListener
                }
            }
            if (s.pttEnabled && !Cm108Ptt(this, s.cm108Gpio).hasPermission()) {
                notice("Grant USB access to the sound card first"); return@setOnClickListener
            }
            PatService.start(this, PatService.ACTION_RESTART)
            Toast.makeText(this, "Saved. Restarting Pat…", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUsb(usbInfo)
        tick()
    }

    private fun tick() {
        val modem = patmobile.Patmobile.modemStatus()
        status.text = "Packet: ${PatState.packetStatus}" + (if (modem.isNotEmpty()) "\n$modem" else "") +
            "\nPTT: ${PatState.pttStatus}" +
            "\nVARA FM: ${PatState.varaStatus}" +
            if (PatState.transmitting) "\n● TRANSMITTING" else ""
        ui.postDelayed({ if (!isFinishing) tick() }, 1000)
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
            if (granted) save.performClick() else notice("The sound card modem needs microphone access to hear the radio")
        }
    }

    private fun refreshUsb(tv: TextView) {
        val d = Cm108Ptt(this, 3).findDevice()
        tv.text = if (d == null) "No CM108-compatible USB sound card detected"
        else "Detected: ${d.manufacturerName ?: ""} ${d.productName ?: d.deviceName} " +
            "(%04x:%04x)".format(d.vendorId, d.productId) +
            if (Cm108Ptt(this, 3).hasPermission()) " ✓ access granted" else " - access not granted"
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
            ui.post { notice(msg) }
        }
    }

    private fun header(t: String) = TextView(this).apply {
        text = t; textSize = 18f; setPadding(0, 32, 0, 8)
    }
    private fun label(t: String) = TextView(this).apply { text = t; setPadding(0, 16, 0, 0) }
    private fun edit(hintText: String, value: String, number: Boolean = false, signed: Boolean = false) = EditText(this).apply {
        hint = hintText; setText(value); isSingleLine = true
        inputType = when {
            signed -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            number -> InputType.TYPE_CLASS_NUMBER
            else -> InputType.TYPE_CLASS_TEXT
        }
    }
    private fun EditText.intOr(d: Int) = text.toString().trim().toIntOrNull() ?: d
    /** Messages go in a dialog: Android 12+ cuts a toast off after two lines. */
    private fun notice(m: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this).setMessage(m).setPositiveButton(android.R.string.ok, null).show()
            .findViewById<TextView>(android.R.id.message)?.textSize = 18f
    }

    companion object { private const val REQ_BT = 20; private const val REQ_MIC = 21 }
}
