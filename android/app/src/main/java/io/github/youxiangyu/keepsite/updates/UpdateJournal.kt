package io.github.youxiangyu.keepsite.updates

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

data class UpdateSnapshot(val release: String, val verification: String?, val origin: UpdateOrigin = UpdateOrigin.GITHUB) {
    fun checked(fromStorage: Boolean = true): Pair<UpdatePolicy.Candidate, UpdatePolicy.Verification?> {
        if (origin == UpdateOrigin.KEEPSITE) {
            require(verification == null) { "keepsite 的发布信息必须独立完整。" }
            return KeepsiteRelease.parse(release)
        }
        val candidate = requireNotNull(UpdatePolicy.release(release, fromStorage)) { "保存的更新候选不再有效。" }
        val record = verification?.let { UpdatePolicy.verification(candidate, it.toByteArray(Charsets.UTF_8)) }
        require((candidate.verification == null) == (record == null)) { "保存的版本验证记录缺失。" }
        return candidate to record
    }

    internal fun json() = JSONObject().put("origin", origin.name).put("release", release)
        .put("verification", verification ?: JSONObject.NULL)

    internal fun sameVerifiedApk(other: UpdateSnapshot): Boolean {
        val (a, first) = checked()
        val (b, second) = other.checked()
        return first != null && second != null && first.code == second.code && first.versionName == second.versionName &&
            first.certificate == second.certificate && a.apk.sha256 == b.apk.sha256 && a.apk.bytes == b.apk.bytes
    }

    companion object {
        internal fun restore(value: JSONObject): UpdateSnapshot {
            // Schema 1 predates the second source. Never infer a mirror from a missing or broken GitHub record.
            val origin = if (!value.has("origin")) UpdateOrigin.GITHUB else UpdateOrigin.valueOf(value.get("origin") as String)
            val record = value.get("verification").let { if (it == JSONObject.NULL) null else requireNotNull(it as? String) }
            return UpdateSnapshot(requireNotNull(value.get("release") as? String), record, origin).also { it.checked() }
        }
    }
}

data class UpdateEntry(val snapshot: UpdateSnapshot, val token: String, val destination: String, val taskId: Long? = null,
                       val metered: Boolean = false, val cancelled: Boolean = false, val ready: Boolean = false) {
    init {
        require(UUID.fromString(token).toString() == token && destination.isNotBlank())
        require(taskId == null || taskId > 0)
    }
}
data class UpdateJournal(val lastSuccess: Long = 0, val entry: UpdateEntry? = null, val pending: UpdateSnapshot? = null, val dismissed: String? = null)
interface UpdateJournalStore {
    fun read(): UpdateJournal
    fun write(value: UpdateJournal)
}

/** Only update state, not account credentials. A bad journal is retained rather than silently reset. */
class FileUpdateJournal(file: File) : UpdateJournalStore {
    private val file = file.canonicalFile
    private val directory = requireNotNull(this.file.parentFile)
    override fun read(): UpdateJournal {
        if (!file.exists()) return UpdateJournal()
        require(file.length() <= 1024 * 1024) { "更新任务记录过大。" }
        val value = JSONObject(file.readText(Charsets.UTF_8))
        require(number(value, "schema") == 1L)
        val lastSuccess = number(value, "lastSuccess").also { require(it >= 0) }
        val pendingRaw = value.get("pending")
        require(pendingRaw == JSONObject.NULL || pendingRaw is JSONObject)
        val pending = (pendingRaw as? JSONObject)?.let { UpdateSnapshot.restore(it) }
        val dismissed = if (value.get("dismissed") == JSONObject.NULL) null else text(value, "dismissed").also { require(it.length in 1..500) }
        val raw = value.opt("entry")
        if (raw == JSONObject.NULL) return UpdateJournal(lastSuccess, pending = pending, dismissed = dismissed)
        require(raw is JSONObject)
        val snapshot = UpdateSnapshot.restore(raw)
        val entry = UpdateEntry(snapshot, text(raw, "token"), text(raw, "destination"),
            if (raw.opt("taskId") == JSONObject.NULL) null else number(raw, "taskId"),
            boolean(raw, "metered"), boolean(raw, "cancelled"), boolean(raw, "ready"))
        return UpdateJournal(lastSuccess, entry, pending, dismissed)
    }
    override fun write(value: UpdateJournal) {
        require(value.lastSuccess >= 0)
        val entry = value.entry?.let {
            it.snapshot.checked()
            it.snapshot.json()
                .put("token", it.token).put("destination", it.destination).put("taskId", it.taskId ?: JSONObject.NULL)
                .put("metered", it.metered).put("cancelled", it.cancelled).put("ready", it.ready)
        }
        val pending = value.pending?.let {
            it.checked()
            it.json()
        }
        val bytes = JSONObject().put("schema", 1).put("lastSuccess", value.lastSuccess).put("entry", entry ?: JSONObject.NULL).put("pending", pending ?: JSONObject.NULL)
            .put("dismissed", value.dismissed ?: JSONObject.NULL)
            .toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 1024 * 1024)
        require(directory.isDirectory || directory.mkdirs())
        val temporary = File(directory, file.name + ".tmp")
        FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
    private fun text(value: JSONObject, key: String) = requireNotNull(value.opt(key) as? String)
    private fun boolean(value: JSONObject, key: String) = requireNotNull(value.opt(key) as? Boolean)
    private fun number(value: JSONObject, key: String): Long = when (val raw = value.opt(key)) {
        is Int -> raw.toLong()
        is Long -> raw
        else -> throw IllegalArgumentException("更新任务数字字段无效。")
    }
}
