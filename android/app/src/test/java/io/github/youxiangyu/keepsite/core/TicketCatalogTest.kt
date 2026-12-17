package io.github.youxiangyu.keepsite.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class TicketCatalogTest {
    private val first = TicketCatalog("alice", "v1", listOf("one", "two"),
        listOf(TicketAlbum("a", "周末", listOf("one")), TicketAlbum("b", "假期", listOf("one", "two"))))
    private val path = "/api/account/collections"

    private fun response(value: TicketCatalog): JSONObject {
        val albums = value.albums.map { album ->
            JSONObject().put("id", album.id).put("name", album.name).put("ticketIds", JSONArray(album.ticketIds))
        }
        return JSONObject().put("userId", value.userId).put("version", value.version)
            .put("catalog", JSONObject().put("starred", JSONArray(value.starred)).put("albums", JSONArray(albums)))
    }

    @Test fun onlyExplicitBooleanEnablesCollections() {
        val json = JSONObject("""{"processing":true,"cloudStorage":true,"deviceSync":true,"processingUnavailableReason":null}""")
        assertFalse(Wire.capabilities(json).collections)
        assertFalse(Wire.capabilities(json.put("collections", false)).collections)
        assertTrue(Wire.capabilities(json.put("collections", true)).collections)
        assertThrows(ApiFailure::class.java) { Wire.capabilities(json.put("collections", "true")) }
    }

    @Test fun starsAlbumsAndMultiSelectionAreIndependent() {
        val changed = first.toggleStar("one").toggleStar("three").createAlbum("  跨年  ", listOf("three", "two", "two"))
        assertEquals(listOf("three", "two"), changed.starred)
        assertEquals("跨年", changed.albums.first().name)
        assertEquals(listOf("three", "two"), changed.albums.first().ticketIds)
        assertEquals(first.albums, changed.albums.drop(1))
        val next = changed.setAlbumTickets("a", listOf("two", "three", "one", "three"), true)
            .setAlbumTickets("b", listOf("one"), false).renameAlbum("a", "周五")
        assertEquals(TicketAlbum("a", "周五", listOf("two", "three", "one")), next.albums[1])
        assertEquals(TicketAlbum("b", "假期", listOf("two")), next.albums[2])
        assertEquals(next.albums.take(2), next.deleteAlbum("b").albums)
        assertEquals(next.starred, next.deleteAlbum("b").starred)
        assertEquals(listOf("one", "two"), first.starred)
        assertEquals(listOf("one"), first.albums.first().ticketIds)
    }

    @Test fun conditionalReadRequiresMatchingIdentityAndVersion() {
        val calls = mutableListOf<String>()
        val same = JSONObject().put("userId", "alice").put("version", "v1")
        val replies = ArrayDeque(listOf(response(first), same, response(first.copy(version = "v2")),
            same, same, JSONObject().put("userId", "bob").put("version", "v1")))
        val sync = CatalogSync { url, method, body ->
            assertEquals("GET", method)
            assertNull(body)
            calls.add(url)
            replies.removeFirst()
        }
        val snapshot = sync.read("alice")
        assertEquals(first, snapshot)
        assertSame(snapshot, sync.read("alice", snapshot))
        val latest = sync.read("alice", snapshot)
        assertEquals("v2", latest.version)
        assertEquals(listOf(path, "$path?known=v1", "$path?known=v1"), calls)
        assertThrows(ApiFailure::class.java) { sync.read("alice", latest) }
        assertThrows(ApiFailure::class.java) { sync.read("alice") }
        val changedOwner = assertThrows(ApiFailure::class.java) { sync.read("alice", snapshot) }
        assertEquals(401, changedOwner.status)
    }

    @Test fun oldAccountAndStaleEditorCannotWrite() {
        val sync = CatalogSync { _, _, _ -> error("Unexpected request") }
        assertThrows(CancellationException::class.java) { sync.read("bob", first) }
        assertThrows(CancellationException::class.java) { sync.save(first, first.copy(userId = "bob")) }
        assertThrows(ApiFailure::class.java) { sync.read("alice", first.copy(version = "?bad")) }
        val fresh = first.copy(version = "v2")
        val result = sync.save(fresh, first.toggleStar("two"))
        assertEquals(fresh, result.catalog)
        assertTrue(result.error.isNotEmpty())
        assertEquals(CatalogResult(fresh), sync.save(fresh, fresh))
    }

    @Test fun rejectedAlbumNamesAndInvalidTicketsNeverReachTheWire() {
        val sync = CatalogSync { _, _, _ -> error("Unexpected request") }
        for (name in listOf("  ", "周末", "周\n末", "🎟".repeat(41))) {
            assertEquals(422, assertThrows(ApiFailure::class.java) { sync.save(first, first.createAlbum(name)) }.status)
        }
        for (ids in listOf(listOf("a", "a"), listOf("bad/id"), listOf("a".repeat(121)))) {
            assertThrows(ApiFailure::class.java) { sync.save(first, first.copy(starred = ids)) }
        }
        assertThrows(ApiFailure::class.java) { sync.save(first, first.copy(albums = first.albums + first.albums[0])) }
    }

    @Test fun successfulConditionalSaveHonorsUnicodeAndOrder() {
        val next = first.createAlbum("🎟".repeat(40), listOf("two", "one"))
        val sync = CatalogSync { url, method, body ->
            assertEquals(path, url)
            assertEquals("PUT", method)
            assertEquals(response(next).getString("userId"), body!!.getString("userId"))
            assertEquals("v1", body.getString("version"))
            val data = body.getJSONObject("catalog")
            assertEquals("one", data.getJSONArray("starred").getString(0))
            assertEquals("two", data.getJSONArray("albums").getJSONObject(0).getJSONArray("ticketIds").getString(0))
            body.put("version", "v2")
        }
        assertEquals(CatalogResult(next.copy(version = "v2")), sync.save(first, next))
    }

    @Test fun lostReplyIsReconciledWithoutWritingTwice() {
        val next = first.toggleStar("one")
        val latest = next.copy(version = "v2")
        for (status in listOf(0, 503, 412)) {
            val calls = mutableListOf<String>()
            val sync = CatalogSync { url, method, _ ->
                calls.add(method)
                assertEquals(path, url)
                if (method == "PUT") throw ApiFailure(status, message = "lost")
                response(latest)
            }
            assertEquals(CatalogResult(latest), sync.save(first, next))
            assertEquals(listOf("PUT", "GET"), calls)
        }
    }

    @Test fun staleWriteAndDeletedTicketRequireReviewOfLatestServerState() {
        val remote = first.copy(version = "other", starred = emptyList(), albums = emptyList())
        for (status in listOf(412, 404)) {
            val sync = CatalogSync { _, method, _ ->
                if (method == "PUT") throw ApiFailure(status, message = "stale")
                response(remote)
            }
            val result = sync.save(first, first.renameAlbum("b", "冬季"))
            assertEquals(remote, result.catalog)
            assertTrue(result.error.isNotEmpty())
        }
    }

    @Test fun uncertainWriteDisablesEditsAndExpiryOrCancellationAlwaysPropagates() {
        val next = first.deleteAlbum("a")
        val offline = CatalogSync { _, _, _ -> throw ApiFailure(message = "network error") }.save(first, next)
        assertNull(offline.catalog)
        assertTrue(offline.error.contains("尚未确认"))
        for (failFirst in listOf(true, false)) {
            val expired = CatalogSync { _, method, _ ->
                if (method == "PUT" && !failFirst) throw ApiFailure(message = "unconfirmed")
                throw ApiFailure(401, message = "expired")
            }
            assertEquals(401, assertThrows(ApiFailure::class.java) { expired.save(first, next) }.status)
            val cancelled = CatalogSync { _, method, _ ->
                if (method == "PUT" && !failFirst) throw ApiFailure(message = "unconfirmed")
                throw CancellationException()
            }
            assertThrows(CancellationException::class.java) { cancelled.save(first, next) }
        }
    }

    @Test fun invalidOrForeignResponsesAreNeverPresentedAsTheExpectedState() {
        val invalid = listOf(first.copy(starred = listOf("one", "one")), first.copy(starred = listOf("a?")),
            first.copy(albums = listOf(TicketAlbum("a", "", emptyList()))), first.toggleStar("one"))
        for (entry in invalid) {
            assertThrows(ApiFailure::class.java) { CatalogSync { _, _, _ -> response(entry) }.read("alice", first) }
        }
        val foreign = CatalogSync { _, _, _ -> response(first.copy(userId = "bob")) }
        assertEquals(401, assertThrows(ApiFailure::class.java) { foreign.save(first, first.toggleStar("one")) }.status)
    }

    @Test fun aChangedPayloadCannotBeAcknowledgedUnderTheOldVersion() {
        val next = first.toggleStar("two")
        val result = CatalogSync { _, _, _ -> response(next) }.save(first, next)
        assertNull(result.catalog)
        assertTrue(result.error.isNotBlank())
    }
}
