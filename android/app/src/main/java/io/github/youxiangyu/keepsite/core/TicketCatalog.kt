package io.github.youxiangyu.keepsite.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CancellationException

data class TicketAlbum(val id: String, val name: String, val ticketIds: List<String> = emptyList())

/** An account snapshot. Local edits preserve the version on which they were based. */
data class TicketCatalog(
    val userId: String,
    val version: String = "empty",
    val starred: List<String> = emptyList(),
    val albums: List<TicketAlbum> = emptyList(),
) {
    fun toggleStar(ticketId: String) =
        copy(starred = if (ticketId in starred) starred - ticketId else listOf(ticketId) + starred)

    fun createAlbum(name: String, ticketIds: Collection<String> = emptyList()) =
        copy(albums = listOf(TicketAlbum(UUID.randomUUID().toString(), name.trim(), ticketIds.distinct())) + albums)

    fun renameAlbum(id: String, name: String) =
        copy(albums = albums.map { if (it.id == id) it.copy(name = name.trim()) else it })

    fun deleteAlbum(id: String) = copy(albums = albums.filterNot { it.id == id })

    fun setAlbumTickets(id: String, ticketIds: Collection<String>, include: Boolean): TicketCatalog {
        val selection = ticketIds.toSet()
        return copy(albums = albums.map { album ->
            if (album.id != id) album else album.copy(ticketIds = if (include) (selection + album.ticketIds).toList()
                else album.ticketIds.filterNot { it in selection })
        })
    }
}

internal data class CatalogResult(val catalog: TicketCatalog?, val error: String = "")

/** The catalog has its own compare-and-set token, separate from the ticket sync cursor. */
internal class CatalogSync(private val request: (String, String, JSONObject?) -> JSONObject) {
    private val path = "/api/account/collections"

    private fun validate(value: TicketCatalog) {
        fun unique(ids: List<String>) {
            if (ids.toSet().size != ids.size) Wire.invalid()
            for (id in ids) Wire.id(id)
        }
        unique(value.starred)
        unique(value.albums.map { it.id })
        val names = hashSetOf<String>()
        for (album in value.albums) {
            val name = album.name
            if (name.isBlank() || name != name.trim() || name.codePointCount(0, name.length) > 40 ||
                name.any { it.code < 32 || it.code == 127 }) {
                throw ApiFailure(422, message = "请输入 1 至 40 个字的收藏夹名称。")
            }
            if (!names.add(name.lowercase())) throw ApiFailure(422, message = "已有同名收藏夹。")
            unique(album.ticketIds)
        }
    }

    private fun decode(owner: String, response: JSONObject, previous: TicketCatalog? = null): TicketCatalog {
        if (Wire.text(response, "userId", 512) != owner) {
            throw ApiFailure(401, message = "账号状态已改变，请重新登录。")
        }
        val version = Wire.id(response, "version")
        if (!response.has("catalog") && previous != null && previous.version == version) return previous
        val data = Wire.obj(response, "catalog")
        fun ids(obj: JSONObject, key: String): List<String> {
            val items = Wire.array(obj, key)
            return List(items.length()) { items.opt(it) as? String ?: Wire.invalid() }
        }
        val albums = Wire.array(data, "albums")
        val result = TicketCatalog(owner, version, ids(data, "starred"), List(albums.length()) { index ->
            val album = albums.opt(index) as? JSONObject ?: Wire.invalid()
            TicketAlbum(Wire.id(album, "id"), Wire.text(album, "name", 80), ids(album, "ticketIds"))
        })
        try { validate(result) } catch (_: ApiFailure) { Wire.invalid() }
        if (version == previous?.version && result != previous) Wire.invalid()
        return result
    }

    fun read(owner: String, previous: TicketCatalog? = null): TicketCatalog {
        if (previous != null && previous.userId != owner) throw CancellationException()
        val suffix = previous?.let { "?known=" + Wire.id(it.version) }.orEmpty()
        return decode(owner, request(path + suffix, "GET", null), previous)
    }

    fun save(current: TicketCatalog, next: TicketCatalog): CatalogResult {
        if (current.userId != next.userId) throw CancellationException()
        val conflict = "收藏已在其他设备更新，请核对后再试。"
        if (current.version != next.version) return CatalogResult(current, conflict)
        if (current == next) return CatalogResult(current)
        validate(next)
        val albums = JSONArray()
        for (album in next.albums) {
            albums.put(JSONObject().put("id", album.id).put("name", album.name).put("ticketIds", JSONArray(album.ticketIds)))
        }
        val catalog = JSONObject().put("starred", JSONArray(next.starred)).put("albums", albums)
        val body = JSONObject().put("userId", next.userId).put("version", Wire.id(next.version)).put("catalog", catalog)
        try {
            val saved = decode(next.userId, request(path, "PUT", body))
            if (saved.version == current.version || saved != next.copy(version = saved.version)) Wire.invalid()
            return CatalogResult(saved)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is ApiFailure && failure.status in setOf(401, 403, 413, 422)) throw failure
            // A missing response may mean that this exact write committed. Never replay a stale
            // whole-catalog update. A failed reconciliation disables editing until the next read.
            val latest = try {
                read(next.userId).also {
                    if (it.version == current.version && it != current) Wire.invalid()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (check: Exception) {
                if (check is ApiFailure && check.status == 401) throw check
                return CatalogResult(null, "收藏保存结果尚未确认，请刷新收藏后再试。")
            }
            if (latest == next.copy(version = latest.version)) return CatalogResult(latest)
            val error = if (latest != current) conflict else "未能保存收藏，请核对后重试。"
            return CatalogResult(latest, error)
        }
    }
}
