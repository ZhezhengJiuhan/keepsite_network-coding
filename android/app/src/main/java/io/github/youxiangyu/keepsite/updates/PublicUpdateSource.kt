package io.github.youxiangyu.keepsite.updates

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/** One isolated public client per source. No business HttpApi, account cookies or authentication. */
internal fun publicUpdateClient() = OkHttpClient.Builder()
    .connectTimeout(4, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS)
    .followRedirects(false).followSslRedirects(false).build()

internal abstract class PublicUpdateSource(client: OkHttpClient) : UpdateSource {
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    protected fun getPublic(url: String, accept: String): Response {
        if (Thread.currentThread().isInterrupted) throw CancellationException()
        val request = Request.Builder().url(url).header("Accept", accept)
            .header("Cache-Control", "no-cache").header("User-Agent", "keepsite-android-updater").build()
        return http.newCall(request).execute()
    }

    protected fun Response.readMetadata(limit: Int): String {
        val content = body ?: throw IOException("版本查询正文缺失。")
        require(content.contentLength() <= limit) { "版本查询正文过大。" }
        val input = content.source()
        // Also bound chunked and transparently decompressed bodies before reading their contents.
        require(!input.request(limit + 1L)) { "版本查询正文过大。" }
        return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(input.readByteArray())).toString()
    }

    override fun cancel() = http.dispatcher.cancelAll()
    override fun close() {
        cancel()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }
}

internal class KeepsiteUpdateSource(
    private val installed: () -> UpdatePolicy.PackageIdentity,
    client: OkHttpClient = publicUpdateClient()
) : PublicUpdateSource(client) {
    override fun latest(): UpdateSnapshot? {
        val manifest = getPublic(KeepsiteRelease.LATEST, "application/json").use { response ->
            when (response.code) {
                404 -> return null
                200 -> response.readMetadata(KeepsiteRelease.MAX_BYTES)
                else -> throw IOException("keepsite 版本查询失败。")
            }
        }
        val snapshot = UpdateSnapshot(manifest, null, UpdateOrigin.KEEPSITE)
        val (candidate, record) = snapshot.checked()
        if (UpdatePolicy.action(candidate, record, installed()) == UpdatePolicy.Action.DOWNLOAD) {
            // Probe only the stable entry. Never follow, retain or enqueue the temporary Location.
            getPublic(candidate.apk.url, "*/*").use { response ->
                val target = response.headers("Location").singleOrNull()
                require(response.code == 302 && target != null && KeepsiteRelease.matchesRedirect(candidate, target)) {
                    "keepsite 下载地址无效。"
                }
            }
        }
        return snapshot
    }
}
