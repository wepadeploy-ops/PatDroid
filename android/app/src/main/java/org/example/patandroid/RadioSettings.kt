package org.example.patandroid

import android.content.Context

/** Radio interface settings (packet TNC + PTT), stored on the Android side. */
class RadioSettings(ctx: Context) {
    private val p = ctx.getSharedPreferences("radio", Context.MODE_PRIVATE)

    /** SOUNDCARD: built-in AFSK1200 modem on the CM108/AIOC USB sound card. */
    enum class PacketMode { OFF, BLUETOOTH, NETWORK, SOUNDCARD }

    /** Sound card modem transmit level, % of full scale. */
    var txLevelPct: Int
        get() = p.getInt("tx_level", 50)
        set(v) = p.edit().putInt("tx_level", v.coerceIn(1, 100)).apply()

    var packetMode: PacketMode
        get() = runCatching { PacketMode.valueOf(p.getString("packet_mode", "OFF")!!) }.getOrDefault(PacketMode.OFF)
        set(v) = p.edit().putString("packet_mode", v.name).apply()

    /** Bonded Bluetooth TNC (MAC address) and its display name. */
    var btAddress: String
        get() = p.getString("bt_address", "")!!
        set(v) = p.edit().putString("bt_address", v).apply()
    var btName: String
        get() = p.getString("bt_name", "")!!
        set(v) = p.edit().putString("bt_name", v).apply()

    /** Network KISS TNC, host:port (e.g. Direwolf on 192.168.1.20:8001). */
    var networkKiss: String
        get() = p.getString("net_kiss", "")!!
        set(v) = p.edit().putString("net_kiss", v).apply()

    var paclen: Int
        get() = p.getInt("paclen", 128)
        set(v) = p.edit().putInt("paclen", v).apply()
    var baud: Int
        get() = p.getInt("baud", 1200)
        set(v) = p.edit().putInt("baud", v).apply()
    /** KISS TXDELAY in ms sent to the TNC; 0 = keep the TNC's own setting. */
    var txDelayMs: Int
        get() = p.getInt("txdelay_ms", 0)
        set(v) = p.edit().putInt("txdelay_ms", v).apply()

    var pttEnabled: Boolean
        get() = p.getBoolean("ptt_enabled", false)
        set(v) = p.edit().putBoolean("ptt_enabled", v).apply()
    /** CM108 GPIO pin used for PTT (1-8). Most interfaces use GPIO3. */
    var cm108Gpio: Int
        get() = p.getInt("cm108_gpio", 3)
        set(v) = p.edit().putInt("cm108_gpio", v.coerceIn(1, 8)).apply()
    /** Transmit watchdog: PTT is forced off after this many seconds. */
    var pttWatchdogSec: Int
        get() = p.getInt("ptt_watchdog", 120)
        set(v) = p.edit().putInt("ptt_watchdog", v.coerceIn(5, 600)).apply()
}
