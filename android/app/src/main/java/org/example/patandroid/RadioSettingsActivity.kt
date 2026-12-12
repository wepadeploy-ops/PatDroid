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

/** Radio settings: one modem choice, then only the settings that modem uses. */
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

        // ---- Modem: one choice --------------------------------------------
        val modeOff = choice("Off")
        val modeUsb = choice("Packet 1200 on the USB sound card (built-in modem)")
        val modeVara = choice(
            if (XaraModem.available) "VARA FM on the USB sound card (xara modem)"
            else "VARA FM (not in this build)"
        ).apply { isEnabled = XaraModem.available }
        val modeBt = choice("Packet via a Bluetooth KISS TNC (e.g. Mobilinkd)")
        val modeNet = choice("Packet via a network KISS TNC (e.g. Direwolf)")
        val modes = RadioGroup(this).apply {
            addView(modeOff); addView(modeUsb); addView(modeVara); addView(modeBt); addView(modeNet)
        }
        modes.check(when {
            s.varaEnabled && XaraModem.available -> modeVara.id
            s.packetMode == RadioSettings.PacketMode.SOUNDCARD -> modeUsb.id
            s.packetMode == RadioSettings.PacketMode.BLUETOOTH -> modeBt.id
            s.packetMode == RadioSettings.PacketMode.NETWORK -> modeNet.id
            else -> modeOff.id
        })

        // ---- USB sound card (both sound card modems) ----------------------
        usbInfo = TextView(this)
        val grant = Button(this).apply { text = "Grant USB access" }
        val test = Button(this).apply { text = "Test PTT (key for 1 s)" }
        val gpio = edit(s.cm108Gpio.toString(), number = true)
        val watchdog = edit(s.pttWatchdogSec.toString(), number = true)

        // ---- Packet --------------------------------------------------------
        val btSpinner = Spinner(this)
        val netAddr = edit(s.networkKiss, hintText = "host:port")
        val baud = edit(s.baud.toString(), number = true)
        val txLevel = edit(s.txLevelPct.toString(), number = true)
        val txDelay = edit(s.txDelayMs.toString(), number = true)
        val paclen = edit(s.paclen.toString(), number = true)

        // ---- VARA FM -------------------------------------------------------
        val fmNarrow = choice("FM narrow (most radios)")
        val fmWide = choice("FM wide (radios with a flat 9600-baud data port)")
        val fmMode = RadioGroup(this).apply { addView(fmNarrow); addView(fmWide) }
        fmMode.check(if (s.varaFmWide) fmWide.id else fmNarrow.id)
        val drive = edit(s.varaDriveDb.toString(), signed = true)
        val lead = edit(s.varaPttLeadMs.toString(), number = true)
        val latency = edit(s.varaLatencyMs.toString(), number = true)
        val highSpeed = CheckBox(this).apply {
            text = "High Speed (only if you hold a VARA licence)"
            isChecked = s.varaHighSpeed
        }
        val tune = Button(this).apply { text = TUNE }
        var tuning = false

        status = TextView(this).apply { setPadding(0, 24, 0, 24) }
        save = Button(this).apply { text = "Save & restart Pat" }

        val usbSection = section(
            header("USB sound card"), usbInfo, grant,
            label("PTT: CM108 GPIO pin (usually 3)"), gpio,
            label("Transmit watchdog, seconds"), watchdog, test
        )
        val btSection = section(label("Bluetooth TNC (pair it in Android settings first)"), btSpinner)
        val netSection = section(label("Network TNC address"), netAddr)
        val baudRow = section(label("On-air baud (1200 / 9600)"), baud)
        val levelRow = section(
            label("TX audio level, % (1-100). Set the radio's input with this and the phone's media volume."),
            txLevel
        )
        val packetSection = section(
            header("Packet"), btSection, netSection, baudRow, levelRow,
            label("TXDELAY, ms (0 = TNC default; sound card: 300)"), txDelay,
            label("Paclen, bytes"), paclen
        )
        val varaSection = section(
            header("VARA FM"),
            label("Talks to VARA FM gateways with xara, an open-source VARA-compatible modem " +
                "(${XaraModem.version() ?: "?"}). In Pat's Connect dialog choose the varafm transport."),
            fmMode,
            label("TX drive, dB (-30 to 0; start at -15 and set the radio's deviation with Tune)"), drive,
            label("PTT lead, ms: the radio's switch-to-transmit time"), lead,
            label("Audio latency, ms: phone USB audio plus the radio"), latency,
            highSpeed, tune
        )

        fun show() {
            val m = modes.checkedRadioButtonId
            fun View.on(b: Boolean) { visibility = if (b) View.VISIBLE else View.GONE }
            usbSection.on(m == modeUsb.id || m == modeVara.id)
            packetSection.on(m == modeUsb.id || m == modeBt.id || m == modeNet.id)
            btSection.on(m == modeBt.id)
            netSection.on(m == modeNet.id)
            baudRow.on(m == modeBt.id || m == modeNet.id)
            levelRow.on(m == modeUsb.id)
            varaSection.on(m == modeVara.id)
        }
        modes.setOnCheckedChangeListener { _, _ -> show() }
        show()

        setFullScreenContent(ScrollView(this).apply {
            addView(LinearLayout(this@RadioSettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 48, 48, 48)
                addView(header("Modem"))
                addView(modes)
                addView(usbSection); addView(packetSection); addView(varaSection)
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
            if (!XaraModem.running) { notice("VARA FM is not running: tap Save & restart Pat first"); return@setOnClickListener }
            tuning = !tuning
            if (!XaraModem.tune(tuning)) { tuning = false; notice("Could not tune") }
            tune.text = if (tuning) "Stop tuning" else TUNE
        }
        drive.setOnFocusChangeListener { _, focused ->
            // Live drive change while tuning, to set the radio's deviation.
            if (!focused && XaraModem.running) XaraModem.setDrive(drive.intOr(s.varaDriveDb).coerceIn(-30, 0))
        }

        save.setOnClickListener {
            val m = modes.checkedRadioButtonId
            val soundCard = m == modeUsb.id || m == modeVara.id
            s.varaEnabled = m == modeVara.id
            s.packetMode = when (m) {
                modeUsb.id -> RadioSettings.PacketMode.SOUNDCARD
                modeBt.id -> RadioSettings.PacketMode.BLUETOOTH
                modeNet.id -> RadioSettings.PacketMode.NETWORK
                else -> RadioSettings.PacketMode.OFF
            }
            // The sound card modems always key the radio with the CM108 GPIO.
            s.pttEnabled = soundCard
            bonded.getOrNull(btSpinner.selectedItemPosition)?.let { (name, mac) -> s.btName = name; s.btAddress = mac }
            s.networkKiss = netAddr.text.toString().trim()
            s.paclen = paclen.intOr(128).coerceIn(32, 256)
            s.baud = baud.intOr(1200)
            s.txDelayMs = txDelay.intOr(0).coerceIn(0, 2550)
            s.txLevelPct = txLevel.intOr(50)
            s.cm108Gpio = gpio.intOr(3)
            s.pttWatchdogSec = watchdog.intOr(120)
            s.varaFmWide = fmMode.checkedRadioButtonId == fmWide.id
            s.varaDriveDb = drive.intOr(-15)
            s.varaPttLeadMs = lead.intOr(250)
            s.varaLatencyMs = latency.intOr(250)
            s.varaHighSpeed = highSpeed.isChecked

            if (s.packetMode == RadioSettings.PacketMode.BLUETOOTH && s.btAddress.isEmpty()) {
                notice("Pick a paired Bluetooth TNC"); return@setOnClickListener
            }
            if (s.packetMode == RadioSettings.PacketMode.NETWORK && !s.networkKiss.contains(':')) {
                notice("Network TNC must be host:port"); return@setOnClickListener
            }
            if (soundCard) {
                if (!UsbAudioModem.soundCardPresent(this)) {
                    notice("No USB sound card detected. Plug in the CM108 / AIOC interface."); return@setOnClickListener
                }
                if (!Cm108Ptt(this, s.cm108Gpio).hasPermission()) {
                    notice("Tap \"Grant USB access\" first: the modem keys the radio through the sound card")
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
        refreshUsb(usbInfo)
        tick()
    }

    private fun tick() {
        val modem = patmobile.Patmobile.modemStatus()
        status.text = "Status\nPacket: ${PatState.packetStatus}" + (if (modem.isNotEmpty()) "\n$modem" else "") +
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
            if (granted) save.performClick() else notice("The sound card modems need microphone access to hear the radio")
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

    private fun choice(t: String) = RadioButton(this).apply { text = t; id = View.generateViewId() }
    private fun section(vararg v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; v.forEach { addView(it) }
    }
    private fun header(t: String) = TextView(this).apply {
        text = t; textSize = 18f; setPadding(0, 32, 0, 8)
    }
    private fun label(t: String) = TextView(this).apply { text = t; setPadding(0, 16, 0, 0) }
    private fun edit(value: String, number: Boolean = false, signed: Boolean = false, hintText: String = "") = EditText(this).apply {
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

    companion object {
        private const val REQ_BT = 20; private const val REQ_MIC = 21
        private const val TUNE = "Tune: send a carrier (20 s max)"
    }
}
