package org.example.patandroid

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.appbar.MaterialToolbar
import kotlin.concurrent.thread

/** Hosts Pat's own web UI in a WebView once the service reports RUNNING. */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var toolbar: MaterialToolbar
    private lateinit var overlay: LinearLayout
    private lateinit var statusText: TextView
    private var loaded = false

    private val observer: (PatState.Status) -> Unit = { render(it) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        PatTheme.applyNightMode(this) // before super: native screens start in the right theme
        super.onCreate(savedInstanceState)

        if (!patmobile.Patmobile.hasCallsign(filesDir.absolutePath)) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish(); return
        }

        toolbar = MaterialToolbar(this).apply {
            title = getString(R.string.app_name)
            logo = ContextCompat.getDrawable(this@MainActivity, R.drawable.ic_toolbar_logo)
            overflowIcon = ContextCompat.getDrawable(this@MainActivity, R.drawable.ic_menu)?.mutate()
        }
        setSupportActionBar(toolbar)

        web = WebView(this).apply {
            settings.javaScriptEnabled = true      // Pat's UI is a JS app
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            // Name the app to tile servers (OpenStreetMap's usage policy), for the session map.
            settings.userAgentString = settings.userAgentString + " PatDroid/" +
                runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty()
            // Theme bridge for the injected script (current theme, and the page's switch).
            addJavascriptInterface(ThemeBridge(), "PatAndroidTheme")
            webViewClient = object : WebViewClient() {
                // Keep Pat pages in the WebView; open external links in the browser.
                override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                    val host = req.url.host
                    if (host == "127.0.0.1" || host == "localhost") return false
                    startActivity(Intent(Intent.ACTION_VIEW, req.url)); return true
                }
                // Fallback for WebViews without document-start scripts (the
                // script ignores a second run).
                override fun onPageCommitVisible(v: WebView, url: String) = injectTheme(v)
                override fun onPageFinished(v: WebView, url: String) = injectTheme(v)
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            // Runs before Pat's page paints: no flash of the old light theme.
            WebViewCompat.addDocumentStartJavaScript(web, PatTheme.script(this), setOf(PatState.ORIGIN))
            docStartScript = true
        }
        statusText = TextView(this).apply { text = getString(R.string.starting); setPadding(48, 24, 48, 0) }
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(ProgressBar(this@MainActivity))
            addView(statusText)
        }
        val content = FrameLayout(this).apply {
            // Qualified: inside apply, bare `overlay` is View.getOverlay().
            addView(web); addView(this@MainActivity.overlay)
        }
        setFullScreenContent(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar)
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Back first closes whatever is open on the page (a message, the
                // composer, a dialog, the log or a menu), like in a mail app.
                web.evaluateJavascript(CLOSE_TOP_JS) { r ->
                    if (r == "\"closed\"") return@evaluateJavascript
                    if (web.canGoBack()) web.goBack() else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })

        applyNativeTheme()
        requestNotificationPermission()
        PatService.start(this)
    }

    // ---- theme -------------------------------------------------------------------

    private var docStartScript = false

    private fun injectTheme(v: WebView) {
        if (!docStartScript && v.url?.startsWith(PatState.ORIGIN) == true) {
            v.evaluateJavascript(PatTheme.script(this), null)
        }
    }

    /** Colors the native chrome to match the page theme. */
    private fun applyNativeTheme() {
        val p = PatTheme.palette(this)
        toolbar.setBackgroundColor(p.surface)
        toolbar.setTitleTextColor(p.fg)
        toolbar.overflowIcon?.setTint(p.fg)
        window.decorView.setBackgroundColor(p.surface) // the band beside the camera cutout
        web.setBackgroundColor(p.bg)                   // no white flash between pages
        overlay.setBackgroundColor(p.bg)
        statusText.setTextColor(p.fg)
    }

    /** Applies the saved theme to native screens and the open page. */
    private fun applyTheme() {
        applyNativeTheme()
        val t = if (PatTheme.isDark(this)) "dark" else "light"
        web.evaluateJavascript("window.__patTheme && window.__patTheme.set('$t')", null)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // uiMode is handled here (no activity restart, the page stays loaded):
        // the system dark mode or our own night mode changed.
        if (::web.isInitialized) applyTheme()
    }

    private fun chooseTheme() {
        val modes = PatTheme.Mode.entries
        AlertDialog.Builder(this)
            .setTitle("Theme")
            .setSingleChoiceItems(modes.map { it.label }.toTypedArray(), modes.indexOf(PatTheme.mode(this))) { d, i ->
                PatTheme.setMode(this, modes[i])
                applyTheme()
                d.dismiss()
            }
            .show()
    }

    /** Called by the injected script (on a WebView thread). */
    private inner class ThemeBridge {
        @JavascriptInterface
        fun current(): String = if (PatTheme.isDark(this@MainActivity)) "dark" else "light"

        /** The page's sun/moon switch was tapped. */
        @JavascriptInterface
        fun set(theme: String) = runOnUiThread {
            PatTheme.setMode(this@MainActivity, if (theme == "dark") PatTheme.Mode.DARK else PatTheme.Mode.LIGHT)
            applyNativeTheme()
        }

        /** The radio is keyed: the session map points its line at the gateway. */
        @JavascriptInterface
        fun transmitting(): Boolean = PatState.transmitting
    }

    override fun onDestroy() {
        // Free the page with the activity: otherwise each closed window leaves a live page behind.
        if (::web.isInitialized) {
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            web.destroy()
        }
        super.onDestroy()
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

    // One menu for the app and Pat: the page's own hamburger menu is hidden
    // (pat-mail.css), and the items it had that the page has no button for are here.
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(PAT, 10, 0, "Connect…")
        menu.add(PAT, 11, 1, "Position report…")
        menu.add(0, 8, 2, "Emergency messages")
        menu.add(0, 14, 2, "Remote access (Wi-Fi)")
        menu.add(0, 6, 3, "Download Winlink forms")
        menu.add(0, 1, 4, "Station setup")
        menu.add(0, 5, 5, "Radio: packet, VARA & PTT")
        menu.add(PAT, 12, 6, "Advanced Pat settings")
        menu.add(0, 7, 7, "Theme: light / dark")
        menu.add(0, 2, 8, "Reload")
        menu.add(0, 3, 9, "Abort connection")
        menu.add(PAT, 13, 10, "About Pat")
        menu.add(0, 4, 11, "Stop Pat & exit")
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.setGroupVisible(PAT, loaded) // these need Pat's page
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> startActivity(Intent(this, SetupActivity::class.java))
            5 -> startActivity(Intent(this, RadioSettingsActivity::class.java))
            6 -> downloadForms()
            7 -> chooseTheme()
            8 -> startActivity(Intent(this, EmsActivity::class.java))
            14 -> startActivity(Intent(this, RemoteAccessActivity::class.java))
            10 -> openPatDialog("#connectModal")
            11 -> openPatDialog("#posModal")
            12 -> web.loadUrl(PatState.ORIGIN + "/ui/config")
            13 -> openPatDialog("#aboutModal")
            2 -> web.reload()
            3 -> patmobile.Patmobile.abortConnection(false)
            4 -> { PatService.start(this, PatService.ACTION_STOP); finishAndRemoveTask() }
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    /** Opens one of the mailbox page's dialogs through its (hidden) menu link. */
    private fun openPatDialog(target: String) {
        web.evaluateJavascript(
            "(function(){var a=document.querySelector('.navbar a[data-target=\"$target\"]');" +
                "if(a)a.click();else location.href='/ui';})()", null
        )
    }

    /** Fetches the latest Winlink standard templates/forms into Pat's forms folder. */
    private fun downloadForms() {
        if (!patmobile.Patmobile.isRunning()) {
            Toast.makeText(this, "Pat is not running", Toast.LENGTH_SHORT).show(); return
        }
        Toast.makeText(this, "Downloading Winlink forms…", Toast.LENGTH_SHORT).show()
        thread(name = "forms-update") {
            val msg = try {
                patmobile.Patmobile.updateForms(180_000)
            } catch (e: Exception) {
                e.message ?: "Forms download failed"
            }
            runOnUiThread {
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                if (loaded) web.reload()
            }
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
    }

    private companion object {
        const val PAT = 1 // menu group: items that act on Pat's page

        /** Closes the topmost open thing on Pat's page; returns "closed" if there was one. */
        const val CLOSE_TOP_JS = """(function(){
            var m = document.querySelectorAll('.modal.in');
            if (m.length) {
                var x = m[m.length - 1].querySelector('[data-dismiss="modal"]');
                if (x) { x.click(); return 'closed'; }
            }
            var dd = document.querySelector('.open > [data-toggle="dropdown"]');
            if (dd) { dd.click(); return 'closed'; }
            var log = document.querySelector('.footer.pm-open #pm-log-bar');
            if (log) { log.click(); return 'closed'; }
            return '';
        })()"""
    }

    @Suppress("unused")
    private fun openExternal(url: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
}
