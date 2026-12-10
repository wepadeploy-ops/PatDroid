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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

/** Packet TNC (Bluetooth / network KISS) and CM108 PTT settings. */
class RadioSettingsActivity : AppCompatActivity() {

    private lateinit var s: RadioSettings
    private lateinit var status: TextView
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
        val modes = RadioGroup(this).apply { addView(modeOff); addView(modeBt); addView(modeNet) }
        modes.check(when (s.packetMode) {
            RadioSettings.PacketMode.OFF -> modeOff.id
            RadioSettings.PacketMode.BLUETOOTH -> modeBt.id
            RadioSettings.PacketMode.NETWORK -> modeNet.id
        })
        val btSpinner = Spinner(this)
        val netAddr = edit("host:port", s.networkKiss)
        val paclen = edit("Paclen (bytes)", s.paclen.toString(), number = true)
        val baud = edit("On-air baud (1200 / 9600)", s.baud.toString(), number = true)
        val txDelay = edit("KISS TXDELAY ms (0 = TNC default)", s.txDelayMs.toString(), number = true)

        // ---- PTT ----------------------------------------------------------
        val ptt = CheckBox(this).apply {
            text = "Key radio with CM108 USB sound card GPIO (for ARDOP / VARA)"
            isChecked = s.pttEnabled
        }
        val gpio = edit("GPIO pin (usually 3)", s.cm108Gpio.toString(), number = true)
        val watchdog = edit("Transmit watchdog (seconds)", s.pttWatchdogSec.toString(), number = true)
        val usbInfo = TextView(this)
        val grant = Button(this).apply { text = "Grant USB access" }
        val test = Button(this).apply { text = "Test PTT (key for 1 s)" }

        status = TextView(this).apply { setPadding(0, 24, 0, 24) }
        val save = Button(this).apply { text = "Save & restart Pat" }

        setContentView(ScrollView(this).apply {
            addView(LinearLayout(this@RadioSettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 48, 48, 48)
                addView(header("Packet (AX.25)"))
                addView(modes); addView(label("Bluetooth TNC (pair it in Android settings first)"))
                addView(btSpinner); addView(netAddr); addView(paclen); addView(baud); addView(txDelay)
                addView(header("PTT"))
                addView(ptt); addView(gpio); addView(watchdog); addView(usbInfo); addView(grant); addView(test)
                addView(status); addView(save)
            })
        })

        loadBondedDevices(btSpinner)
        refreshUsb(usbInfo)

        grant.setOnClickListener {
            Cm108Ptt(this, 3).requestPermission { ok ->
                toast(if (ok) "USB access granted" else "USB access denied or no device")
                refreshUsb(usbInfo)
            }
        }
        test.setOnClickListener { testPtt(gpio.intOr(3)) }

        save.setOnClickListener {
            s.packetMode = when (modes.checkedRadioButtonId) {
                modeBt.id -> RadioSettings.PacketMode.BLUETOOTH
                modeNet.id -> RadioSettings.PacketMode.NETWORK
                else -> RadioSettings.PacketMode.OFF
            }
            bonded.getOrNull(btSpinner.selectedItemPosition)?.let { (name, mac) -> s.btName = name; s.btAddress = mac }
            s.networkKiss = netAddr.text.toString().trim()
            s.paclen = paclen.intOr(128).coerceIn(32, 256)
            s.baud = baud.intOr(1200)
            s.txDelayMs = txDelay.intOr(0).coerceIn(0, 2550)
            s.pttEnabled = ptt.isChecked
            s.cm108Gpio = gpio.intOr(3)
            s.pttWatchdogSec = watchdog.intOr(120)

            if (s.packetMode == RadioSettings.PacketMode.BLUETOOTH && s.btAddress.isEmpty()) {
                toast("Pick a paired Bluetooth TNC"); return@setOnClickListener
            }
            if (s.packetMode == RadioSettings.PacketMode.NETWORK && !s.networkKiss.contains(':')) {
                toast("Network TNC must be host:port"); return@setOnClickListener
            }
            if (s.pttEnabled && !Cm108Ptt(this, s.cm108Gpio).hasPermission()) {
                toast("Grant USB access to the sound card first"); return@setOnClickListener
            }
            PatService.start(this, PatService.ACTION_RESTART)
            toast("Saved. Restarting Pat…")
        }
    }

    override fun onResume() {
        super.onResume()
        tick()
    }

    private fun tick() {
        status.text = "Packet: ${PatState.packetStatus}\nPTT: ${PatState.pttStatus}" +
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
        if (code == REQ_BT && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) recreate()
    }

    private fun refreshUsb(tv: TextView) {
        val d = Cm108Ptt(this, 3).findDevice()
        tv.text = if (d == null) "No CM108-compatible USB sound card detected"
        else "Detected: ${d.manufacturerName ?: ""} ${d.productName ?: d.deviceName} " +
            "(%04x:%04x)".format(d.vendorId, d.productId) +
            if (Cm108Ptt(this, 3).hasPermission()) " ✓ access granted" else " - access not granted"
    }

    private fun testPtt(gpioPin: Int) {
        if (patmobile.Patmobile.isRunning() && PatState.transmitting) { toast("Busy transmitting"); return }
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
            ui.post { toast(msg) }
        }
    }

    private fun header(t: String) = TextView(this).apply {
        text = t; textSize = 18f; setPadding(0, 32, 0, 8)
    }
    private fun label(t: String) = TextView(this).apply { text = t; setPadding(0, 16, 0, 0) }
    private fun edit(hintText: String, value: String, number: Boolean = false) = EditText(this).apply {
        hint = hintText; setText(value); isSingleLine = true
        inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT
    }
    private fun EditText.intOr(d: Int) = text.toString().trim().toIntOrNull() ?: d
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()

    companion object { private const val REQ_BT = 20 }
}
