package org.example.patandroid

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Android's media volume also applies to what VARA and Mercury send to the radio:
 * turned down with the phone's volume keys, the radio is keyed with no audio.
 * While one of them runs it is held at full, so that TX drive alone sets the
 * level, and it is put back when the modem stops.
 *
 * Android keeps one media volume per output. While "Hear the radio" plays, the
 * volume keys and these calls act on the phone's speaker, so then it keeps off.
 */
object RadioVolume {
    private const val TAG = "PatVolume"
    private const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
    private const val EXTRA_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
    private const val STREAM = AudioManager.STREAM_MUSIC

    private var before = -1
    private var receiver: BroadcastReceiver? = null

    /** Call before the modem opens the sound card, with the monitor stopped. */
    @Synchronized
    fun hold(ctx: Context) {
        val app = ctx.applicationContext
        val am = app.getSystemService(AudioManager::class.java)
        if (receiver == null) {
            if (!toUsb(am)) { Log.w(TAG, "media does not play on the USB sound card: volume left alone"); return }
            before = am.getStreamVolume(STREAM)
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    if (i.getIntExtra(EXTRA_STREAM, -1) == STREAM) setFull(am)
                }
            }
            ContextCompat.registerReceiver(app, r, IntentFilter(VOLUME_CHANGED), ContextCompat.RECEIVER_EXPORTED)
            receiver = r
        }
        setFull(am)
        val now = am.getStreamVolume(STREAM); val max = am.getStreamMaxVolume(STREAM)
        Log.i(TAG, "USB media volume $before -> $now of $max")
        if (now < max) PatState.appendLog(
            "Android limits the sound card's volume to $now of $max: the radio may get little or no TX audio. " +
                "Turn the media volume up with the phone's volume keys."
        )
    }

    /** Call after the modem has stopped, with the monitor stopped. */
    @Synchronized
    fun release(ctx: Context) {
        val app = ctx.applicationContext
        receiver?.let { runCatching { app.unregisterReceiver(it) } } ?: return
        receiver = null
        val am = app.getSystemService(AudioManager::class.java)
        if (before >= 0 && toUsb(am)) runCatching { am.setStreamVolume(STREAM, before, 0) }
        before = -1
    }

    private fun setFull(am: AudioManager) {
        if (AudioMonitor.running || !toUsb(am)) return
        val max = am.getStreamMaxVolume(STREAM)
        if (am.getStreamVolume(STREAM) < max) runCatching { am.setStreamVolume(STREAM, max, 0) }
            .onFailure { Log.w(TAG, "set volume", it) }
    }

    private fun toUsb(am: AudioManager): Boolean {
        fun usb(d: AudioDeviceInfo) = d.type == AudioDeviceInfo.TYPE_USB_HEADSET || d.type == AudioDeviceInfo.TYPE_USB_DEVICE
        if (Build.VERSION.SDK_INT >= 33) return am.getAudioDevicesForAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        ).any(::usb)
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any(::usb)
    }
}
