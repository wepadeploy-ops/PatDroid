package org.example.patandroid

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * The public emergency message page, on all of the phone's addresses (Wi-Fi,
 * hotspot). It only serves /ems and its small API: Pat's own web UI stays on
 * loopback and is never reachable from here.
 */
class EmsServer(private val context: Context, port: Int) : NanoHTTPD(port) {

    /** Daemon threads, so a stuck client can't keep the app alive. */
    override fun start() = start(SOCKET_READ_TIMEOUT, true)

    override fun serve(session: IHTTPSession): Response = try {
        route(session)
    } catch (e: IOException) {
        text(Response.Status.BAD_REQUEST, "Bad request").also { it.closeConnection(true) }
    } catch (e: Exception) {
        Log.w("PatEms", "request ${session.uri}", e)
        json(Response.Status.INTERNAL_ERROR, JSONObject().put("error", "unavailable"))
    }

    private fun route(session: IHTTPSession): Response {
        val uri = session.uri
        val method = session.method
        // Read the body first so a rejected request can't desync a kept-alive connection.
        val body = if (method == Method.POST) body(session) else JSONObject()
        // Only our own page can send this header (other sites would need CORS, which is never allowed).
        if (method == Method.POST && session.headers["x-patems"] != "1") return text(Response.Status.FORBIDDEN, "Forbidden")
        if (!EmsHub.enabled) return text(Response.Status.NOT_FOUND, "Not found")

        return when {
            method == Method.GET && (uri == "/" || uri == "/index.html") -> redirect("/ems")
            method == Method.GET && (uri == "/ems" || uri == "/ems/") -> page()
            uri == "/ems/api/info" && method == Method.GET -> json(
                Response.Status.OK,
                JSONObject()
                    .put("operator", patmobile.Patmobile.getCallsign(context.filesDir.absolutePath))
                    .put("ready", patmobile.Patmobile.isRunning())
                    .put("maxName", EmsFormat.MAX_NAME)
                    .put("maxText", EmsFormat.MAX_TEXT),
            )
            uri == "/ems/api/submit" && method == Method.POST -> submit(session, body)
            uri == "/ems/api/status" && method == Method.POST -> status(body)
            else -> text(Response.Status.NOT_FOUND, "Not found")
        }
    }

    private fun submit(session: IHTTPSession, body: JSONObject): Response {
        if (!patmobile.Patmobile.isRunning()) return json(Response.Status.SERVICE_UNAVAILABLE, JSONObject().put("error", "unavailable"))
        val kind = EmsKind.entries.firstOrNull { it.name == body.optString("kind") } ?: EmsKind.WELFARE
        val dest = EmsDest.entries.firstOrNull { it.name == body.optString("dest") }
            ?: return json(Response.Status.BAD_REQUEST, JSONObject().put("error", "address"))
        val client = session.remoteIpAddress ?: "unknown"
        return when (val r = EmsHub.store.submit(
            client, body.optString("name"), kind, dest, body.optString("address"), body.optString("text"), body.optString("lang"),
        )) {
            is EmsStore.SubmitResult.Ok -> {
                EmsHub.notifyRequest(r.request)
                json(Response.Status.OK, JSONObject().put("ok", true).put("id", r.request.id).put("key", r.request.key))
            }
            is EmsStore.SubmitResult.Error -> json(
                if (r.code == "rate" || r.code == "full") Response.Status.TOO_MANY_REQUESTS else Response.Status.BAD_REQUEST,
                JSONObject().put("error", r.code),
            )
        }
    }

    private fun status(body: JSONObject): Response {
        val ids = body.optJSONArray("ids") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until minOf(ids.length(), 20)) {
            // "ABC234" (status only) or "ABC234-KEY" (status and replies).
            val code = ids.optString(i)
            val r = EmsHub.store.get(code.substringBefore('-')) ?: continue
            val o = JSONObject()
                .put("id", r.id)
                .put("progress", EmsHub.progress(r).name)
                .put("dest", r.dest.name)
                .put("created", r.createdMs)
                .put("decided", r.decidedMs)
                .put("reason", r.reason)
            if (EmsHub.store.keyMatches(r, code.substringAfter('-', ""))) {
                o.put("replies", JSONArray().apply {
                    r.replies.filter { !it.hidden }.forEach {
                        put(JSONObject().put("from", it.from).put("received", it.receivedMs).put("text", EmsFormat.replyText(it.body)))
                    }
                })
            }
            out.put(o)
        }
        return json(Response.Status.OK, JSONObject().put("requests", out).put("now", System.currentTimeMillis()))
    }

    private fun page(): Response {
        val html = context.assets.open("ems/ems.html").use { it.readBytes().toString(Charsets.UTF_8) }
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).also {
            secure(it)
            it.addHeader(
                "Content-Security-Policy",
                "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; " +
                    "connect-src 'self'; form-action 'none'; base-uri 'none'; frame-ancestors 'none'",
            )
        }
    }

    private fun body(session: IHTTPSession): JSONObject {
        val len = session.headers["content-length"]?.toIntOrNull() ?: 0
        if (len <= 0) return JSONObject()
        if (len > 16 * 1024) throw IOException("body too large")
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = session.inputStream.read(buf, off, len - off)
            if (n < 0) break
            off += n
        }
        return runCatching { JSONObject(String(buf, 0, off, Charsets.UTF_8)) }.getOrDefault(JSONObject())
    }

    private fun redirect(to: String): Response =
        newFixedLengthResponse(Response.Status.REDIRECT_SEE_OTHER, "text/plain; charset=utf-8", "").also {
            secure(it); it.addHeader("Location", to)
        }

    private fun json(status: Response.Status, o: JSONObject): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", o.toString()).also(::secure)

    private fun text(status: Response.Status, s: String): Response =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", s).also(::secure)

    private fun secure(r: Response) {
        r.addHeader("Cache-Control", "no-store")
        r.addHeader("X-Content-Type-Options", "nosniff")
        r.addHeader("Referrer-Policy", "no-referrer")
    }
}
