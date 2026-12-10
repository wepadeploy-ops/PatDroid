package org.example.patandroid

import android.os.Handler
import android.os.Looper

/** App-wide Pat server state, observed by activities on the main thread. */
object PatState {
    const val HTTP_ADDR = "127.0.0.1:8080"
    const val WEB_URL = "http://$HTTP_ADDR/"

    enum class Status { STOPPED, STARTING, RUNNING, FAILED }

    @Volatile var status: Status = Status.STOPPED
        private set
    @Volatile var lastError: String? = null
        private set

    /** Human-readable status of the packet TNC / PTT, shown in Radio settings. */
    @Volatile var packetStatus: String = "Off"
    @Volatile var pttStatus: String = "Off"
    @Volatile var transmitting: Boolean = false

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
