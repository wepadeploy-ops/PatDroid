package org.example.patandroid

import java.security.SecureRandom
import java.text.Normalizer

/*
 * Emergency Messaging Service (ported from EasyAPRS, Winlink edition):
 * people without a licence submit emergency or welfare messages on a public
 * web page served by the phone (EmsServer). Each request waits in a queue
 * until the operator approves it; approved requests are put in Pat's outbox
 * as Winlink messages under the operator's callsign and go out on the next
 * connect.
 */

enum class EmsKind { WELFARE, EMERGENCY }

/** How the message reaches the recipient. Winlink delivers to internet email itself. */
enum class EmsDest { EMAIL, CALLSIGN }

enum class EmsState { PENDING, APPROVED, DECLINED }

/** What the person who submitted a request sees about it. */
enum class EmsProgress { PENDING, DECLINED, QUEUED, SENT, FAILED }

data class EmsRequest(
    /** Tracking code shown to the person who submitted it. */
    val id: String,
    val createdMs: Long,
    val name: String,
    val kind: EmsKind,
    val dest: EmsDest,
    /** Normalised: an email address or a callsign. */
    val address: String,
    val text: String,
    /** Language of the public page when submitted ("en" / "es"); the message header uses it. */
    val lang: String = "en",
    val state: EmsState = EmsState.PENDING,
    val decidedMs: Long = 0,
    val reason: String = "",
    /** Winlink message ID in Pat's mailbox, once approved. */
    val mid: String = "",
    /** When Pat was first seen to have sent it (0 = not yet). */
    val sentMs: Long = 0,
    /**
     * Secret given only to the browser that submitted the request: replies
     * are shown to whoever has it, not to anyone who knows the short [id].
     * Empty for requests made before replies were supported.
     */
    val key: String = "",
    /** Replies that arrived in Pat's inbox, oldest first. */
    val replies: List<EmsReply> = emptyList(),
)

/** A reply to an approved request, found in Pat's inbox. */
data class EmsReply(
    val mid: String,
    /** The sender's address: an email address or a callsign. */
    val from: String,
    val receivedMs: Long,
    val subject: String,
    /** The whole body (the operator sees this; the public page gets [EmsFormat.replyText]). */
    val body: String,
    /** Hidden by the operator: not shown on the public page. */
    val hidden: Boolean = false,
)

/** A message in Pat's inbox, as Patmobile.inboxSince lists it. */
data class InboxMessage(
    val mid: String,
    val from: String,
    val subject: String,
    val body: String,
    val receivedMs: Long,
)

/** The Winlink message a request becomes. */
data class EmsMessage(val to: String, val subject: String, val body: String)

object EmsFormat {
    const val MAX_NAME = 40
    const val MAX_TEXT = 1000
    const val MAX_EMAIL = 80

