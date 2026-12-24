package io.github.youxiangyu.keepsite

import io.github.youxiangyu.keepsite.core.MAX_SELECTION
import io.github.youxiangyu.keepsite.core.Ticket
import io.github.youxiangyu.keepsite.core.TicketCatalog
import io.github.youxiangyu.keepsite.ui.Presentation

enum class JournalLayout(val label: String, private val minColumnDp: Int, private val maxColumns: Int) {
    COMPACT("紧凑", 108, 6), LARGE("大图", 146, 4), LIST("列表", 1, 1);

    fun columns(availableDp: Float, fontScale: Float) =
        (availableDp / (minColumnDp * fontScale.coerceAtLeast(1f))).toInt().coerceIn(1, maxColumns)
}

enum class JournalFilter(val label: String) {
    ALL("全部电影票"), NOTES("有备注"), INCOMPLETE("待补全"), NO_POSTER("暂无海报");

    fun matches(ticket: Ticket) = when (this) {
        ALL -> true
        NOTES -> ticket.note.isNotBlank()
        INCOMPLETE -> ticket.fields.values().any(String::isBlank)
        NO_POSTER -> ticket.poster == null
    }
}

sealed interface LibraryScope {
    data object All : LibraryScope
    data class Period(val key: String) : LibraryScope
    data class Album(val id: String) : LibraryScope
    data object Stars : LibraryScope
}

internal data class PeriodTab(val key: String?, val title: String, val count: Int)

internal fun periodTabs(tickets: List<Ticket>, active: String?): List<PeriodTab> {
    val dates = tickets.map { Presentation.month(it.fields.showtime, it.createdAt) }
    val years = dates.size < 24 && dates.any { it.take(4) != dates.first().take(4) }
    val counts = dates.groupingBy { if (years) it.take(4) else it }.eachCount().toMutableMap()
    // Keep a chosen scope meaningful if a sync crosses the year/month density boundary.
    if (active != null && active !in counts) counts[active] = dates.count { it.startsWith(active) }
    return listOf(PeriodTab(null, "电影", tickets.size)) + counts.keys.sortedDescending().map {
        PeriodTab(it, if (it.length == 4) "${it}年" else Presentation.monthLabel(it), counts.getValue(it))
    }
}

internal data class FeaturedTicket(val ticket: Ticket, val index: Int, val ids: List<String>) {
    fun turn(by: Int): String? = if (ids.size < 2) null else ids[Math.floorMod(index + by, ids.size)]
}

data class JournalQuery(
    val month: String?, val day: String?, val text: String, val order: Int, val filter: JournalFilter,
    val scope: LibraryScope = LibraryScope.All,
) {
    fun results(tickets: List<Ticket>, catalog: TicketCatalog? = null): List<Ticket> {
        val members = when (scope) {
            is LibraryScope.Album -> catalog?.albums?.find { it.id == scope.id }?.ticketIds.orEmpty().toSet()
            LibraryScope.Stars -> catalog?.starred.orEmpty().toSet()
            else -> null
        }
        val subset = tickets.filter { ticket ->
            if (month != null) {
                Presentation.month(ticket.fields.showtime, ticket.createdAt) == month &&
                    (day == null || ticket.fields.showtime.startsWith("$month-$day" + "T"))
            } else (members == null || ticket.id in members) &&
                (scope !is LibraryScope.Period || Presentation.month(ticket.fields.showtime, ticket.createdAt).startsWith(scope.key)) &&
                filter.matches(ticket) && (text.isBlank() || TicketSearch.matches(text, ticket.fields.title, ticket.fields.cinema))
        }
        val latest = compareByDescending<Ticket> { it.createdAt }.thenBy { it.id }
        return subset.sortedWith(when (if (month == null) order else 2) {
            1 -> compareBy<Ticket> { it.createdAt }.thenBy { it.id }
            2 -> compareByDescending<Ticket> { it.fields.showtime }.then(latest)
            else -> latest
        })
    }

    internal fun feature(rows: List<Ticket>, catalog: TicketCatalog?, current: String?, layout: JournalLayout): FeaturedTicket? {
        if (layout != JournalLayout.LARGE || month != null || scope != LibraryScope.All ||
            order != 0 || filter != JournalFilter.ALL || text.isNotBlank() || rows.isEmpty()) return null
        val byId = rows.associateBy(Ticket::id)
        val ids = catalog?.starred.orEmpty().filter { it in byId }
        val index = ids.indexOf(current).coerceAtLeast(0)
        return FeaturedTicket(byId[ids.getOrNull(index)] ?: rows.first(), index, ids)
    }
}

/** Always select by ticket id, never by a recycled view or a stale adapter position. */
class JournalSelection {
    val ids = linkedSetOf<String>()
    var active = false
        private set
    private var anchor: String? = null

    fun start() { active = true }
    fun cancel() { ids.clear(); anchor = null; active = false }
    fun retain(visible: List<Ticket>) {
        val current = visible.mapTo(hashSetOf()) { it.id }
        ids.retainAll(current)
        if (anchor !in current) anchor = null
    }
    fun toggle(id: String): Boolean {
        if (!active) return false
        if (!ids.remove(id)) {
            if (ids.size >= MAX_SELECTION) return false
            ids.add(id)
        }
        anchor = id
        return true
    }
    fun extend(to: String, order: List<Ticket>): Boolean {
        if (!active) return false
        val first = order.indexOfFirst { it.id == anchor }
        val last = order.indexOfFirst { it.id == to }
        if (last < 0) return false
        if (first < 0) return toggle(to)
        return include(order.subList(minOf(first, last), maxOf(first, last) + 1))
    }
    fun include(tickets: List<Ticket>): Boolean {
        if (!active || tickets.size > MAX_SELECTION) return false
        val merged = ids + tickets.map(Ticket::id)
        if (merged.size > MAX_SELECTION) return false
        ids.addAll(merged)
        return true
    }
}

fun screeningDays(tickets: List<Ticket>, month: String): Map<String, Int> =
    tickets.asSequence().map { it.fields.showtime }
        .filter { it.startsWith("$month-") && it.length == 16 }
        .groupingBy { it.substring(8, 10) }.eachCount()
