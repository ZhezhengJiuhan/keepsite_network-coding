package io.github.youxiangyu.keepsite.updates

import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Query metadata concurrently, then hand exactly one checked snapshot to the existing download controller. */
internal class ParallelUpdateSource(
    private val installed: () -> UpdatePolicy.PackageIdentity,
    github: UpdateSource = GithubUpdateSource(),
    keepsite: UpdateSource = KeepsiteUpdateSource(installed),
    private val timeoutMillis: Long = 8_000,
    private val enabled: () -> Boolean = { true }
) : UpdateSource {
    private class Lane(val origin: UpdateOrigin, val source: UpdateSource) {
        // One stuck resolver must never occupy the other source's worker, even across foreground changes.
        val worker = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(1)).apply {
            allowCoreThreadTimeOut(true)
        }
    }
    private data class Choice(val snapshot: UpdateSnapshot, val code: Long?)
    private val lanes = listOf(Lane(UpdateOrigin.GITHUB, github), Lane(UpdateOrigin.KEEPSITE, keepsite))
    private var active: List<Future<Choice?>>? = null
    private var closed = false

    override fun latest() = query(null, false)

    override fun latestForRetry(previous: UpdateSnapshot, failedDownload: Boolean) = query(previous, failedDownload)

    private fun query(previous: UpdateSnapshot?, failedDownload: Boolean): UpdateSnapshot? {
        val current = installed()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val jobs = synchronized(this) {
            if (closed || !enabled()) throw CancellationException()
            check(active == null)
            lanes.map { lane ->
                lane.worker.purge()
                lane.worker.submit<Choice?> {
                    val snapshot = lane.source.latest() ?: return@submit null
                    require(snapshot.origin == lane.origin)
                    val (candidate, record) = snapshot.checked(fromStorage = false)
                    UpdatePolicy.action(candidate, record, current)
                    Choice(snapshot, record?.code)
                }
            }.also { active = it }
        }
        try {
            val available = mutableListOf<Choice>()
            var failed = false
            // Both jobs have already started. Even if the first times out, read a completed peer.
            jobs.forEachIndexed { index, job ->
                try {
                    job.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)?.let { available += it }
                } catch (_: TimeoutException) {
                    failed = true
                    job.cancel(true)
                    lanes[index].source.cancel()
                } catch (failure: ExecutionException) {
                    val cause = failure.cause
                    if (cause is Error) throw cause
                    failed = true
                }
            }
            synchronized(this) { if (active !== jobs || !enabled()) throw CancellationException() }
            if (available.isEmpty() && failed) throw IOException("暂时无法核实最新版本，请稍后重试。")
            // The stable order breaks equal versionCode ties in GitHub's favour. A historical GitHub
            // release without a record needs probing only if no verified upgrade is already known.
            val upgrade = available.maxByOrNull { it.code ?: 0L }?.takeIf { (it.code ?: 0L) > current.code }
            val best = upgrade ?: available.firstOrNull() ?: return null
            if (previous == null) return best.snapshot
            val (old, record) = previous.checked()
            if (record != null && best.code != null && best.code > record.code) return best.snapshot
            val original = available.firstOrNull { it.snapshot.origin == previous.origin }?.snapshot
                ?: throw IOException("上次的下载源暂时不可用，请稍后重新检查。")
            val peer = available.firstOrNull { it.snapshot.origin != previous.origin }?.snapshot
            if (failedDownload && peer != null && original.checked().first.identity == old.identity &&
                previous.sameVerifiedApk(original) && original.sameVerifiedApk(peer)) return peer
            return original
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException()
        } finally {
            synchronized(this) {
                if (active === jobs) {
                    if (jobs.any { !it.isDone }) cancel()
                    active = null
                }
            }
        }
    }

    @Synchronized override fun cancel() {
        val jobs = active ?: return
        active = null
        jobs.forEach { it.cancel(true) }
        lanes.forEach { it.source.cancel() }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        cancel()
        lanes.forEach { it.worker.shutdownNow(); it.source.close() }
    }
}