    private val emailRegex = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}$")
    private val callRegex = Regex("^[A-Z0-9]{3,7}(-[0-9]{1,2})?$")

    /**
     * Winlink handles accented letters, so (unlike APRS) they are kept. Only
     * control characters are removed and whitespace is tidied.
     */
    fun clean(text: String, multiline: Boolean): String {
        val s = Normalizer.normalize(text, Normalizer.Form.NFC)
            .replace("\r\n", "\n").replace('\r', '\n').replace('\t', ' ')
            .filter { it == '\n' || !it.isISOControl() }
        return if (multiline) {
            s.lines().joinToString("\n") { it.trimEnd() }.replace(Regex("\n{3,}"), "\n\n").trim()
        } else {
            s.replace('\n', ' ').replace(Regex(" {2,}"), " ").trim()
        }
    }

    /** The address in the form it is sent, or null when it isn't valid for [dest]. */
    fun normalizeAddress(dest: EmsDest, raw: String): String? {
        val s = raw.trim()
        return when (dest) {
            EmsDest.EMAIL -> s.takeIf { it.length <= MAX_EMAIL && emailRegex.matches(it) }
            EmsDest.CALLSIGN -> s.uppercase().takeIf { call ->
                callRegex.matches(call) && call.substringBefore('-').let { base ->
                    base.any(Char::isDigit) && base.any(Char::isLetter)
                }
            }
        }
    }

    fun compose(r: EmsRequest, operator: String): EmsMessage {
        val es = r.lang == "es"
        val emergency = r.kind == EmsKind.EMERGENCY
        val subject = when {
            emergency && es -> "EMERGENCIA de ${r.name}"
            emergency -> "EMERGENCY from ${r.name}"
            es -> "Mensaje de bienestar de ${r.name}"
            else -> "Welfare message from ${r.name}"
        } + " " + tag(r.id)
        val intro = if (es) {
            "Mensaje de ${r.name}, enviado por el radioaficionado $operator mediante Winlink."
        } else {
            "Message from ${r.name}, relayed by amateur radio operator $operator via Winlink."
        }
        val footer = if (es) {
            "--\nSolicitud ${r.id}. Para contestarle a ${r.name}, responda a este mensaje sin cambiar " +
                "\"${tag(r.id)}\" en el asunto. Su respuesta viaja por radio: que sea breve y en texto simple, " +
                "sin adjuntos. Se le mostrará a ${r.name} en la página donde envió el mensaje, y el " +
                "operador de radio también puede leerla."
        } else {
            "--\nRequest ${r.id}. To answer ${r.name}, reply to this message and keep \"${tag(r.id)}\" in " +
                "the subject. Your reply travels by radio: keep it short, plain text, no attachments. It is " +
                "shown to ${r.name} on the page where they sent this, and the radio operator can read it too."
        }
        return EmsMessage(r.address, subject, "$intro\n\n${r.text}\n\n$footer\n")
    }

    // ---- replies ------------------------------------------------------------------------

    const val MAX_REPLIES = 10
    const val MAX_REPLY_STORED = 4000
    const val MAX_REPLY_SHOWN = 2000

    /** Goes in the subject so that "Re: …" replies can be matched to the request. */
    fun tag(id: String) = "[EMS $id]"

    private val tagRegex = Regex("""\bEMS[ \-:#]?([A-Z2-9]{6})\b""", RegexOption.IGNORE_CASE)
    private val footerRegex = Regex("""\b(?:Request|Solicitud) ([A-Z2-9]{6})\b""")

    /** Request IDs a message refers to: the subject tag first, then the quoted footer. */
    fun requestIdsIn(subject: String, body: String): List<String> =
        (tagRegex.findAll(subject) + footerRegex.findAll(body))
            .map { it.groupValues[1].uppercase() }
            .distinct()
            .toList()

    /**
     * Whether [from] is the address the request was sent to: only the
     * recipient can answer, so nobody else can put text on the person's page
     * by guessing a request ID.
     */
    fun senderMatches(r: EmsRequest, from: String): Boolean {
        val f = from.trim()
        return when (r.dest) {
            EmsDest.EMAIL -> f.equals(r.address, ignoreCase = true)
            EmsDest.CALLSIGN -> {
                val user = f.substringBefore('@')
                val domain = f.substringAfter('@', "")
                (domain.isEmpty() || domain.equals("winlink.org", ignoreCase = true)) &&
                    user.substringBefore('-').equals(r.address.substringBefore('-'), ignoreCase = true)
            }
        }
    }

    private val quoteStart = Regex(
        """^\s*(>|On .{3,200}wrote:?\s*$|El .{3,200}escribi[oó]:?\s*$|-{2,}\s*(Original Message|Mensaje original)|""" +
            """_{8,}\s*$|(From|De): .+$)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * What the person sees of a reply: the new text, without the quoted
     * original message that email programs add below it.
     */
    fun replyText(body: String): String {
        val lines = body.lines()
        val cut = lines.indexOfFirst { quoteStart.containsMatchIn(it) }
        var fresh = if (cut > 0) lines.subList(0, cut) else lines
        // A "On <date>, <someone> wrote:" header wrapped over two or three lines.
        val tail = fresh.takeLast(3)
        if (wroteEnd.containsMatchIn(tail.lastOrNull { it.isNotBlank() } ?: "")) {
            val start = tail.indexOfLast { wroteStart.containsMatchIn(it) }
            if (start >= 0) fresh = fresh.dropLast(tail.size - start)
        }
        val text = fresh.joinToString("\n").trim()
        return (text.ifEmpty { body.trim() }).take(MAX_REPLY_SHOWN)
    }

    private val wroteEnd = Regex("""(wrote|escribi[oó]):\s*$""", RegexOption.IGNORE_CASE)
    private val wroteStart = Regex("""^\s*(On|El) \S""")

    /** [folder] is Patmobile.messageFolder(mid). */
    fun progress(r: EmsRequest, folder: () -> String): EmsProgress = when (r.state) {
        EmsState.PENDING -> EmsProgress.PENDING
        EmsState.DECLINED -> EmsProgress.DECLINED
        EmsState.APPROVED -> when {
            r.sentMs > 0 || r.replies.isNotEmpty() -> EmsProgress.SENT // a reply means it was delivered
            else -> when (folder()) {
                "sent", "archive" -> EmsProgress.SENT
                "out", "unknown" -> EmsProgress.QUEUED // unknown: Pat stopped; it is still in the outbox
                else -> EmsProgress.FAILED              // deleted from the outbox
            }
        }
    }
}

/** English labels for the operator. */
object EmsText {
    fun destination(dest: EmsDest, address: String): String = when (dest) {
        EmsDest.EMAIL -> "email $address"
        EmsDest.CALLSIGN -> "Winlink $address"
    }

    fun progress(p: EmsProgress): String = when (p) {
        EmsProgress.PENDING -> "Waiting for approval"
        EmsProgress.DECLINED -> "Declined"
        EmsProgress.QUEUED -> "Approved · in Pat's outbox, goes out on the next connect"
        EmsProgress.SENT -> "Sent to Winlink"
        EmsProgress.FAILED -> "Not in the outbox any more (deleted?)"
    }
}

interface EmsStorage {
    fun load(): List<EmsRequest>
    fun save(requests: List<EmsRequest>)
}

/** The queue of requests. Thread-safe; pure Kotlin so it can be unit-tested. */
class EmsStore(
    private val storage: EmsStorage? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    sealed interface SubmitResult {
        data class Ok(val request: EmsRequest) : SubmitResult

        /** [code] is a stable key the web page translates: name, address, text, too_long, rate, full. */
        data class Error(val code: String) : SubmitResult
    }

    @Volatile private var list: List<EmsRequest> = emptyList()
    private val listeners = mutableSetOf<() -> Unit>()

    private val random = SecureRandom()
    private val recentByClient = mutableMapOf<String, MutableList<Long>>()

    init {
        val cutoff = clock() - RETENTION_MS
        list = storage?.load().orEmpty().filter { keep(it, cutoff) }
    }

    /** Kept while pending, and for 7 days after the last activity (submitted or last reply). */
    private fun keep(r: EmsRequest, cutoff: Long) =
        r.state == EmsState.PENDING || maxOf(r.createdMs, r.replies.maxOfOrNull { it.receivedMs } ?: 0) >= cutoff

    val requests: List<EmsRequest> get() = list
    val pendingCount: Int get() = list.count { it.state == EmsState.PENDING }

    fun get(id: String): EmsRequest? = list.firstOrNull { it.id == id.trim().uppercase() }

    @Synchronized fun addListener(l: () -> Unit) { listeners += l }
    @Synchronized fun removeListener(l: () -> Unit) { listeners -= l }

    @Synchronized
    fun submit(
        clientKey: String, rawName: String, kind: EmsKind, dest: EmsDest,
        rawAddress: String, rawText: String, lang: String = "en",
    ): SubmitResult {
        val name = EmsFormat.clean(rawName, multiline = false).take(EmsFormat.MAX_NAME).trim()
        val text = EmsFormat.clean(rawText, multiline = true)
        val address = EmsFormat.normalizeAddress(dest, rawAddress)
        when {
            name.isEmpty() -> return SubmitResult.Error("name")
            address == null -> return SubmitResult.Error("address")
            text.isEmpty() -> return SubmitResult.Error("text")
            text.length > EmsFormat.MAX_TEXT -> return SubmitResult.Error("too_long")
        }
        val now = clock()
        val recent = recentByClient.getOrPut(clientKey) { mutableListOf() }
        recent.removeAll { now - it > RATE_WINDOW_MS }
        if (recent.size >= RATE_MAX) return SubmitResult.Error("rate")
        if (pendingCount >= MAX_PENDING) return SubmitResult.Error("full")
        recent += now
        val request = EmsRequest(
            newId(), now, name, kind, dest, address!!, text, if (lang == "es") "es" else "en", key = newKey(),
        )
        list = list.filter { keep(it, now - RETENTION_MS) } + request
        changed()
        return SubmitResult.Ok(request)
    }

    /**
     * Approves a pending request: [queue] puts the message in the outbox and
     * returns its MID (it may throw, e.g. when Pat is not running; the
     * request then stays pending). Returns the updated request, or null when
     * it isn't pending.
     */
    @Synchronized
    fun approve(id: String, operator: String, queue: (EmsMessage) -> String): EmsRequest? {
        val r = get(id)?.takeIf { it.state == EmsState.PENDING } ?: return null
        val mid = queue(EmsFormat.compose(r, operator))
        return r.copy(state = EmsState.APPROVED, decidedMs = clock(), mid = mid).also(::replace)
    }

    @Synchronized
    fun decline(id: String, reason: String): EmsRequest? {
        val r = get(id)?.takeIf { it.state == EmsState.PENDING } ?: return null
        val why = EmsFormat.clean(reason, multiline = false).take(120)
        return r.copy(state = EmsState.DECLINED, decidedMs = clock(), reason = why).also(::replace)
    }

    /** Remembers that a request has been sent, so it stays "sent" after Pat's folders change. */
    @Synchronized
    fun markSent(id: String) {
        val r = get(id)?.takeIf { it.state == EmsState.APPROVED && it.sentMs == 0L } ?: return
        replace(r.copy(sentMs = clock()))
    }

    /**
     * Attaches [m] to the request it answers, when it refers to an approved
     * request (subject tag or quoted footer) and comes from that request's
     * recipient. Returns the updated request, or null when it isn't a reply
     * (or is already attached).
     */
    @Synchronized
    fun addReply(m: InboxMessage): EmsRequest? {
        if (m.mid.isEmpty() || list.any { r -> r.replies.any { it.mid == m.mid } }) return null
        val r = EmsFormat.requestIdsIn(m.subject, m.body).firstNotNullOfOrNull { id ->
            get(id)?.takeIf {
                it.state == EmsState.APPROVED && it.mid.isNotEmpty() && it.mid != m.mid &&
                    m.receivedMs >= it.decidedMs && it.replies.size < EmsFormat.MAX_REPLIES &&
                    EmsFormat.senderMatches(it, m.from)
            }
        } ?: return null
        val reply = EmsReply(
            m.mid, m.from.trim(), m.receivedMs,
            EmsFormat.clean(m.subject, multiline = false).take(128),
            EmsFormat.clean(m.body, multiline = true).take(EmsFormat.MAX_REPLY_STORED),
        )
        return r.copy(replies = r.replies + reply).also(::replace)
    }

    @Synchronized
    fun setReplyHidden(id: String, mid: String, hidden: Boolean) {
        val r = get(id) ?: return
        replace(r.copy(replies = r.replies.map { if (it.mid == mid) it.copy(hidden = hidden) else it }))
    }

    /** Whether [key] is the request's reply key (compared in constant time). */
    fun keyMatches(r: EmsRequest, key: String): Boolean =
        r.key.isNotEmpty() && java.security.MessageDigest.isEqual(
            r.key.toByteArray(), key.trim().uppercase().toByteArray(),
        )

    @Synchronized
    fun delete(id: String) {
        list = list.filter { it.id != id.uppercase() }
        changed()
    }

    private fun replace(r: EmsRequest) {
        list = list.map { if (it.id == r.id) r else it }
        changed()
    }

    private fun changed() {
        storage?.save(list)
        listeners.toList().forEach { it() }
    }

    private fun newId(): String {
        while (true) {
            val id = String(CharArray(ID_LENGTH) { ID_ALPHABET[random.nextInt(ID_ALPHABET.length)] })
            if (list.none { it.id == id }) return id
        }
    }

    private fun newKey() = String(CharArray(KEY_LENGTH) { ID_ALPHABET[random.nextInt(ID_ALPHABET.length)] })

    companion object {
        const val RETENTION_MS = 7 * 24 * 3600_000L
        const val RATE_WINDOW_MS = 10 * 60_000L
        const val RATE_MAX = 3
        const val MAX_PENDING = 50
        const val ID_LENGTH = 6
        /** 31^10 ≈ 8·10^14 possibilities: not guessable over the network. */
        const val KEY_LENGTH = 10

        /** No 0/O, 1/I/L: easy to read out loud or copy from a screen. */
        private const val ID_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    }
}
