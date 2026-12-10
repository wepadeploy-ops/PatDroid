package org.example.patandroid

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar

/** Hosts Pat's own web UI in a WebView once the service reports RUNNING. */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var overlay: LinearLayout
    private lateinit var statusText: TextView
    private var loaded = false

    private val observer: (PatState.Status) -> Unit = { render(it) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!patmobile.Patmobile.hasCallsign(filesDir.absolutePath)) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish(); return
        }

        val toolbar = MaterialToolbar(this).apply { title = getString(R.string.app_name) }
        setSupportActionBar(toolbar)

        web = WebView(this).apply {
            settings.javaScriptEnabled = true      // Pat's UI is a JS app
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            webViewClient = object : WebViewClient() {
                // Keep Pat pages in the WebView; open external links in the browser.
                override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                    val host = req.url.host
                    if (host == "127.0.0.1" || host == "localhost") return false
                    startActivity(Intent(Intent.ACTION_VIEW, req.url)); return true
                }
            }
        }
        statusText = TextView(this).apply { text = getString(R.string.starting); setPadding(48, 24, 48, 0) }
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(ProgressBar(this@MainActivity))
            addView(statusText)
        }
        val content = FrameLayout(this).apply {
            addView(web); addView(overlay)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar)
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })

        requestNotificationPermission()
        PatService.start(this)
    }

    override fun onStart() { super.onStart(); if (::web.isInitialized) PatState.observe(observer) }
    override fun onStop() { PatState.unobserve(observer); super.onStop() }

    private fun render(s: PatState.Status) {
        when (s) {
            PatState.Status.RUNNING -> {
                overlay.visibility = View.GONE
                if (!loaded) { web.loadUrl(PatState.WEB_URL); loaded = true }
            }
            PatState.Status.STARTING -> {
                overlay.visibility = View.VISIBLE; statusText.text = getString(R.string.starting)
            }
            PatState.Status.FAILED -> {
                overlay.visibility = View.VISIBLE
                statusText.text = getString(R.string.start_failed, PatState.lastError ?: "?")
                loaded = false
            }
            PatState.Status.STOPPED -> { loaded = false }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Station setup")
        menu.add(0, 5, 0, "Radio: packet TNC & PTT")
        menu.add(0, 2, 1, "Reload")
        menu.add(0, 3, 2, "Abort connection")
        menu.add(0, 4, 3, "Stop Pat & exit")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> startActivity(Intent(this, SetupActivity::class.java))
            5 -> startActivity(Intent(this, RadioSettingsActivity::class.java))
            2 -> web.reload()
            3 -> patmobile.Patmobile.abortConnection(false)
            4 -> { PatService.start(this, PatService.ACTION_STOP); finishAndRemoveTask() }
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
    }

    @Suppress("unused")
    private fun openExternal(url: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
}
