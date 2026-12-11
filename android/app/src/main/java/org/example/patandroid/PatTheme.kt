package org.example.patandroid

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import org.json.JSONObject

/**
 * Light/dark theme for the whole app: the native screens (AppCompat
 * DayNight) and Pat's web UI (pat-theme.css/js, injected into the WebView).
 */
object PatTheme {
    enum class Mode(val label: String) { SYSTEM("Follow system"), LIGHT("Light"), DARK("Dark") }

    /** Native colors matching pat-theme.css, so toolbar and page look like one surface. */
    data class Palette(val bg: Int, val surface: Int, val fg: Int, val muted: Int)
    private val LIGHT = Palette(0xFFF4F6FA.toInt(), 0xFFFFFFFF.toInt(), 0xFF111827.toInt(), 0xFF6B7280.toInt())
    private val DARK = Palette(0xFF0F1115.toInt(), 0xFF171A21.toInt(), 0xFFE6E8EC.toInt(), 0xFF9AA3B2.toInt())

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE)

    fun mode(ctx: Context): Mode =
        runCatching { Mode.valueOf(prefs(ctx).getString("theme", Mode.SYSTEM.name)!!) }.getOrDefault(Mode.SYSTEM)

    /** Saves the mode and applies it to all native screens. */
    fun setMode(ctx: Context, m: Mode) {
        prefs(ctx).edit().putString("theme", m.name).apply()
        applyNightMode(ctx)
    }

    fun applyNightMode(ctx: Context) = AppCompatDelegate.setDefaultNightMode(
        when (mode(ctx)) {
            Mode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            Mode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            Mode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
        }
    )

    fun isDark(ctx: Context): Boolean = when (mode(ctx)) {
        Mode.LIGHT -> false
        Mode.DARK -> true
        Mode.SYSTEM -> (ctx.applicationContext.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    fun palette(ctx: Context) = if (isDark(ctx)) DARK else LIGHT

    @Volatile private var script: String? = null

    /** pat-theme.js with pat-theme.css embedded, ready for the WebView. */
    fun script(ctx: Context): String = script ?: run {
        val a = ctx.assets
        val css = a.open("pat-theme.css").bufferedReader().use { it.readText() }
        val js = a.open("pat-theme.js").bufferedReader().use { it.readText() }
        js.replace("__CSS__", JSONObject.quote(css)).also { script = it }
    }
}
