package org.example.patandroid

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import io.github.x0rro.xara.Native
import kotlin.concurrent.thread

/**
 * "Hear the radio": plays what the sound card modem hears, and what it sends
 * while keyed, on the phone's own speaker. The packet modem feeds it from its
 * audio loops; for VARA it reads xara's audio tap (patches/xara).
 *
 * Its loudness is its own setting, not the phone's media volume: that one
 * also sets the packet modem's TX level on the USB sound card.
 */
object AudioMonitor {
    private const val TAG = "PatMonitor"
    private const val RATE = 48000

    @Volatile private var track: AudioTrack? = null
    @Volatile private var xaraPump: Thread? = null
    @Volatile private var xaraOn = false

    val running: Boolean get() = track != null

    /** Opens the speaker. [volumePct] 1..100. Safe to call when already running. */
    @Synchronized
    fun start(ctx: Context, volumePct: Int) {
        stop()
        val am = ctx.getSystemService(AudioManager::class.java)
        val speaker = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            // Small: what does not fit is dropped, so the sound stays close to the radio.
            .setBufferSizeInBytes(RATE / 4 * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        // Not the USB sound card: that is the radio's input.
        if (speaker != null) t.preferredDevice = speaker
        t.setVolume(volumePct.coerceIn(1, 100) / 100f)
        t.play()
        track = t
        Log.i(TAG, "listening on ${speaker?.productName ?: "default output"} at $volumePct%")
    }

    /** Changes the loudness while running. */
    fun setVolume(pct: Int) { track?.setVolume(pct.coerceIn(1, 100) / 100f) }

    /** 16-bit little-endian mono PCM at [rate] Hz, from the packet modem. Never blocks. */
    fun feed(pcm: ByteArray, len: Int, rate: Int, burst: Boolean = false) {
        val t = track ?: return
        val n = len / 2
        val s = ShortArray(n) { i -> ((pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)).toShort() }
        play(t, if (rate == RATE) s else resample(s, rate), burst = burst)
    }

    // Packet TX bursts are seconds long: written on their own thread, waiting for room.
    private val bursts = java.util.concurrent.Executors.newSingleThreadExecutor()

    /**
     * Live audio arrives exactly as fast as it plays, so a backlog would stay for
     * good as delay: it never waits, and what doesn't fit the small buffer is dropped.
     */
    private fun play(t: AudioTrack, s: ShortArray, n: Int = s.size, burst: Boolean = false) {
        if (burst) {
            bursts.execute { runCatching { if (track === t) t.write(s, 0, n, AudioTrack.WRITE_BLOCKING) } }
            return
        }
        runCatching { t.write(s, 0, n, AudioTrack.WRITE_NON_BLOCKING) }
    }

    private fun resample(s: ShortArray, rate: Int): ShortArray {
        val out = ShortArray((s.size.toLong() * RATE / rate).toInt())
        for (i in out.indices) out[i] = s[minOf(s.size - 1, (i.toLong() * rate / RATE).toInt())]
        return out
    }

    /** Starts reading xara's audio tap (VARA). Needs [start] first, and xara running. */
    fun startXara() {
        if (track == null || xaraOn) return
        val ok = runCatching { Native.listen(true); true }.getOrElse {
            // A libxara_ffi.so built without patches/xara: no tap to read.
            PatState.appendLog("Hear the radio: this build's VARA modem has no audio tap")
            false
        }
        if (!ok) return
        xaraOn = true
        xaraPump = thread(name = "xara-listen", isDaemon = true) {
            val buf = ShortArray(4800) // 100 ms
            while (xaraOn) {
                val n = runCatching { Native.listenRead(buf, 200) }.getOrDefault(-1)
                if (n < 0) break
                val t = track ?: break
                if (n > 0) play(t, buf, n)
            }
        }
    }

    @Synchronized
    fun stop() {
        if (xaraOn) {
            xaraOn = false
            runCatching { Native.listen(false) }
            xaraPump?.join(500)
        }
        xaraPump = null
        val t = track ?: return
        track = null
        runCatching { t.pause(); t.flush(); t.release() }
    }
}
