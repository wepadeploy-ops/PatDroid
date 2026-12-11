package org.example.patandroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmsTest {
    @Test
    fun validatesAddresses() {
        assertEquals("ana@example.com", EmsFormat.normalizeAddress(EmsDest.EMAIL, " ana@example.com "))
        assertNull(EmsFormat.normalizeAddress(EmsDest.EMAIL, "ana@example"))
        assertNull(EmsFormat.normalizeAddress(EmsDest.EMAIL, "not an email"))
        assertEquals("KP4ABC", EmsFormat.normalizeAddress(EmsDest.CALLSIGN, "kp4abc"))
        assertEquals("KP4ABC-7", EmsFormat.normalizeAddress(EmsDest.CALLSIGN, "kp4abc-7"))
        assertNull(EmsFormat.normalizeAddress(EmsDest.CALLSIGN, "EMAIL"))
        assertNull(EmsFormat.normalizeAddress(EmsDest.CALLSIGN, "12345"))
        assertNull(EmsFormat.normalizeAddress(EmsDest.CALLSIGN, "KP4 ABC"))
    }

    @Test
    fun keepsAccentsAndTidiesText() {
        assertEquals("¿Qué pasó? Mañana voy a Cayey.", EmsFormat.clean("  ¿Qué pasó?\tMañana voy a Cayey. ", multiline = false))
        assertEquals("line 1\n\nline 2", EmsFormat.clean("line 1   \r\n\r\n\r\n\r\nline 2\u0007", multiline = true))
        assertEquals("Ana Ruiz", EmsFormat.clean("Ana\nRuiz", multiline = false))
    }

    @Test
    fun composesWinlinkMessage() {
        val r = EmsRequest("ABC234", 0, "Ana", EmsKind.EMERGENCY, EmsDest.EMAIL, "a@b.co", "Need water", lang = "es")
        val m = EmsFormat.compose(r, "WP4AG")
        assertEquals("a@b.co", m.to)
        assertEquals("EMERGENCIA de Ana [EMS ABC234]", m.subject)
        assertTrue(m.body.contains("WP4AG"))
        assertTrue(m.body.contains("Need water"))
        assertTrue(m.body.contains("ABC234"))
        val en = EmsFormat.compose(r.copy(kind = EmsKind.WELFARE, lang = "en"), "WP4AG")
        assertEquals("Welfare message from Ana [EMS ABC234]", en.subject)
    }

    @Test
    fun submitApproveDecline() {
        var now = 1_000_000L
        val store = EmsStore(clock = { now })
        val ok = store.submit("1.2.3.4", "Ana", EmsKind.WELFARE, EmsDest.EMAIL, "ana@example.com", "I'm safe.")
        val req = (ok as EmsStore.SubmitResult.Ok).request
        assertEquals(EmsStore.ID_LENGTH, req.id.length)
        assertEquals(1, store.pendingCount)

        var queued: EmsMessage? = null
        val approved = store.approve(req.id.lowercase(), "WP4AG") { queued = it; "MID123" }
        assertNotNull(approved)
        assertEquals("MID123", approved!!.mid)
        assertEquals("ana@example.com", queued!!.to)
        assertEquals(0, store.pendingCount)
        assertNull("already decided", store.approve(req.id, "WP4AG") { "X" })

        // Progress follows Pat's mailbox folders.
        assertEquals(EmsProgress.QUEUED, EmsFormat.progress(approved) { "out" })
        assertEquals(EmsProgress.QUEUED, EmsFormat.progress(approved) { "unknown" })
        assertEquals(EmsProgress.SENT, EmsFormat.progress(approved) { "sent" })
        assertEquals(EmsProgress.FAILED, EmsFormat.progress(approved) { "" })
        store.markSent(req.id)
        assertEquals(EmsProgress.SENT, EmsFormat.progress(store.get(req.id)!!) { "" })

        val second = (store.submit("1.2.3.4", "Ana", EmsKind.WELFARE, EmsDest.CALLSIGN, "kp4abc", "hi") as EmsStore.SubmitResult.Ok).request
        val declined = store.decline(second.id, "  not urgent ")
        assertEquals(EmsState.DECLINED, declined!!.state)
        assertEquals("not urgent", declined.reason)
        assertEquals(EmsProgress.DECLINED, EmsFormat.progress(declined) { "out" })
    }

    @Test
    fun failedQueueLeavesRequestPending() {
        val store = EmsStore()
        val req = (store.submit("c", "Ana", EmsKind.WELFARE, EmsDest.EMAIL, "a@b.co", "hi") as EmsStore.SubmitResult.Ok).request
        try {
            store.approve(req.id, "WP4AG") { throw IllegalStateException("Pat is not running") }
        } catch (_: IllegalStateException) {
        }
        assertEquals(EmsState.PENDING, store.get(req.id)!!.state)
    }

    @Test
    fun rejectsBadInputAndRateLimits() {
        var now = 0L
        val store = EmsStore(clock = { now })
        fun err(r: EmsStore.SubmitResult) = (r as EmsStore.SubmitResult.Error).code
        assertEquals("name", err(store.submit("c", " ", EmsKind.WELFARE, EmsDest.EMAIL, "a@b.co", "x")))
        assertEquals("address", err(store.submit("c", "A", EmsKind.WELFARE, EmsDest.EMAIL, "nope", "x")))
        assertEquals("text", err(store.submit("c", "A", EmsKind.WELFARE, EmsDest.EMAIL, "a@b.co", "  ")))
        assertEquals("too_long", err(store.submit("c", "A", EmsKind.WELFARE, EmsDest.EMAIL, "a@b.co", "x".repeat(EmsFormat.MAX_TEXT + 1))))
        repeat(EmsStore.RATE_MAX) {
            assertTrue(store.submit("c", "A", EmsKind.WELFARE, EmsDest.EMAIL, "a@b.co", "m$it") is EmsStore.SubmitResult.Ok)
        }
        assertEquals("rate", err(store.submit("c", "A", EmsKind.WELFARE, EmsDest.EMAIL, "a@b.co", "more")))
        assertTrue("other devices aren't limited", store.submit("d", "B", EmsKind.WELFARE, EmsDest.EMAIL, "a@b.co", "x") is EmsStore.SubmitResult.Ok)
        now += EmsStore.RATE_WINDOW_MS + 1
        assertTrue(store.submit("c", "A", EmsKind.WELFARE, EmsDest.EMAIL, "a@b.co", "later") is EmsStore.SubmitResult.Ok)
    }

    // ---- replies ----------------------------------------------------------------------

    private fun approved(store: EmsStore, dest: EmsDest, address: String): EmsRequest {
        val req = (store.submit("c", "Ana", EmsKind.WELFARE, dest, address, "I'm safe.") as EmsStore.SubmitResult.Ok).request
        return store.approve(req.id, "WP4AG") { "MID${req.id}" }!!
    }

    @Test
    fun attachesReplyFromRecipient() {
        var now = 1_000_000L
        val store = EmsStore(clock = { now })
        val r = approved(store, EmsDest.EMAIL, "Mom@Example.com")
        assertEquals(EmsStore.KEY_LENGTH, r.key.length)
        now += 3600_000
        val subject = "Re: Welfare message from Ana ${EmsFormat.tag(r.id)}"
        // Someone else can't put text on Ana's page by using her code.
        assertNull(store.addReply(InboxMessage("X1", "stranger@example.com", subject, "hi", now)))
        val got = store.addReply(InboxMessage("X2", "mom@example.com", subject, "Glad you're OK!\n\nOn Wed, Ana wrote:\n> I'm safe.", now))
        assertNotNull(got)
        assertEquals(1, got!!.replies.size)
        assertEquals("Glad you're OK!", EmsFormat.replyText(got.replies[0].body))
        assertNull("same message twice", store.addReply(InboxMessage("X2", "mom@example.com", subject, "again", now)))
    }

    @Test
    fun matchesCallsignRepliesAndQuotedFooter() {
        val store = EmsStore()
        val r = approved(store, EmsDest.CALLSIGN, "KP4ABC")
        // Subject changed, but the quoted footer still names the request.
        val body = "Copy, all well here.\n\n--- Original message ---\nRequest ${r.id}. To answer Ana, reply"
        assertNotNull(store.addReply(InboxMessage("Y1", "KP4ABC-10", "Re: hi", body, System.currentTimeMillis())))
        assertNull(store.addReply(InboxMessage("Y2", "KP4XYZ", "Re: ${EmsFormat.tag(r.id)}", "x", System.currentTimeMillis())))
        // Not approved: no replies.
        val p = (store.submit("d", "Bo", EmsKind.WELFARE, EmsDest.CALLSIGN, "KP4ABC", "hi") as EmsStore.SubmitResult.Ok).request
        assertNull(store.addReply(InboxMessage("Y3", "KP4ABC", "Re: ${EmsFormat.tag(p.id)}", "x", System.currentTimeMillis())))
    }

    @Test
    fun replyKeyAndHiding() {
        val store = EmsStore()
        val r = approved(store, EmsDest.EMAIL, "a@b.co")
        assertTrue(store.keyMatches(r, r.key.lowercase()))
        assertTrue(!store.keyMatches(r, ""))
        assertTrue(!store.keyMatches(r.copy(key = ""), ""))
        store.addReply(InboxMessage("Z1", "a@b.co", "Re: ${EmsFormat.tag(r.id)}", "ok", System.currentTimeMillis()))
        store.setReplyHidden(r.id, "Z1", true)
        assertTrue(store.get(r.id)!!.replies.single().hidden)
    }

    @Test
    fun trimsQuotedText() {
        assertEquals("Thanks", EmsFormat.replyText("Thanks\n\nOn Wed, Dec 10, 2026 at 3:00 PM WP4AG <\nWP4AG@winlink.org> wrote:\n> hi"))
        assertEquals("Gracias", EmsFormat.replyText("Gracias\n\nEl mié, 10 dic 2026 a las 15:00, WP4AG escribió:\n> hola"))
        assertEquals("Fine\n\nLove", EmsFormat.replyText("Fine\n\nLove\n________________________________\nFrom: WP4AG\nSent: today"))
        assertEquals("> only a quote", EmsFormat.replyText("> only a quote"))
    }

    @Test
    fun repliesExtendRetention() {
        var now = 0L
        val store = EmsStore(clock = { now })
        val r = approved(store, EmsDest.EMAIL, "a@b.co")
        now = EmsStore.RETENTION_MS - 1000
        store.addReply(InboxMessage("R1", "a@b.co", "Re: ${EmsFormat.tag(r.id)}", "ok", now))
        now = EmsStore.RETENTION_MS + 1000
        store.submit("z", "Bo", EmsKind.WELFARE, EmsDest.EMAIL, "a@b.co", "x") // prunes old requests
        assertNotNull(store.get(r.id))
    }

    @Test
    fun loadsRequestsSavedBeforeReplies() {
        val dir = java.nio.file.Files.createTempDirectory("ems").toFile()
        java.io.File(dir, "ems.json").writeText(
            """[{"id":"THMVPD","created":${System.currentTimeMillis()},"name":"Ana","kind":"WELFARE","dest":"EMAIL",""" +
                """"address":"a@b.co","text":"hi","lang":"en","state":"APPROVED","decided":1,"reason":"","mid":"QWKKTP6JJNX2","sent":2}]""",
        )
        val loaded = JsonEmsStorage(dir).load()
        assertEquals(1, loaded.size)
        assertEquals("", loaded[0].key)
        assertTrue(loaded[0].replies.isEmpty())
    }
}
