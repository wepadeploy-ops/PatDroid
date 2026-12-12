package org.example.patandroid

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.example.patandroid.SettingsUi.Kind

/** First-run / station settings: callsign, Winlink password, grid locator. */
class SetupActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ui = SettingsUi(this)
        val dataDir = filesDir.absolutePath
        val existingCall = patmobile.Patmobile.getCallsign(dataDir)

        val call = ui.field("Callsign", existingCall, Kind.CAPS, help = "e.g. LA5NTA")
        val pass = ui.field(
            "Winlink password", "", Kind.PASSWORD,
            help = if (existingCall.isEmpty()) null else "Leave blank to keep the current one"
        )
        val grid = ui.field(
            "Grid locator", patmobile.Patmobile.getLocator(dataDir), Kind.TEXT,
            help = "4 or 6 characters, e.g. FH53 or FH53ab"
        )
        val save = ui.primaryButton("Save")

        ui.page(
            "Station setup",
            listOf(
                ui.card(
                    "Station",
                    "A licensed amateur radio callsign and a Winlink account are required. " +
                        "Nothing is transmitted until you start a connection in Pat.",
                    call.layout, pass.layout, grid.layout
                )
            ),
            footer = save
        )

        save.setOnClickListener {
            val c = call.text.uppercase()
            val g = grid.text
            call.error = null; grid.error = null
            when {
                !CALLSIGN.matches(c) -> call.error = "Not a valid callsign"
                g.isNotEmpty() && !GRID.matches(g) -> grid.error = "Use 4 or 6 character Maidenhead (e.g. FH53 or FH53ab)"
                else -> try {
                    patmobile.Patmobile.saveBasicConfig(dataDir, c, pass.edit.text.toString(), g, PatState.HTTP_ADDR)
                    // Restart so Pat picks up the new config.
                    if (patmobile.Patmobile.isRunning()) PatService.start(this, PatService.ACTION_RESTART)
                    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                    finish()
                } catch (e: Exception) {
                    Toast.makeText(this, "Could not save: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    companion object {
        // Base callsign with optional /portable-style prefix or suffix.
        private val CALLSIGN = Regex("^([A-Z0-9]{1,4}/)?[A-Z0-9]{1,3}[0-9][A-Z0-9]{0,3}[A-Z](/[A-Z0-9]{1,4})?(-[0-9]{1,2})?$")
        private val GRID = Regex("^[A-Ra-r]{2}[0-9]{2}([A-Xa-x]{2})?$")
    }
}
