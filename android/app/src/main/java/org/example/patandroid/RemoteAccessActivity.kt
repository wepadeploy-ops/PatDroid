package org.example.patandroid

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.example.patandroid.SettingsUi.Kind
import kotlin.concurrent.thread

/** Settings for Pat's web UI on Wi-Fi (RemoteAccess). */
class RemoteAccessActivity : AppCompatActivity() {

    private lateinit var ui: SettingsUi
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = SettingsUi(this)

        val on = ui.switch(
            "Pat on Wi-Fi", "Open Pat's web UI from a laptop or tablet on the same network",
            RemoteAccess.enabled(this)
        )
        val pass = ui.field(
            if (RemoteAccess.hasPassword(this)) "New password" else "Password", "", Kind.PASSWORD,
            help = if (RemoteAccess.hasPassword(this)) "Leave blank to keep the current one. A new password signs everyone out."
            else "At least 8 characters"
        )
        status = ui.body()
        val save = ui.primaryButton("Save")

        ui.page(
            "Remote access",
            listOf(
                ui.card("Remote access", null, on, pass.layout),
                ui.card(
                    "Before you turn it on",
                    "Anyone on this network who knows the password can read and send your mail, change Pat's " +
                        "settings and key your radio. The page uses plain http, so use it only on networks you " +
                        "trust, such as your home Wi-Fi or the phone's own hotspot. Sessions last 7 days; " +
                        "sign out at /pat-remote/logout."
                ),
                ui.card("Status", null, status)
            ),
            footer = save
        )

        save.setOnClickListener {
            val pw = pass.text.ifEmpty { null }
            pass.error = null
            if (pw != null && pw.length < 8) { pass.error = "Use at least 8 characters"; return@setOnClickListener }
            if (on.isChecked && pw == null && !RemoteAccess.hasPassword(this)) {
                pass.error = "Set a password first"; return@setOnClickListener
            }
            save.isEnabled = false
            thread(name = "remote-save") {
                val err = runCatching {
                    RemoteAccess.save(this, on.isChecked, pw)
                    RemoteAccess.apply(this, patmobile.Patmobile.isRunning())
                }.exceptionOrNull()
                handler.post {
                    save.isEnabled = true
                    pass.edit.setText("")
                    Toast.makeText(this, err?.message ?: "Saved", Toast.LENGTH_SHORT).show()
                    refresh()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        tick()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacksAndMessages(null)
    }

    private fun tick() {
        refresh()
        handler.postDelayed({ if (!isFinishing) tick() }, 2000)
    }

    private fun refresh() {
        status.text = ui.statusText(when {
            !RemoteAccess.enabled(this) -> listOf("Off")
            !patmobile.Patmobile.isRunning() -> listOf("Pat is not running. Remote access starts with Pat.")
            RemoteAccess.error != null -> listOf("Failed: ${RemoteAccess.error}")
            !RemoteAccess.running -> listOf("Not running yet")
            else -> {
                val urls = RemoteAccess.urls()
                if (urls.isEmpty()) listOf("Running, but the phone has no Wi-Fi address. Join Wi-Fi or turn on the hotspot.")
                else listOf("Running. Open in a browser on the same network:") + urls
            }
        })
    }
}
