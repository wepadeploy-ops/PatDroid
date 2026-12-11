package org.example.patandroid

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** First-run / station settings: callsign, Winlink password, grid locator. */
class SetupActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dataDir = filesDir.absolutePath
        val existingCall = patmobile.Patmobile.getCallsign(dataDir)

        val call = field("Callsign (e.g. LA5NTA)", InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS).apply {
            setText(existingCall)
        }
        val pass = field(
            if (existingCall.isEmpty()) "Winlink password" else "Winlink password (leave blank to keep)",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        val grid = field("Grid locator (e.g. FH53)", InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS).apply {
            setText(patmobile.Patmobile.getLocator(dataDir))
        }
        val save = Button(this).apply { text = "Save" }

        setFullScreenContent(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            addView(TextView(this@SetupActivity).apply {
                text = "A licensed amateur radio callsign and a Winlink account are required. " +
                    "Nothing is transmitted until you start a connection in Pat."
                setPadding(0, 0, 0, 32)
            })
            addView(call); addView(pass); addView(grid); addView(save)
        })

        save.setOnClickListener {
            val c = call.text.toString().trim().uppercase()
            val g = grid.text.toString().trim()
            when {
                !CALLSIGN.matches(c) -> call.error = "Not a valid callsign"
                g.isNotEmpty() && !GRID.matches(g) -> grid.error = "Use 4 or 6 character Maidenhead (e.g. FH53 or FH53ab)"
                else -> try {
                    patmobile.Patmobile.saveBasicConfig(dataDir, c, pass.text.toString(), g, PatState.HTTP_ADDR)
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

    private fun field(hintText: String, type: Int) = EditText(this).apply {
        hint = hintText
        inputType = if (type and InputType.TYPE_MASK_CLASS == 0) InputType.TYPE_CLASS_TEXT or type else type
        isSingleLine = true
    }

    companion object {
        // Base callsign with optional /portable-style prefix or suffix.
        private val CALLSIGN = Regex("^([A-Z0-9]{1,4}/)?[A-Z0-9]{1,3}[0-9][A-Z0-9]{0,3}[A-Z](/[A-Z0-9]{1,4})?(-[0-9]{1,2})?$")
        private val GRID = Regex("^[A-Ra-r]{2}[0-9]{2}([A-Xa-x]{2})?$")
    }
}
