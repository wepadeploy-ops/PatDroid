package org.example.patandroid

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread

/**
 * Audio side of the built-in AFSK1200 packet modem: records from the USB
 * sound card (CM108/CM119/AIOC) into patmobile.feedAudio, and plays the
 * modem's transmit bursts on it with the CM108 GPIO keying PTT.
 */
class UsbAudioModem(ctx: Context, private val ptt: Cm108Ptt) : patmobile.AudioOut {

    private val am = ctx.getSystemService(AudioManager::class.java)
    private var rec: AudioRecord? = null
    private var track: AudioTrack? = null
    private var rxThread: Thread? = null
    @Volatile private var running = false
    private var written = 0L // frames handed to the AudioTrack so far

    var inRate = 48000; private set
    var outRate = 48000; private set
    var description = ""; private set

    /** Opens the USB sound card for input and output. Needs RECORD_AUDIO. */
    @SuppressLint("MissingPermission")
    fun start() {
        val inDev = usbDevice(AudioManager.GET_DEVICES_INPUTS)
            ?: throw IllegalStateException("no USB sound card input found")
        val outDev = usbDevice(AudioManager.GET_DEVICES_OUTPUTS)
            ?: throw IllegalStateException("no USB sound card output found")
        inRate = pickRate(inDev)
        outRate = pickRate(outDev)

        // UNPROCESSED (or VOICE_RECOGNITION) avoids AGC and noise suppression,
        // which would mangle the tones.
        val source = if (am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true")
            MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val r = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(format(inRate, AudioFormat.CHANNEL_IN_MONO))
            .setBufferSizeInBytes(maxOf(
                AudioRecord.getMinBufferSize(inRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
                inRate / 5 * 2))
            .build()
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release(); throw IllegalStateException("could not open USB audio input")
        }
        r.preferredDevice = inDev

        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN).build())
            .setAudioFormat(format(outRate, AudioFormat.CHANNEL_OUT_MONO))
            .setBufferSizeInBytes(maxOf(
                AudioTrack.getMinBufferSize(outRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT),
                outRate / 10 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.preferredDevice = outDev

        rec = r; track = t; running = true
        r.startRecording()
        t.play()
        rxThread = thread(name = "usb-audio-rx") { rxLoop(r) }
        description = "${inDev.productName} (rx $inRate Hz, tx $outRate Hz)"
    }

    private fun rxLoop(r: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = ByteArray(inRate / 50 * 2) // 20 ms
        while (running) {
            val n = r.read(buf, 0, buf.size)
            when {
                n == buf.size -> patmobile.Patmobile.feedAudio(buf)
                n > 0 -> patmobile.Patmobile.feedAudio(buf.copyOf(n))
                n < 0 -> { Log.w(TAG, "audio read error $n"); SystemClock.sleep(200) }
            }
            // Hear the radio: what comes in, except while we transmit (then the burst plays).
            if (n > 0 && !PatState.transmitting) AudioMonitor.feed(buf, n, inRate)
        }
    }

    /** Called by the Go modem for each burst: key, play, wait, unkey. */
    override fun transmit(pcm: ByteArray?) {
        val t = track ?: throw IllegalStateException("sound card closed")
        if (pcm == null || pcm.isEmpty()) return
        val frames = pcm.size / 2
        val playMs = frames * 1000L / outRate
        val keyedAt = SystemClock.elapsedRealtime()
        PatState.transmitting = true
        ptt.setPtt(true)
        AudioMonitor.feed(pcm, pcm.size, outRate, burst = true)
        try {
            var off = 0
            while (off < pcm.size && running) {
                val w = t.write(pcm, off, pcm.size - off, AudioTrack.WRITE_BLOCKING)
                if (w < 0) throw IllegalStateException("audio write error $w")
                off += w
            }
            written += frames
            waitUntilPlayed(t, playMs)
            Log.i(TAG, "TX: ${playMs} ms of audio, PTT held ${SystemClock.elapsedRealtime() - keyedAt} ms")
        } finally {
            ptt.setPtt(false)
            PatState.transmitting = false
        }
    }

    /**
     * Blocks until the last written frame has left the sound card. The
     * playback head only says the mixer has taken the audio; USB output
     * adds tens of ms after that, and unkeying then would chop the end of
     * the frame (its FCS), so the other station would discard it. The
     * presentation timestamp says when audio actually comes out.
     */
    private fun waitUntilPlayed(t: AudioTrack, playMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + playMs + 2000
        val ts = AudioTimestamp()
        var usedTimestamp = false
        while (running && SystemClock.elapsedRealtime() < deadline) {
            if (t.getTimestamp(ts)) {
                // Extrapolate a little past the last report, never far:
                // an old timestamp from before the burst would overshoot.
                val ageNs = (System.nanoTime() - ts.nanoTime).coerceIn(0, 40_000_000L)
                val presented = ts.framePosition + ageNs * outRate / 1_000_000_000L
                usedTimestamp = true
                if (presented >= written) break
            } else {
                val lag = (written - t.playbackHeadPosition.toLong()) and 0xFFFFFFFFL // wrapping uint32
                if (lag == 0L || lag >= 0x80000000L) break
            }
            SystemClock.sleep(5)
        }
        // Margin for the radio; without timestamps, also cover output latency.
        SystemClock.sleep(if (usedTimestamp) 30 else 150)
    }

    fun stop() {
        running = false
        runCatching { rec?.stop() }
        rxThread?.join(1000)
        runCatching { rec?.release() }
        runCatching { track?.pause(); track?.flush(); track?.release() }
        runCatching { ptt.setPtt(false) }
        rec = null; track = null; rxThread = null
    }

    private fun usbDevice(kind: Int): AudioDeviceInfo? = am.getDevices(kind).firstOrNull {
        it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
    }

    private fun pickRate(d: AudioDeviceInfo): Int {
        val rates = d.sampleRates
        return when {
            rates.isEmpty() || 48000 in rates -> 48000
            44100 in rates -> 44100
            else -> rates.max()
        }
    }

    private fun format(rate: Int, mask: Int) = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(mask).build()

    companion object {
        private const val TAG = "PatUsbAudio"

        fun soundCardPresent(ctx: Context): Boolean =
            ctx.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_INPUTS).any {
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
    }
}
