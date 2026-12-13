package org.example.patandroid

import android.os.Handler
import android.os.Looper

/** App-wide Pat server state, observed by activities on the main thread. */
object PatState {
    // Not 8080: other apps (e.g. EasyAPRS) listen there, and the readiness
    // probe would then mistake their server for Pat's. 28080 sits below the
    // kernel's ephemeral range (32768+), so outgoing sockets never take it.
    const val HTTP_ADDR = "127.0.0.1:28080"
    const val ORIGIN = "http://$HTTP_ADDR"
    const val WEB_URL = "$ORIGIN/"

    enum class Status { STOPPED, STARTING, RUNNING, FAILED }

    @Volatile var status: Status = Status.STOPPED
        private set
    @Volatile var lastError: String? = null
        private set

    /** Human-readable status of the packet TNC / PTT, shown in Radio settings. */
    @Volatile var packetStatus: String = "Off"
    @Volatile var pttStatus: String = "Off"
    @Volatile var varaStatus: String = "Off"
    /** The radio is keyed (any modem). Also told to patmobile, for the remote page's session map. */
    @Volatile var transmitting: Boolean = false
        set(v) {
            field = v
            runCatching { patmobile.Patmobile.setTransmitting(v) }
        }

    private val main = Handler(Looper.getMainLooper())
    private val observers = mutableSetOf<(Status) -> Unit>()
    private val logBuffer = ArrayDeque<String>()

    fun set(newStatus: Status, error: String? = null) {
        status = newStatus
        lastError = error
        main.post { observers.toList().forEach { it(newStatus) } }
    }

    fun observe(cb: (Status) -> Unit) { observers += cb; cb(status) }
    fun unobserve(cb: (Status) -> Unit) { observers -= cb }

    @Synchronized fun appendLog(line: String) {
        if (logBuffer.size >= 500) logBuffer.removeFirst()
        logBuffer.addLast(line)
    }
    @Synchronized fun recentLog(): String = logBuffer.joinToString("\n")
}
