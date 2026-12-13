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

    /** Hear the radio: play the sound card modem's RX and TX audio on the phone's speaker. */
    var listenEnabled: Boolean
        get() = p.getBoolean("listen_audio", false)
        set(v) = p.edit().putBoolean("listen_audio", v).apply()
    /** Its loudness, 1..100 %: separate from media volume, which also sets the packet TX level. */
    var listenVolumePct: Int
        get() = p.getInt("listen_volume", 60)
        set(v) = p.edit().putInt("listen_volume", v.coerceIn(1, 100)).apply()

    // ---- VARA FM and HF through the xara modem (on the same USB sound card) ----

    /** Runs xara for Pat's varafm or varahf transport. Uses the sound card, so not with SOUNDCARD packet. */
    var varaEnabled: Boolean
        get() = p.getBoolean("vara_enabled", false)
        set(v) = p.edit().putBoolean("vara_enabled", v).apply()
    /** VARA HF (an SSB radio, Pat's varahf transport) instead of VARA FM. */
    var varaHf: Boolean
        get() = p.getBoolean("vara_hf", false)
        set(v) = p.edit().putBoolean("vara_hf", v).apply()
    /** The Mercury modem instead of xara, on Pat's varahf transport (with varaHf). */
    var mercury: Boolean
        get() = p.getBoolean("mercury_hf", false)
        set(v) = p.edit().putBoolean("mercury_hf", v).apply()
    /** The sound card modem varaEnabled runs, for messages. */
    val varaModeName: String
        get() = if (mercury) "Mercury HF" else XaraModem.modeName(this)
    /** VARA HF default and listening bandwidth, Hz: 500, 2300 or 2750. Pat sets it per call from the RMS list. */
    var varaHfBandwidth: Int
        get() = p.getInt("vara_hf_bw", 2300).let { if (it in HF_BANDWIDTHS) it else 2300 }
        set(v) = p.edit().putInt("vara_hf_bw", if (v in HF_BANDWIDTHS) v else 2300).apply()
    /** FM wide (12.5/25 kHz radios with flat audio) instead of narrow. */
    var varaFmWide: Boolean
        get() = p.getBoolean("vara_fm_wide", false)
        set(v) = p.edit().putBoolean("vara_fm_wide", v).apply()
    /** TX drive, dB below full scale (-30..0). */
    var varaDriveDb: Int
        get() = p.getInt("vara_drive_db", -15)
        set(v) = p.edit().putInt("vara_drive_db", v.coerceIn(-30, 0)).apply()
    /** Time the radio needs to switch to transmit, before audio starts. */
    var varaPttLeadMs: Int
        get() = p.getInt("vara_ptt_lead_ms", 250)
        set(v) = p.edit().putInt("vara_ptt_lead_ms", v.coerceIn(0, 1000)).apply()
    /** Phone USB audio plus radio switching delay (xara's --audio-latency-ms). */
    var varaLatencyMs: Int
        get() = p.getInt("vara_latency_ms", 250)
        set(v) = p.edit().putInt("vara_latency_ms", v.coerceIn(0, 1000)).apply()
    /** High Speed (registered VARA levels): only for holders of a VARA licence. Off by default. */
    var varaHighSpeed: Boolean
        get() = p.getBoolean("vara_high_speed", false)
        set(v) = p.edit().putBoolean("vara_high_speed", v).apply()

    companion object {
        val HF_BANDWIDTHS = listOf(500, 2300, 2750)
    }
}
