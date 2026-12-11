package org.example.patandroid

import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import kotlin.concurrent.thread

/** The operator's queue of requests from the public emergency message page. */
class EmsActivity : AppCompatActivity() {

    private lateinit var list: LinearLayout
    private lateinit var info: TextView
    private val ui = Handler(Looper.getMainLooper())
    private val onChange: () -> Unit = { ui.post { render() } }
    private val tick = object : Runnable {
        override fun run() { render(); ui.postDelayed(this, 5000) } // statuses change as Pat sends
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        PatTheme.applyNightMode(this)
        super.onCreate(savedInstanceState)
        EmsHub.init(this)
        title = "Emergency messages"

        val toggle = SwitchCompat(this).apply {
            text = "Public message page"
            textSize = 17f
            isChecked = EmsHub.enabled
            setOnCheckedChangeListener { _, on ->
                EmsHub.enabled = on
                EmsHub.applyServer(patmobile.Patmobile.isRunning())
                render()
            }
        }
        info = TextView(this).apply { setPadding(0, dp(8), 0, dp(8)); setTextIsSelectable(true) }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        setFullScreenContent(ScrollView(this).apply {
            addView(LinearLayout(this@EmsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(24))
                addView(TextView(this@EmsActivity).apply {
                    text = "Emergency messages"; textSize = 22f; setTypeface(typeface, Typeface.BOLD)
                    setPadding(0, 0, 0, dp(12))
                })
                addView(toggle)
                addView(info)
                addView(list)
            })
        })
    }

    override fun onResume() {
        super.onResume()
        EmsHub.store.addListener(onChange)
        EmsHub.cancelNotification()
        ui.post(tick)
    }

    override fun onPause() {
        EmsHub.store.removeListener(onChange)
        ui.removeCallbacks(tick)
        super.onPause()
    }

    private fun render() {
        info.text = when {
            !EmsHub.enabled ->
                "Off. When on, people on the same Wi-Fi (or your phone's hotspot) can open a page to write " +
                    "emergency and welfare messages. Each one waits here for your approval, then goes into Pat's " +
                    "outbox as a Winlink message from your callsign."
            !patmobile.Patmobile.isRunning() -> "Pat is not running. The page starts with Pat."
            EmsHub.serverError != null -> EmsHub.serverError
            else -> {
                val urls = EmsHub.urls()
                (if (urls.isEmpty()) "No Wi-Fi address. Connect to Wi-Fi or turn on the hotspot."
                else "Share this address:\n" + urls.joinToString("\n")) +
                    "\n\nYou are the control operator for these third-party messages: check each one before " +
                    "approving. No business messages, and nothing you wouldn't send yourself. Approved messages " +
                    "go out on your next Winlink connect. Replies from the recipient (tagged with the request code) are shown " +
                    "to the person on the page where they sent it."
            }
        }

        val all = EmsHub.store.requests
        val pending = all.filter { it.state == EmsState.PENDING }.sortedBy { it.createdMs }
        val done = all.filter { it.state != EmsState.PENDING }.sortedByDescending { it.decidedMs }
        list.removeAllViews()
        if (pending.isNotEmpty()) list.addView(heading("Waiting for approval (${pending.size})"))
        pending.forEach { list.addView(card(it, null)) }
        if (done.isNotEmpty()) list.addView(heading("Handled (kept 7 days)"))
        done.forEach { list.addView(card(it, EmsHub.progress(it))) }
        if (all.isEmpty()) list.addView(TextView(this).apply {
            text = "No requests yet."; setPadding(0, dp(24), 0, 0); alpha = .7f
        })
    }

    private fun card(r: EmsRequest, progress: EmsProgress?): View {
        val emergency = r.kind == EmsKind.EMERGENCY
        val red = 0xFFE5484D.toInt()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        body.addView(TextView(this).apply {
            text = (if (emergency) "EMERGENCY" else "Welfare") + "  ·  ${r.id}  ·  " +
                DateUtils.getRelativeTimeSpanString(r.createdMs)
            setTypeface(typeface, Typeface.BOLD)
            if (emergency) setTextColor(red)
        })
        body.addView(TextView(this).apply {
            text = "From ${r.name} to ${EmsText.destination(r.dest, r.address)}"
            setPadding(0, dp(4), 0, dp(4))
        })
        body.addView(TextView(this).apply { text = r.text; textSize = 16f; setTextIsSelectable(true) })

        if (progress == null) {
            val m = EmsFormat.compose(r, patmobile.Patmobile.getCallsign(filesDir.absolutePath))
            body.addView(TextView(this).apply {
                text = "Subject: ${m.subject}"; alpha = .7f; textSize = 13f; setPadding(0, dp(6), 0, 0)
            })
            body.addView(LinearLayout(this).apply {
                setPadding(0, dp(8), 0, 0)
                addView(Button(this@EmsActivity).apply {
                    text = "Approve & queue"
                    if (emergency) setBackgroundColor(red)
                    setOnClickListener { approve(r, this) }
                })
                addView(Button(this@EmsActivity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "Decline"
                    setOnClickListener { decline(r) }
                }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            })
        } else {
            body.addView(TextView(this).apply {
                text = EmsText.progress(progress) + if (r.reason.isNotBlank()) ": ${r.reason}" else ""
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(6), 0, 0)
                when (progress) {
                    EmsProgress.SENT -> setTextColor(0xFF2E9E57.toInt())
                    EmsProgress.FAILED, EmsProgress.DECLINED -> setTextColor(red)
                    else -> {}
                }
            })
            r.replies.forEach { body.addView(replyView(r, it)) }
            body.addView(Button(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                text = "Delete"
                setOnClickListener { EmsHub.store.delete(r.id) }
            })
        }
        return MaterialCardView(this).apply {
            radius = dp(16).toFloat()
            cardElevation = 0f
            strokeWidth = dp(1)
            strokeColor = if (emergency && progress == null) red
            else MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant, 0x22000000)
            addView(body)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        }
    }

    /** A reply from the recipient, as it arrived (quoted text included). */
    private fun replyView(r: EmsRequest, p: EmsReply): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(8), dp(4), 0)
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(MaterialColors.getColor(this@EmsActivity, com.google.android.material.R.attr.colorSurfaceVariant, 0x11000000))
        }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        val shown = r.key.isNotEmpty() && !p.hidden
        addView(TextView(this@EmsActivity).apply {
            text = "Reply from ${p.from}  ·  ${DateUtils.getRelativeTimeSpanString(p.receivedMs)}\n" + when {
                r.key.isEmpty() -> "Not on the public page (request made before replies were supported)"
                p.hidden -> "Hidden from ${r.name}"
                else -> "Shown to ${r.name} on the public page"
            }
            setTypeface(typeface, Typeface.BOLD); textSize = 13f
        })
        addView(TextView(this@EmsActivity).apply {
            text = p.body; textSize = 15f; setTextIsSelectable(true); setPadding(0, dp(4), 0, 0)
            maxLines = 12; ellipsize = android.text.TextUtils.TruncateAt.END
            setOnClickListener { maxLines = if (maxLines == 12) Int.MAX_VALUE else 12 }
        })
        if (r.key.isNotEmpty()) addView(Button(this@EmsActivity, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = if (shown) "Hide from public page" else "Show on public page"
            setOnClickListener { EmsHub.store.setReplyHidden(r.id, p.mid, shown) }
        })
    }

    private fun approve(r: EmsRequest, button: Button) {
        button.isEnabled = false
        thread {
            val msg = try {
                EmsHub.approve(r.id)
                "Queued in Pat's outbox. It goes out on your next Winlink connect."
            } catch (e: Exception) {
                "Couldn't queue it: ${e.message}"
            }
            ui.post { toast(msg); render() }
        }
    }

    private fun decline(r: EmsRequest) {
        val reason = EditText(this).apply { hint = "Reason (optional)"; isSingleLine = true }
        AlertDialog.Builder(this)
            .setTitle("Decline this message?")
            .setMessage("${r.name} will see that it wasn't sent. You can add a short reason.")
            .setView(LinearLayout(this).apply { setPadding(dp(20), 0, dp(20), 0); addView(reason, -1, -2) })
            .setPositiveButton("Decline") { _, _ -> EmsHub.decline(r.id, reason.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun heading(t: String) = TextView(this).apply {
        text = t; textSize = 15f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(18), 0, 0)
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
