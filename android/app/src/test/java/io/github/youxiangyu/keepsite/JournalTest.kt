package io.github.youxiangyu.keepsite

import io.github.youxiangyu.keepsite.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class JournalTest {
    @Test fun densityRespectsFontSizeAndAvailableWidth() {
        assertEquals(3, JournalLayout.COMPACT.columns(336f, 1f))
        assertEquals(2, JournalLayout.COMPACT.columns(336f, 1.3f))
        assertEquals(2, JournalLayout.LARGE.columns(336f, 1f))
        assertEquals(1, JournalLayout.LIST.columns(1200f, 1f))
        for (layout in JournalLayout.entries) {
            assertEquals(1, layout.columns(0f, 2f))
            for (width in 296..1024 step 8) {
                assertTrue(layout.columns(width.toFloat(), 1.6f) <= layout.columns(width.toFloat(), 1f))
            }
        }
    }

    private val photo = MediaRef("a".repeat(64), "a".repeat(64), 20, "image/png", 1, 1)
    private fun ticket(n: Int, date: String = "2024-02-29T19:30", note: String = "") =
        Ticket("film-$n", TicketFields("电影$n", "影院", "厅", "座", date), emptyMap(),
            1708070400000L + n, 2, 1, 1, photo, null, "not_started", null, "op-$n", note)

    @Test fun filtersAndOrderingRespectScopeWithoutSearchingNotes() {
        val items = listOf(ticket(1, note = "独有随笔"), ticket(2, date = ""), ticket(3).copy(poster = photo))
        val query = JournalQuery(null, null, "", 0, JournalFilter.ALL)
        assertEquals(items.reversed(), query.results(items))
        assertEquals(items, query.copy(order = 1).results(items))
        assertEquals(listOf(items[2], items[0], items[1]), query.copy(order = 2).results(items))
        assertEquals(listOf(items[0]), query.copy(filter = JournalFilter.NOTES).results(items))
        assertEquals(listOf(items[1]), query.copy(filter = JournalFilter.INCOMPLETE).results(items))
        assertTrue(query.copy(text = "独有随笔").results(items).isEmpty())
        assertEquals(listOf(items[1], items[0]), query.copy(filter = JournalFilter.NO_POSTER).results(items))
    }

    @Test fun monthAndLeapDayUseOnlyRecordedScreenings() {
        val items = listOf(ticket(1), ticket(2, ""), ticket(3, "2024-03-01T22:00"))
        val month = JournalQuery("2024-02", null, "not relevant", 1, JournalFilter.NOTES)
        assertEquals(listOf(items[0], items[1]), month.results(items))
        assertEquals(mapOf("29" to 1), screeningDays(items, "2024-02"))
        assertEquals(listOf(items[0]), month.copy(day = "29").results(items))
        assertTrue(month.copy(day = "16").results(items).isEmpty())
    }

    @Test fun selectionSurvivesReorderAndBoundsDoNotPartiallySelect() {
        val rows = (1..201).map { ticket(it) }
        val set = JournalSelection()
        assertFalse(set.toggle("film-1"))
        set.start()
        assertTrue(set.toggle("film-3"))
        assertTrue(set.extend("film-1", rows))
        assertEquals(setOf("film-1", "film-2", "film-3"), set.ids)
        set.retain(rows.reversed().take(200))
        assertEquals(setOf("film-2", "film-3"), set.ids)
        assertFalse(set.include(rows))
        assertEquals(2, set.ids.size)
        assertTrue(set.include(rows.take(200)))
        assertFalse(set.toggle("film-201"))
        set.cancel()
        assertTrue(set.ids.isEmpty()); assertFalse(set.active)
    }

    @Test fun deleteUsesSingleOrAtomicBatchAndRejectsInvalidKeys() {
        val a = ticket(1).copy(id = "a", version = 3)
        val b = ticket(2).copy(id = "b", version = 5)
        val single = TicketCommand.delete(listOf(a))
        assertEquals("/api/tickets/a", single.path)
        assertEquals("DELETE", single.method)
        assertEquals(3L, single.body("test").getLong("expectedVersion"))
        val pair = TicketCommand.delete(listOf(b, a))
        assertEquals("/api/tickets/batch-delete", pair.path)
        assertEquals("POST", pair.method)
        assertEquals("a", pair.body("test").getJSONArray("ticketIds").getString(0))
        assertEquals(5L, pair.body("test").getJSONObject("expectedVersions").getLong("b"))
        assertEquals(pair.key, TicketCommand.delete(listOf(a, b)).key)
        assertNotEquals(pair.key, TicketCommand.delete(listOf(a, b.copy(version = 6))).key)
        assertNotEquals(single.key, TicketCommand.process("a").key)
        for (bad in listOf(emptyList(), listOf("a", "a"), listOf("a,b"), (1..201).map(Int::toString)))
            assertThrows(IllegalArgumentException::class.java) { TicketCommand.delete(bad.map { a.copy(id = it) }) }
    }

    @Test fun guestIdentityRequiresARealExpiryAndAcceptsAnEmptyEmail() {
        val data = JSONObject("""{"authenticated":true,"configured":true,"csrfToken":"x","providers":{"email":true,"google":false},"user":{"id":"g","email":"","name":"游客","guestExpiresAt":1234567890000}}""")
        assertEquals(1234567890000L, Wire.session(data).guestExpiresAt)
        val user = data.getJSONObject("user")
        for (expiry in listOf(-1, 0, 9_000_000_000_000_000L, "soon", JSONObject.NULL)) {
            user.put("guestExpiresAt", expiry)
            assertThrows(ApiFailure::class.java) { Wire.session(data) }
        }
        user.remove("guestExpiresAt")
        assertNull(Wire.session(data).guestExpiresAt)
    }

    @Test fun scopedDeletionBindsTheCatalogVersionToRequestAndRetryIdentity() {
        val pair = listOf(ticket(1), ticket(2))
        for (items in listOf(pair.take(1), pair)) {
            val plain = TicketCommand.delete(items)
            val scoped = TicketCommand.delete(items, "catalog-v1")
            assertFalse(plain.body("plain").has("expectedCollectionVersion"))
            assertEquals("catalog-v1", scoped.body("scoped").getString("expectedCollectionVersion"))
            assertEquals(scoped.key, TicketCommand.delete(items.reversed(), "catalog-v1").key)
            assertNotEquals(scoped.key, TicketCommand.delete(items, "catalog-v2").key)
            assertNotEquals(plain.key, scoped.key)
            assertEquals(plain.method, scoped.method)
            assertEquals(plain.path, scoped.path)
            for (invalid in listOf("", "abc:xyz", "abc@xyz", "a".repeat(121))) {
                assertThrows(IllegalArgumentException::class.java) { TicketCommand.delete(items, invalid) }
            }
        }
        assertFalse(TicketCommand.process("ticket").body("process").has("expectedCollectionVersion"))
    }

    @Test fun ticketActionsRecheckOriginalUserAfterRefreshEvenForIdenticalTicketAndEpoch() {
        val shared = ticket(1).copy(version = 9)
        val owner = "alice"
        val epoch = 27L
        val before = AppState(session = Session(userId = owner), ready = true, tickets = listOf(shared),
            catalog = TicketCatalog(owner, "v1"))
        val replaced = before.copy(session = Session(userId = "bob"), catalog = TicketCatalog("bob", "v1"))
        assertEquals(before.tickets, replaced.tickets)
        var live = before
        var accountId = owner
        fun allowed() = live.ticketActionGate(owner, accountId, true, epoch, epoch) == TicketActionGate.ALLOW
        assertTrue(allowed())
        live = replaced
        assertFalse("Published session changed before the queue ran", allowed())
        accountId = "bob"
        assertFalse("Neither deletion nor recognition may use the other user's cookie", allowed())
        live = before
        assertFalse("Account cache and visible session disagree", allowed())
        accountId = owner
        assertTrue(allowed())
        assertEquals(TicketActionGate.REJECT, before.ticketActionGate(owner, owner, false, epoch, epoch))
        assertEquals(TicketActionGate.RECHECK, before.copy(ready = false).ticketActionGate(owner, owner, true, epoch, epoch))
        assertEquals(TicketActionGate.RECHECK, before.ticketActionGate(owner, owner, true, epoch, null))
        assertEquals(TicketActionGate.RECHECK, before.ticketActionGate(owner, owner, true, epoch, epoch - 1))
        val editing = before.copy(draft = DraftView(null, TicketFields(), false, "", "orig", "upload"))
        assertEquals(TicketActionGate.ALLOW, editing.ticketActionGate(owner, owner, true, epoch, epoch, "orig"))
        assertEquals(TicketActionGate.REJECT, editing.ticketActionGate(owner, owner, true, epoch, epoch, "replaced"))
        assertEquals(TicketActionGate.REJECT, before.ticketActionGate(owner, owner, true, epoch, epoch, "orig"))
        assertEquals(TicketActionGate.REJECT, editing.copy(session = Session(userId = "bob"))
            .ticketActionGate(owner, "bob", true, epoch, epoch, "orig"))
        assertEquals("An invalidated collection must not suppress 412 feedback", TicketActionGate.ALLOW,
            before.copy(catalog = null, catalogError = "重新核对").ticketActionGate(owner, owner, true, epoch, epoch))
    }

    @Test fun returningOfflineRequiresAnotherConfirmationButPendingLocalEditsSurviveRotation() {
        val draft = DraftView(null, TicketFields(), false, "", "active", "upload")
        val state = AppState(session = Session(userId = "u"), draft = draft)
        assertEquals(TicketActionGate.RECHECK, state.ticketActionGate("u", "u", true, 2, 1, "active"))
        assertEquals(TicketActionGate.RECHECK, state.ticketActionGate("u", "u", true, 2, 2, "active"))
        assertEquals(TicketActionGate.REJECT, state.ticketActionGate("u", "u", true, 2, 1, "old"))
        assertEquals(TicketActionGate.REJECT, state.ticketActionGate("other", "u", true, 2, 1, "active"))
        assertEquals(TicketActionGate.ALLOW, state.copy(ready = true).ticketActionGate("u", "u", true, 2, 2, "active"))
        assertTrue(state.acceptsLocalEdit("u", "active"))
        assertFalse(state.acceptsLocalEdit("u", "old"))
        assertFalse(state.acceptsLocalEdit("other", "active"))
        assertFalse(state.copy(draft = draft.copy(pendingConfirmation = true)).acceptsLocalEdit("u", "active"))
    }

    @Test fun annotationCountsUnicodeAndConflictReleasesPendingWrite() {
        val value = "🌙".repeat(500)
        assertEquals(value, Wire.note(JSONObject().put("note", value), "note"))
        assertThrows(ApiFailure::class.java) { Wire.note(JSONObject().put("note", value + "a"), "note") }
        var released = false
        assertThrows(ApiFailure::class.java) {
            confirmDraftSubmission("id", { throw ApiFailure(412, message = "conflict") }, { released = true }, { fail() })
        }
        assertTrue(released)
    }

    @Test fun personalOriginalsCanNeverBecomeDecorations() {
        val ticket = ticket(1)
        assertNull(ticket.artwork())
        val artwork = BuildConfig.PUBLIC_COVERS.split(',')
        assertEquals(6, artwork.distinct().size)
        artwork.forEach { sha ->
            assertEquals(sha, ticket.copy(original = photo.copy(sha256 = sha)).artwork()?.sha256)
        }
        assertEquals(photo, ticket.copy(poster = photo).artwork())
    }
}
