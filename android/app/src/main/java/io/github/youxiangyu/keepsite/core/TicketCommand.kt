package io.github.youxiangyu.keepsite.core

import org.json.JSONArray
import org.json.JSONObject

internal enum class TicketActionGate { REJECT, RECHECK, ALLOW }

/** Session refresh may replace the signed-in user without changing the HTTP epoch.
 * Do not depend on the catalog here: 412 recovery invalidates it before reporting the error. */
internal fun AppState.ticketActionGate(
    owner: String, accountId: String?, foreground: Boolean, epoch: Long, confirmedSessionEpoch: Long?, operation: String? = null,
): TicketActionGate = when {
    !foreground || owner.isBlank() || owner != accountId || session?.userId != owner ||
        operation != null && draft?.operationId != operation -> TicketActionGate.REJECT
    !ready || confirmedSessionEpoch != epoch -> TicketActionGate.RECHECK
    else -> TicketActionGate.ALLOW
}

/** Local keystrokes already accepted by the editor can outlive its Activity during rotation. */
internal fun AppState.acceptsLocalEdit(owner: String, operation: String): Boolean =
    session?.userId == owner && draft?.operationId == operation && !draft.pendingConfirmation

/** A retry of the same selection reuses its operation even when the list has been resorted. */
internal class TicketCommand private constructor(
    val path: String,
    val method: String,
    val ids: List<String>,
    private val versions: Map<String, Long>,
    val expectedCollectionVersion: String? = null,
) {
    val processing get() = versions.isEmpty()
    val key = if (processing) path else path + ":" + ids.joinToString(",") { "$it@${versions.getValue(it)}" } +
        expectedCollectionVersion?.let { ":catalog@$it" }.orEmpty()
    fun body(operation: String) = JSONObject().put("operationId", operation).apply {
        expectedCollectionVersion?.let { put("expectedCollectionVersion", it) }
        if (ids.size > 1) {
            put("ticketIds", JSONArray(ids))
            put("expectedVersions", JSONObject(versions))
        } else if (!processing) put("expectedVersion", versions.getValue(ids.single()))
    }

    companion object {
        private val identifier = Regex("[A-Za-z0-9_-]{1,120}")
        fun process(id: String): TicketCommand {
            require(id.matches(identifier))
            return TicketCommand("/api/tickets/$id/process", "POST", listOf(id), emptyMap())
        }

        fun delete(tickets: List<Ticket>, expectedCollectionVersion: String? = null): TicketCommand {
            val ids = tickets.map { it.id }.sorted()
            require(ids.size in 1..MAX_SELECTION && ids.distinct().size == ids.size)
            require(tickets.all { it.id.matches(identifier) && it.version > 0 })
            require(expectedCollectionVersion == null || expectedCollectionVersion.matches(identifier))
            val versions = tickets.associate { it.id to it.version }
            return if (ids.size == 1) TicketCommand("/api/tickets/${ids.single()}", "DELETE", ids, versions, expectedCollectionVersion)
                else TicketCommand("/api/tickets/batch-delete", "POST", ids, versions, expectedCollectionVersion)
        }
    }
}
