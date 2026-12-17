package io.github.youxiangyu.keepsite

import io.github.youxiangyu.keepsite.core.MediaRef
import io.github.youxiangyu.keepsite.core.Ticket
import io.github.youxiangyu.keepsite.core.TicketAlbum
import io.github.youxiangyu.keepsite.core.TicketCatalog
import io.github.youxiangyu.keepsite.core.TicketFields
import org.junit.Assert.*
import org.junit.Test

class JournalFeaturesTest {
    private val albums = listOf(
        TicketAlbum("a", "Weekend", listOf("1", "2", "3")),
        TicketAlbum("b", "雨天", listOf("4", "1")),
        TicketAlbum("c", "旅行", listOf("5")),
    )
    private val data = TicketCatalog("owner", "v3", listOf("1", "3"), albums)

    @Test fun namesUseCodePointsAndHonorTheAlbumBeingRenamed() {
        assertNull(albumNameError("🎞".repeat(40), data))
        assertNotNull(albumNameError("🎞".repeat(41), data))
        assertNotNull(albumNameError("  ", data))
        assertNotNull(albumNameError("a\u007fb", data))
        assertNotNull(albumNameError(" weekend ", data))
        assertNull(albumNameError("weekend", data, "a"))
        assertNotNull(albumNameError("weekend", data, "b"))
    }

    @Test fun membershipsRetainOtherTicketsStarsOrderingAndVersion() {
        val choices = AlbumMembership(listOf("1", "2"))
        assertEquals(2, choices.count(albums[0]))
        assertEquals(1, choices.count(albums[1]))
        assertEquals(0, choices.count(albums[2]))
        assertEquals(data, choices.applyTo(data))
        choices.toggle(albums[0])
        choices.toggle(albums[2])
        val next = choices.applyTo(data)
        assertEquals(data.copy(albums = listOf(
            albums[0].copy(ticketIds = listOf("3")), albums[1], albums[2].copy(ticketIds = listOf("1", "2", "5"))
        )), next)
        choices.toggle(albums[1])
        assertEquals(listOf("1", "2", "4"), choices.applyTo(data).albums[1].ticketIds)
        assertEquals(listOf("4", "1"), data.albums[1].ticketIds)
    }

    @Test fun inboxDistinguishesTerminalStatusMissingTitlesAndCloudFailures() {
        val ref = MediaRef("a", "a", 64, "image/png", 10, 20, "saved")
        val ticket = Ticket("id", TicketFields("春日放映"), emptyMap(), 100L, 200L,
            1, 1, ref, null, "ready", null, "create")
        assertFalse(ticket.needsAttention())
        assertFalse(ticket.copy(processingStatus = "no_match").needsAttention())
        for (status in listOf("not_started", "queued", "ocr", "poster", "failed")) {
            assertTrue(status, ticket.copy(processingStatus = status).needsAttention())
        }
        assertTrue(ticket.copy(fields = TicketFields()).needsAttention())
        assertTrue(ticket.copy(original = ref.copy(cloudStatus = "not_configured")).needsAttention())
    }
}
