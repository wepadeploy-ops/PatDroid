package org.example.patandroid

import android.content.Context
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Pat's web UI on the phone's Wi-Fi / hotspot address, behind a password
 * (patmobile/remote.go). Off by default. Runs while Pat runs.
 */
object RemoteAccess {
    const val PORT = 8091 // not 8080 (EasyAPRS) or 8090 (emergency page)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("remote", Context.MODE_PRIVATE)

    fun enabled(ctx: Context) = prefs(ctx).getBoolean("enabled", false)
    fun hasPassword(ctx: Context) = prefs(ctx).getString("hash", "").orEmpty().isNotEmpty()

    /** Saves the settings. [password] null keeps the current one. Slow (key stretching): not on the UI thread. */
    fun save(ctx: Context, enabled: Boolean, password: String?) {
        val e = prefs(ctx).edit().putBoolean("enabled", enabled)
        if (password != null) e.putString("hash", patmobile.Patmobile.remoteHashPassword(password))
        e.apply()
    }

    @Volatile var error: String? = null
        private set

    /** Starts or stops the server to match the settings and whether Pat runs. */
    fun apply(ctx: Context, patRunning: Boolean) {
        val hash = prefs(ctx).getString("hash", "").orEmpty()
        if (patRunning && enabled(ctx) && hash.isNotEmpty()) {
            error = try {
                patmobile.Patmobile.startRemote("0.0.0.0:$PORT", PatState.HTTP_ADDR, hash, PatTheme.remoteScript(ctx)); null
            } catch (e: Exception) {
                "Could not open port $PORT: ${e.message}"
            }
        } else {
            patmobile.Patmobile.stopRemote()
            error = null
        }
    }

    val running: Boolean get() = patmobile.Patmobile.remoteRunning()

    fun urls(): List<String> = lanAddresses().map { "http://$it:$PORT" }

    /** The phone's Wi-Fi / hotspot IPv4 addresses. */
    fun lanAddresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
    } catch (_: Exception) {
        emptyList()
    }
}
