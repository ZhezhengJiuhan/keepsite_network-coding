package io.github.youxiangyu.keepsite.updates

import io.github.youxiangyu.keepsite.BuildConfig
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

/** The public manifest contains identities only. Neither a URL nor a redirect is accepted as a release field. */
internal object KeepsiteRelease {
    const val MAX_BYTES = 128 * 1024
    const val MIN_SDK = 26
    const val CERTIFICATE = "a13e743fd6754fddbe15c96e602d6bec10c6ba85019ea3c73488df25a802ca04"
    private const val BUCKET_HOST = "memoverse-media-125647512944-apne1.s3.ap-northeast-1.amazonaws.com"
    private const val ROOT = "${BuildConfig.API_BASE_URL}/api/android/releases"
    const val LATEST = "$ROOT/latest"
    private val versionPattern = Regex("(?:0|[1-9][0-9]{0,8})(?:[.](?:0|[1-9][0-9]{0,8})){2}")
    private val commitPattern = Regex("[0-9a-f]{40}")
    private val signingFields = setOf("X-Amz-Algorithm", "X-Amz-Credential", "X-Amz-Date", "X-Amz-Expires",
        "X-Amz-SignedHeaders", "X-Amz-Security-Token", "X-Amz-Signature")
    private val timestamp = Regex("[0-9]{8}T[0-9]{6}Z")
    private val credential = Regex("[A-Za-z0-9_-]+/[0-9]{8}/ap-northeast-1/s3/aws4_request")
    private val signature = Regex("[0-9a-f]{64}")
    private val fields = setOf("applicationId", "versionName", "versionCode", "artifact", "bytes", "sha256",
        "certificateSha256", "sourceCommit", "notes", "minSdk", "apiBaseUrl")

    fun url(hash: String, name: String) = "$ROOT/$hash/$name"

    fun parse(raw: String): Pair<UpdatePolicy.Candidate, UpdatePolicy.Verification> {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        val data = ManifestReader(raw).read()
        require(data.keys == fields)
        fun text(key: String) = requireNotNull(data[key] as? String)
        fun number(key: String) = requireNotNull(data[key] as? Long)
        require(text("applicationId") == UpdatePolicy.PACKAGE && text("apiBaseUrl") == BuildConfig.API_BASE_URL)
        require(number("minSdk") == MIN_SDK.toLong() && text("certificateSha256") == CERTIFICATE)
        require(commitPattern.matches(text("sourceCommit")))
        val version = text("versionName").also { require(versionPattern.matches(it)) }
        val code = number("versionCode").also { require(it in 1..Int.MAX_VALUE.toLong()) }
        val name = text("artifact").also { require(it == "keepsite-v$version-android.apk") }
        val hash = text("sha256").also(UpdatePolicy::requireSha256)
        val bytes = number("bytes").also { require(it in 1..UpdatePolicy.MAX_APK_BYTES) }
        val notes = text("notes")
        require(notes.codePointCount(0, notes.length) <= 20_000 && !notes.contains("X-Amz-", ignoreCase = true) &&
            notes.none { it < ' ' && it !in "\t\r\n" })
        val apk = UpdatePolicy.Asset(code, name, bytes, hash, url(hash, name))
        val candidate = UpdatePolicy.Candidate("v$version", notes, apk, null, UpdateOrigin.KEEPSITE)
        return candidate to UpdatePolicy.Verification(candidate.identity, code, version, CERTIFICATE)
    }

    /** A temporary S3 URI may be observed in memory. Never pass it to the journal, UI or downloader. */
    fun matchesRedirect(candidate: UpdatePolicy.Candidate, value: String): Boolean {
        if (candidate.origin != UpdateOrigin.KEEPSITE || value.length > 16 * 1024 || value.any { it !in '!'..'~' }) return false
        val uri = try { URI(value) } catch (_: URISyntaxException) { return false }
        if (uri.scheme != "https" || uri.rawAuthority != BUCKET_HOST || uri.rawFragment != null ||
            uri.rawPath != "/deploy/keepsite/android/${candidate.apk.sha256}/${candidate.apk.name}") return false
        // Check the same SigV4 shape as the public server. The bucket validates the actual signature.
        val query = mutableMapOf<String, String>()
        for (field in (uri.rawQuery ?: return false).split('&', limit = signingFields.size + 1)) {
            val key = field.substringBefore('=')
            if (key !in signingFields || key in query) return false
            val item = URLDecoder.decode(field.substringAfter('=', ""), "UTF-8")
            if (item.isEmpty() || item.any { it !in '!'..'~' }) return false
            query[key] = item
        }
        return query["X-Amz-Algorithm"] == "AWS4-HMAC-SHA256" && query["X-Amz-Expires"] == "60" &&
            query["X-Amz-SignedHeaders"] == "host" && timestamp.matches(query["X-Amz-Date"].orEmpty()) &&
            credential.matches(query["X-Amz-Credential"].orEmpty()) && signature.matches(query["X-Amz-Signature"].orEmpty())
    }

    // Android's JSONObject accepts comments, duplicate keys and non-JSON numbers. This flat public
    // contract has just two scalar types. Reject invalid tokens before either Android or JVM can coerce them.
    private class ManifestReader(private val raw: String) {
        private var at = 0
        fun read(): Map<String, Any> {
            val result = mutableMapOf<String, Any>()
            require(take('{'))
            do {
                val key = string()
                require(key in fields && key !in result && take(':'))
                space()
                result[key] = if (raw.getOrNull(at) == '"') string() else positiveInteger()
            } while (take(','))
            require(take('}'))
            space()
            require(at == raw.length)
            return result
        }
        private fun space() {
            while (at < raw.length && raw[at] in " \t\r\n") at++
        }
        private fun take(char: Char): Boolean {
            space()
            if (raw.getOrNull(at) != char) return false
            at++
            return true
        }
        private fun positiveInteger(): Long {
            require(at < raw.length && raw[at] in '1'..'9')
            val start = at
            while (at < raw.length && raw[at] in '0'..'9') at++
            return requireNotNull(raw.substring(start, at).toLongOrNull())
        }
        private fun string(): String {
            require(take('"'))
            val result = StringBuilder()
            while (at < raw.length) {
                val char = raw[at++]
                require(char >= ' ')
                if (char == '"') return result.toString().also { require(Charsets.UTF_8.newEncoder().canEncode(it)) }
                if (char != '\\') result.append(char)
                else {
                    require(at < raw.length)
                    when (val escape = raw[at++]) {
                        'u' -> {
                            require(at + 4 <= raw.length)
                            val digits = raw.substring(at, at + 4)
                            require(digits.all { it in "0123456789abcdefABCDEF" })
                            result.append(digits.toInt(16).toChar())
                            at += 4
                        }
                        else -> {
                            val index = "\"\\/bfnrt".indexOf(escape)
                            require(index >= 0)
                            result.append("\"\\/\b\u000c\n\r\t"[index])
                        }
                    }
                }
            }
            throw IllegalArgumentException("发布信息中的字符串不完整。")
        }
    }
}
