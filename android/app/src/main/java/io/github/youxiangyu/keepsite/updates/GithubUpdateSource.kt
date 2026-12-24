package io.github.youxiangyu.keepsite.updates

import okhttp3.OkHttpClient
import java.io.IOException
import java.net.URI

/** DownloadManager can persist the HTTPS target of a 301 in COLUMN_URI. */
internal fun trustedUpdateDownloadUri(value: String): Boolean = try {
    val uri = URI(value)
    uri.scheme == "https" && uri.host in setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
        && uri.port in setOf(-1, 443) && uri.rawUserInfo == null && uri.rawFragment == null
} catch (_: java.net.URISyntaxException) { false }

internal class GithubUpdateSource(client: OkHttpClient = publicUpdateClient()) : PublicUpdateSource(client) {
    override fun latest(): UpdateSnapshot? {
        val release = get("https://api.github.com/repos/${UpdatePolicy.REPOSITORY}/releases/latest", 256 * 1024, true) ?: return null
        val candidate = UpdatePolicy.release(release) ?: return null
        val record = candidate.verification?.let { requireNotNull(get(it.url, 64 * 1024, false)) }
        return UpdateSnapshot(release, record).also { it.checked() }
    }
    private fun get(initial: String, limit: Int, allowMissing: Boolean): String? {
        var url = initial
        repeat(5) {
            val uri = URI(url)
            require(trustedUpdateDownloadUri(url) || url == "https://api.github.com/repos/${UpdatePolicy.REPOSITORY}/releases/latest") { "版本查询跳转地址不受信任。" }
            getPublic(url, "application/vnd.github+json").use { response ->
                if (response.code in setOf(301, 302, 303, 307, 308)) {
                    url = uri.resolve(response.header("Location") ?: throw IOException("版本查询缺少跳转地址。")).toString()
                } else {
                    if (response.code == 404 && allowMissing) return null
                    if (response.code != 200) throw IOException("GitHub 返回 HTTP ${response.code}，请稍后重试。")
                    return response.readMetadata(limit)
                }
            }
        }
        throw IOException("版本查询跳转次数过多。")
    }
}
