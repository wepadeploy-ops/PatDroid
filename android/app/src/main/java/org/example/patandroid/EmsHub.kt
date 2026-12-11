package org.example.patandroid

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** App-wide emergency message service: the queue, the public page server and notifications. */
object EmsHub {
    const val PORT = 8090 // not 8080: EasyAPRS serves its pages there

    private lateinit var app: Context
    lateinit var store: EmsStore
        private set
    private var server: EmsServer? = null
    @Volatile var serverError: String? = null
        private set

    @Synchronized
    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        store = EmsStore(JsonEmsStorage(app.filesDir))
    }

    private fun prefs() = app.getSharedPreferences("ems", Context.MODE_PRIVATE)

    /** Whether the public page is switched on (it then runs while Pat runs). */
    var enabled: Boolean
        get() = prefs().getBoolean("enabled", false)
        set(v) { prefs().edit().putBoolean("enabled", v).apply() }

    val running: Boolean get() = server != null

    /** Starts or stops the public page to match [enabled] and whether Pat is running. */
    @Synchronized
    fun applyServer(patRunning: Boolean) {
        watchReplies(patRunning)
        val want = enabled && patRunning
        if (want == (server != null)) return
        server?.stop()
        server = null
        serverError = null
        if (!want) return
        try {
            server = EmsServer(app, PORT).also { it.start() }
        } catch (e: Exception) {
            serverError = "Could not open port $PORT: ${e.message}"
            Log.w(TAG, "EMS server", e)
        }
    }

    // ---- replies ----------------------------------------------------------------------

    private var replyWatcher: ScheduledExecutorService? = null
    /** Inbox messages already looked at (this process). */
    private val seenInbox = HashSet<String>()

    /**
     * While Pat runs, looks in its inbox every 20 s for replies to approved
     * requests (Pat only receives mail during a connection, so this is cheap:
     * only files newer than the oldest approval are opened).
     */
    @Synchronized
    private fun watchReplies(on: Boolean) {
        if (on == (replyWatcher != null)) return
        replyWatcher?.shutdownNow()
        replyWatcher = null
        if (on) {
            replyWatcher = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "ems-replies").apply { isDaemon = true }
            }.also { it.scheduleWithFixedDelay(::checkReplies, 3, 20, TimeUnit.SECONDS) }
        }
    }

    fun checkReplies() {
        try {
            val waiting = store.requests.filter { it.state == EmsState.APPROVED && it.mid.isNotEmpty() }
            if (waiting.isEmpty() || !patmobile.Patmobile.isRunning()) return
            val since = waiting.minOf { it.decidedMs } - 60_000
            val arr = JSONArray(patmobile.Patmobile.inboxSince(since))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val mid = o.optString("mid")
                if (mid.isEmpty() || !synchronized(seenInbox) { seenInbox.add(mid) }) continue
                val m = InboxMessage(mid, o.optString("from"), o.optString("subject"), o.optString("body"), o.optLong("received"))
                store.addReply(m)?.let { r ->
                    Log.i(TAG, "Reply ${m.mid} from ${m.from} for request ${r.id}")
                    notifyReply(r, r.replies.last())
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Checking for replies", e)
        }
    }

    /** Puts the request in Pat's outbox. Throws (e.g. Pat not running); the request then stays pending. */
    fun approve(id: String): EmsRequest? {
        val operator = patmobile.Patmobile.getCallsign(app.filesDir.absolutePath)
        return store.approve(id, operator) { m -> patmobile.Patmobile.queueMessage(m.to, m.subject, m.body) }
            .also { if (store.pendingCount == 0) cancelNotification() }
    }

    fun decline(id: String, reason: String) = store.decline(id, reason)
        .also { if (store.pendingCount == 0) cancelNotification() }

    fun progress(r: EmsRequest): EmsProgress {
        val p = EmsFormat.progress(r) { patmobile.Patmobile.messageFolder(r.mid) }
        if (p == EmsProgress.SENT && r.sentMs == 0L) store.markSent(r.id)
        return p
    }

    /** http://<address>:8090/ems for each Wi-Fi / hotspot address of the phone. */
    fun urls(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
            .map { "http://${it.hostAddress}:$PORT/ems" }
            .distinct()
    } catch (_: Exception) {
        emptyList()
    }

    // ---- notifications -----------------------------------------------------------------

    private const val CHANNEL = "ems"
    private const val NOTIF_ID = 400
    private const val REPLY_NOTIF_ID = 401

    private fun canNotify(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        if (Build.VERSION.SDK_INT >= 26) {
            app.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Emergency message requests", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        return true
    }

    private fun openEms(code: Int) = PendingIntent.getActivity(
        app, code,
        Intent(app, EmsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** A reply to an approved request arrived; it is now on the person's page. */
    @SuppressLint("MissingPermission")
    fun notifyReply(r: EmsRequest, reply: EmsReply) {
        if (!canNotify()) return
        val text = EmsFormat.replyText(reply.body)
        val n = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_pat)
            .setContentTitle("Reply for ${r.name} (${r.id})")
            .setContentText("From ${reply.from}: $text")
            .setStyle(NotificationCompat.BigTextStyle().bigText("From ${reply.from}:\n$text"))
            .setSubText(if (r.key.isNotEmpty()) "Shown on their page" else null)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(openEms(REPLY_NOTIF_ID))
            .build()
        runCatching { NotificationManagerCompat.from(app).notify(REPLY_NOTIF_ID, n) }
    }

    /** A request arrived on the public page and waits for the operator. */
    @SuppressLint("MissingPermission")
    fun notifyRequest(r: EmsRequest) {
        if (!canNotify()) return
        val open = openEms(NOTIF_ID)
        val emergency = r.kind == EmsKind.EMERGENCY
        val title = (if (emergency) "EMERGENCY: " else "") + "Message request from ${r.name}"
        val text = "To ${EmsText.destination(r.dest, r.address)}: ${r.text}"
        val pending = store.pendingCount
        val n = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_pat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSubText(if (pending > 1) "$pending waiting for approval" else null)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { NotificationManagerCompat.from(app).notify(NOTIF_ID, n) }
    }

    fun cancelNotification() {
        if (::app.isInitialized) NotificationManagerCompat.from(app).cancel(NOTIF_ID)
    }

    private const val TAG = "PatEms"
}

/** Stores requests as JSON in app storage. Writes happen on a background thread. */
class JsonEmsStorage(dir: File) : EmsStorage {
    private val file = File(dir, "ems.json")
    private val writer = Executors.newSingleThreadExecutor()

    override fun load(): List<EmsRequest> {
        if (!file.exists()) return emptyList()
        return try {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                runCatching {
                    EmsRequest(
                        id = o.getString("id"),
                        createdMs = o.getLong("created"),
                        name = o.getString("name"),
                        kind = EmsKind.valueOf(o.getString("kind")),
                        dest = EmsDest.valueOf(o.getString("dest")),
                        address = o.getString("address"),
                        text = o.getString("text"),
                        lang = o.optString("lang", "en"),
                        state = EmsState.valueOf(o.getString("state")),
                        decidedMs = o.optLong("decided", 0),
                        reason = o.optString("reason", ""),
                        mid = o.optString("mid", ""),
                        sentMs = o.optLong("sent", 0),
                        key = o.optString("key", ""),
                        replies = o.optJSONArray("replies")?.let { a ->
                            (0 until a.length()).map { j ->
                                val p = a.getJSONObject(j)
                                EmsReply(
                                    p.getString("mid"), p.getString("from"), p.getLong("received"),
                                    p.optString("subject"), p.optString("body"), p.optBoolean("hidden"),
                                )
                            }
                        }.orEmpty(),
                    )
                }.getOrNull()
            }
        } catch (e: Exception) {
            Log.w("PatEms", "Could not read emergency messages", e)
            emptyList()
        }
    }

    override fun save(requests: List<EmsRequest>) {
        writer.execute {
            try {
                val arr = JSONArray()
                requests.forEach { r ->
                    arr.put(JSONObject().apply {
                        put("id", r.id); put("created", r.createdMs); put("name", r.name)
                        put("kind", r.kind.name); put("dest", r.dest.name); put("address", r.address)
                        put("text", r.text); put("lang", r.lang); put("state", r.state.name)
                        put("decided", r.decidedMs); put("reason", r.reason); put("mid", r.mid); put("sent", r.sentMs)
                        put("key", r.key)
                        put("replies", JSONArray().apply {
                            r.replies.forEach { p ->
                                put(JSONObject().apply {
                                    put("mid", p.mid); put("from", p.from); put("received", p.receivedMs)
                                    put("subject", p.subject); put("body", p.body); put("hidden", p.hidden)
                                })
                            }
                        })
                    })
                }
                val tmp = File(file.parentFile, "ems.json.tmp")
                tmp.writeText(arr.toString())
                tmp.renameTo(file)
            } catch (e: Exception) {
                Log.w("PatEms", "Could not save emergency messages", e)
            }
        }
    }
}
