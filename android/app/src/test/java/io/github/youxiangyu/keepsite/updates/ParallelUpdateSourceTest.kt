package io.github.youxiangyu.keepsite.updates

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ParallelUpdateSourceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val installed = UpdatePolicy.PackageIdentity(UpdatePolicy.PACKAGE, 8, setOf(KeepsiteRelease.CERTIFICATE))
    private val apk = "test update bytes".toByteArray()
    private val hash = UpdatePolicy.digest(apk)
    private val artifact = "keepsite-v0.2.3-android.apk"
    private val stable = "https://keepsite.space/api/android/releases/$hash/$artifact"
    private val host = "memoverse-media-125647512944-apne1.s3.ap-northeast-1.amazonaws.com"
    private val signed = "https://$host/deploy/keepsite/android/$hash/$artifact?X-Amz-Algorithm=AWS4-HMAC-SHA256" +
        "&X-Amz-Credential=test%2F20261217%2Fap-northeast-1%2Fs3%2Faws4_request&X-Amz-Date=20261217T000000Z" +
        "&X-Amz-Expires=60&X-Amz-SignedHeaders=host&X-Amz-Signature=${"a".repeat(64)}&X-Amz-Security-Token=private-test-token%2B%2F%3D"
    private fun manifest(code: Int = 9) = JSONObject().put("versionCode", code).put("versionName", "0.2.3")
        .put("applicationId", UpdatePolicy.PACKAGE).put("sha256", hash).put("bytes", apk.size)
        .put("certificateSha256", KeepsiteRelease.CERTIFICATE).put("artifact", artifact).put("minSdk", 26)
        .put("notes", "更新说明\n\"电影\" 🎞").put("apiBaseUrl", "https://keepsite.space").put("sourceCommit", "b".repeat(40))
    private fun mirror(code: Int = 9) = UpdateSnapshot(manifest(code).toString(), null, UpdateOrigin.KEEPSITE)
    private fun github(code: Int?, signer: String = KeepsiteRelease.CERTIFICATE): UpdateSnapshot {
        fun asset(id: Int, name: String, content: ByteArray) = JSONObject().put("id", id).put("name", name)
            .put("state", "uploaded").put("size", content.size).put("digest", "sha256:${UpdatePolicy.digest(content)}")
            .put("browser_download_url", "https://github.com/${UpdatePolicy.REPOSITORY}/releases/download/v0.2.3/$name")
        val assets = JSONArray().put(asset(100, artifact, apk))
        val record = code?.let {
            manifest(it).put("certificateSha256", signer).toString().also { text ->
                assets.put(asset(101, "apk-verification.json", text.toByteArray()))
            }
        }
        return UpdateSnapshot(JSONObject().put("draft", false).put("prerelease", false).put("tag_name", "v0.2.3")
            .put("assets", assets).toString(), record)
    }

    @Test fun versionCodeWinsAndGitHubWinsTiesRegardlessOfResponseOrderOrTag() {
        fun choose(gh: UpdateSnapshot?, ks: UpdateSnapshot?) =
            ParallelUpdateSource({ installed }, UpdateSource { gh }, UpdateSource { ks }).use { it.latest() }
        assertEquals(mirror(10), choose(github(9), mirror(10)))
        assertEquals(github(10), choose(github(10), mirror(9)))
        assertEquals(github(9), choose(github(9), mirror(9)))
        assertEquals(mirror(), choose(github(null), mirror()))
        assertEquals(github(null), choose(github(null), mirror(8)))
        assertEquals(mirror(), choose(github(10, "f".repeat(64)), mirror()))
        assertEquals(mirror(), choose(github(10).copy(verification = null), mirror()))
        assertEquals(github(9), choose(github(9), mirror(10).copy(release = "{}")))
        assertEquals(mirror(), choose(null, mirror()))
        assertEquals(github(9), choose(github(9), null))
        assertNull(choose(null, null))
        assertThrows(IOException::class.java) { choose(null, mirror().copy(release = "{}")) }
        assertThrows(IOException::class.java) { choose(mirror(), github(11)) }
    }

    @Test fun bothRequestsStartBeforeEitherCanFinishAndOneFailureDoesNotPoisonThePeer() {
        for (failGithub in listOf(true, false)) {
            val both = CountDownLatch(2)
            fun query(gh: Boolean) = UpdateSource {
                both.countDown()
                assertTrue(both.await(2, TimeUnit.SECONDS))
                if (gh == failGithub) throw IOException("one endpoint offline")
                if (gh) github(10) else mirror()
            }
            ParallelUpdateSource({ installed }, query(true), query(false)).use {
                assertEquals(if (failGithub) mirror() else github(10), it.latest())
            }
        }
        val down = UpdateSource { throw IOException("private-test-token") }
        ParallelUpdateSource({ installed }, down, down).use { source ->
            val failure = assertThrows(IOException::class.java) { source.latest() }
            assertFalse(failure.toString().contains("private-test-token"))
        }
    }

    @Test(timeout = 5_000) fun deadlineInterruptsOnlyTheSlowSourceAndUsesCompletedPeer() {
        val stopped = CountDownLatch(1)
        val slow = UpdateSource {
            try { CountDownLatch(1).await(); null } finally { stopped.countDown() }
        }
        ParallelUpdateSource({ installed }, slow, UpdateSource { mirror() }, timeoutMillis = 750).use {
            assertEquals(mirror(), it.latest())
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
        }
    }

    @Test(timeout = 6_000) fun leavingForegroundCancelsBothChecksWithoutCachingTheResultAndAllowsANewCheck() {
        val waiting = CountDownLatch(2)
        val foreground = AtomicBoolean(true)
        fun query(gh: Boolean) = UpdateSource {
            if (waiting.count > 0) {
                waiting.countDown()
                CountDownLatch(1).await()
            }
            if (gh) github(9) else mirror()
        }
        val caller = Executors.newSingleThreadExecutor()
        try {
            ParallelUpdateSource({ installed }, query(true), query(false), enabled = foreground::get).use { source ->
                val future = caller.submit<UpdateSnapshot?> { source.latest() }
                assertTrue(waiting.await(2, TimeUnit.SECONDS))
                foreground.set(false)
                source.cancel()
                val failure = assertThrows(ExecutionException::class.java) { future.get(2, TimeUnit.SECONDS) }
                assertTrue(failure.cause is CancellationException)
                assertThrows(CancellationException::class.java) { source.latest() }
                foreground.set(true)
                assertEquals(github(9), source.latest())
            }
        } finally { caller.shutdownNow() }
    }

    @Test fun manifestRequiresEveryTypedFieldAndNeverFallsBackToUnverifiedProbing() {
        val snapshot = mirror()
        val (candidate, record) = snapshot.checked()
        assertEquals(stable, candidate.apk.url)
        assertEquals("更新说明\n\"电影\" 🎞", candidate.notes)
        assertEquals(9L, record!!.code)
        assertThrows(IllegalArgumentException::class.java) { UpdatePolicy.action(candidate, null, installed) }
        assertThrows(IllegalArgumentException::class.java) { snapshot.copy(verification = "{}").checked() }
        fun reject(text: String) {
            assertThrows(IllegalArgumentException::class.java) { snapshot.copy(release = text).checked() }
        }
        manifest().keys().forEach { key -> reject(manifest().apply { remove(key) }.toString()) }
        listOf("versionCode" to "9", "versionCode" to 0, "versionCode" to 2_147_483_648L, "versionName" to "0.02.3",
            "artifact" to "../$artifact", "artifact" to "keepsite-v0.2.4-android.apk", "bytes" to 0,
            "bytes" to UpdatePolicy.MAX_APK_BYTES + 1, "sha256" to "A".repeat(64), "certificateSha256" to "a".repeat(64),
            "applicationId" to "another.app", "sourceCommit" to "abcdef", "notes" to signed, "notes" to "a".repeat(20_001),
            "minSdk" to 27, "apiBaseUrl" to "http://keepsite.space", "downloadUrl" to signed).forEach { (key, bad) ->
            reject(manifest().put(key, bad).toString())
        }
        val text = snapshot.release
        reject(text.replace("\"versionCode\":9", "\"versionCode\":9.0"))
        reject(text.replace("\"versionCode\":9", "\"versionCode\":9e0"))
        reject(text.replaceFirst("{", "{\"bytes\":1,"))
        reject(text.replaceFirst("{", "{/*comment*/"))
        reject("$text{}")
        reject(" ".repeat(KeepsiteRelease.MAX_BYTES) + text)
        val archive = installed.copy(code = 9, versionName = "0.2.3")
        assertTrue(UpdatePolicy.newerArchive(candidate, record, installed, archive, 26))
        assertFalse(UpdatePolicy.newerArchive(candidate, record, archive, archive, 35))
        assertEquals(UpdatePolicy.Action.CURRENT, UpdatePolicy.action(candidate, record, archive.copy(code = 10)))
        for (mismatch in listOf(archive.copy(minSdk = 25), archive.copy(versionName = "0.2.2"), archive.copy(code = 10),
            archive.copy(name = "another.app"), archive.copy(signers = setOf("c".repeat(64))))) {
            assertThrows(IllegalArgumentException::class.java) { UpdatePolicy.newerArchive(candidate, record, installed, mismatch, 35) }
        }
    }

    @Test fun anonymousLookupAcceptsOnlyBoundedUtf8AndNeverFollowsOrPersistsTheSignedTarget() {
        val seen = mutableListOf<String>()
        fun fetch(code: Int = 200, body: ByteArray = mirror().release.toByteArray(), location: String = signed): UpdateSnapshot? {
            seen.clear()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val url = request.url.toString()
                seen += url
                assertEquals("GET", request.method)
                for (header in listOf("Authorization", "Cookie", "X-CSRF-Token", "X-Keepsite-Client", "Referer")) {
                    assertNull(request.header(header))
                }
                val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("test")
                when (url) {
                    KeepsiteRelease.LATEST -> response.code(code).header("Location", location).body(body.toResponseBody()).build()
                    stable -> response.code(302).header("Location", location).body("".toResponseBody()).build()
                    else -> throw AssertionError("Followed a temporary redirect")
                }
            }.build()
            return KeepsiteUpdateSource({ installed }, client).use { it.latest() }
        }
        val snapshot = requireNotNull(fetch())
        assertEquals(listOf("https://keepsite.space/api/android/releases/latest", stable), seen)
        assertFalse(snapshot.json().toString().contains("private-test-token"))
        assertEquals(mirror(8), fetch(body = mirror(8).release.toByteArray()))
        assertEquals(listOf(KeepsiteRelease.LATEST), seen)
        assertNull(fetch(404))
        for (status in listOf(302, 401, 503)) {
            assertThrows(IOException::class.java) { fetch(status) }
            assertEquals(listOf(KeepsiteRelease.LATEST), seen)
        }
        assertThrows(IllegalArgumentException::class.java) { fetch(body = ByteArray(KeepsiteRelease.MAX_BYTES + 1)) }
        assertThrows(java.nio.charset.CharacterCodingException::class.java) { fetch(body = byteArrayOf(-1)) }
        assertEquals(mirror(), fetch(location = signed.substringBefore("&X-Amz-Security-Token=")))
        for (bad in listOf(signed.replace("https:", "http:"), signed.replace(host, "$host.evil.test"), signed.replace(host, "user@$host"),
            signed.replace(host, "$host:444"), signed.replace(hash, "0".repeat(64)), signed.replace(artifact, "wrong.apk"),
            signed.replace("/deploy", "/%2e/deploy"), "$signed#fragment", stable, signed.substringBefore('?') + "?bad=1",
            "$signed&X-Amz-Expires=60", "$signed&extra=1", signed.replace("Expires=60", "Expires=600"),
            signed.replace("AWS4-HMAC-SHA256", "OTHER"), signed.replace("SignedHeaders=host", "SignedHeaders=other"),
            signed.replace("ap-northeast-1%2F", "us-east-1%2F"), signed.replace("20261217T", "2026T"),
            signed.replace("Signature=a", "Signature=g"), signed.substringBefore("private-test-token"))) {
            val failure = assertThrows(IllegalArgumentException::class.java) { fetch(location = bad) }
            assertFalse(failure.toString().contains("private-test-token"))
            assertEquals(2, seen.size)
        }
    }

    @Test fun coldStartResumesTheSingleSelectedTaskOnlyWithMatchingOriginAndDigest() {
        val file = File(temporary.newFolder(), "state.json")
        val folder = temporary.newFolder()
        val journal = FileUpdateJournal(file)
        var task: UpdateTask? = null
        var enqueued = 0
        val downloads = object : UpdateDownloads {
            override fun destination(token: String) = "file:///owned/$token.apk"
            override fun enqueue(source: String, destination: String, metered: Boolean): Long {
                assertEquals(stable, source)
                assertFalse(metered)
                enqueued++
                task = UpdateTask(1L, source, destination, DownloadPhase.PENDING)
                return 1L
            }
            override fun tasks() = listOfNotNull(task)
            override fun open(id: Long) = apk.inputStream()
            override fun remove(id: Long) { assertEquals(1L, id); task = null }
        }
        val packages = object : UpdatePackages {
            override val deviceApi = 35
            override fun installed() = this@ParallelUpdateSourceTest.installed
            override fun archive(file: File) = installed().copy(code = 9, versionName = "0.2.3")
        }
        val offline = UpdateSource { throw AssertionError("A live download must resume before querying") }
        fun controller(source: UpdateSource = offline) =
            UpdateController(source, FileUpdateJournal(file), downloads, UpdateFiles(folder), packages)
        ParallelUpdateSource({ installed }, UpdateSource { github(8) }, UpdateSource { mirror() }).use { source ->
            val core = controller(source)
            val pending = core.check(100) as UpdateStatus.Available
            assertEquals(mirror(), pending.snapshot)
            core.download(pending.snapshot)
        }
        assertEquals(1, enqueued)
        val entry = requireNotNull(journal.read().entry)
        // Simulate death between DownloadManager.enqueue and writing the task id.
        journal.write(UpdateJournal(100, entry.copy(taskId = null)))
        val original = requireNotNull(task)
        for (bad in listOf(github(9).checked().first.apk.url, "$stable?bad=1", signed.replace(hash, "f".repeat(64)))) {
            task = original.copy(source = bad)
            assertEquals(UpdateStatus.AwaitingOwnership, controller().resume())
            assertNull(journal.read().entry!!.taskId)
        }
        task = original.copy(source = signed)
        val progress = controller().check(101) as UpdateStatus.Transferring
        assertEquals(stable, progress.task.source)
        assertEquals(1L, journal.read().entry!!.taskId)
        assertEquals(1, enqueued)
        task = original.copy(source = signed, phase = DownloadPhase.SUCCESS)
        val ready = controller().resume() as UpdateStatus.Ready
        assertArrayEquals(apk, ready.file.readBytes())
        assertFalse(file.readText().contains("private-test-token"))
        val handoffs = FileHandoffStore(File(folder, "handoffs.json"))
        val transfer = UpdateHandoffs(handoffs)
        val attempt = requireNotNull(transfer.prepare(entry.snapshot, ready.identity, HandoffKind.INSTALL, false))
        transfer.issue(attempt.token)
        assertEquals(entry.snapshot, handoffs.read().active!!.update.snapshot)
        assertEquals(ready.identity, handoffs.read().active!!.update.target)
        ready.file.writeBytes(ByteArray(apk.size))
        assertThrows(IllegalArgumentException::class.java) { controller().resume() }
        assertEquals(UpdateStatus.Cancelled, controller().cancel())
        assertNull(task)
        assertEquals(UpdateStatus.Cancelled, controller().check(102))
        assertEquals(1, enqueued)
    }

    @Test fun missingSourceIsHistoricalGitHubOnly() {
        val old = github(9)
        val legacy = old.json().apply { remove("origin") }
        assertEquals(old, UpdateSnapshot.restore(legacy))
        val forged = mirror().json().apply { remove("origin") }
        assertThrows(IllegalArgumentException::class.java) { UpdateSnapshot.restore(forged) }
    }

    @Test fun aDebugAttachmentIsOnlyReadableInHistoricalJournalRecords() {
        val old = github(9)
        val debug = old.copy(release = old.release.replace(artifact, "keepsite-v0.2.3-android-DEBUG.APK"))
        assertNull(UpdatePolicy.release(debug.release))
        assertEquals(debug, UpdateSnapshot.restore(debug.json()))
        ParallelUpdateSource({ installed }, UpdateSource { debug }, UpdateSource { mirror() }).use {
            assertEquals(mirror(), it.latest())
        }
    }

    @Test fun onlyAnUnchangedAndFullyVerifiedTwinIsEligibleForAlternateSourceRetry() {
        val old = github(9)
        fun choose(gh: UpdateSnapshot?, ks: UpdateSnapshot?, failed: UpdateSnapshot, confirmed: Boolean = true) =
            ParallelUpdateSource({ installed }, UpdateSource { gh }, UpdateSource { ks }).use {
                it.latestForRetry(failed, confirmed)
            }
        assertEquals(mirror(), choose(old, mirror(), old))
        assertEquals(old, choose(old, mirror(), mirror()))
        assertEquals(mirror(10), choose(old, mirror(10), old))
        assertEquals(github(10), choose(github(10), mirror(10), old))
        assertEquals(old, choose(old, mirror(), old, confirmed = false))
        assertEquals(mirror(), choose(old, mirror(), mirror(), confirmed = false))
        assertEquals(old, choose(old, null, old))
        assertThrows(IOException::class.java) { choose(null, mirror(), old) }
        val replaced = old.copy(release = old.release.replace("\"id\":100", "\"id\":102"))
        assertNotEquals(old.checked().first.identity, replaced.checked().first.identity)
        assertEquals(replaced, choose(replaced, mirror(), old))
        val legacy = github(null)
        assertEquals(legacy, choose(legacy, mirror(), legacy))
        for (different in listOf(manifest().put("bytes", apk.size + 1), manifest().put("sha256", "1".repeat(64)),
            manifest().put("versionName", "0.2.4").put("artifact", "keepsite-v0.2.4-android.apk"),
            manifest().put("certificateSha256", "2".repeat(64)))) {
            assertEquals(old, choose(old, mirror().copy(release = different.toString()), old))
        }
    }

    @Test fun manualRetryProvesTheVisibleFailedTaskIsGoneBeforeSwitchingOnceAndNeverCarriesMeteredConsent() {
        val journal = FileUpdateJournal(File(temporary.newFolder(), "state.json"))
        val events = mutableListOf<String>()
        var task: UpdateTask? = null
        var refuseRemoval = false
        var githubUp = true
        var sequence = 0L
        val downloads = object : UpdateDownloads {
            override fun destination(token: String) = "file:///owned/$token.apk"
            override fun enqueue(source: String, destination: String, metered: Boolean): Long {
                assertNull("The previous download must be gone", task)
                events += "enqueue:${if (source == stable) "mirror" else "github"}:$metered"
                sequence++
                task = UpdateTask(sequence, source, destination, DownloadPhase.PENDING)
                return sequence
            }
            override fun tasks() = listOfNotNull(task)
            override fun remove(id: Long) {
                assertEquals(task!!.id, id)
                events += "remove:$id"
                if (!refuseRemoval) task = null
            }
            override fun open(id: Long): java.io.InputStream = throw AssertionError("Failed downloads must not open")
        }
        val packages = object : UpdatePackages {
            override val deviceApi = 35
            override fun installed() = this@ParallelUpdateSourceTest.installed
            override fun archive(file: File): UpdatePolicy.PackageIdentity = throw AssertionError("No finished APK")
        }
        val old = github(9)
        val identity = old.checked().first.identity
        val gh = UpdateSource { if (githubUp) old else null }
        ParallelUpdateSource({ installed }, gh, UpdateSource { mirror() }).use { source ->
            val core = UpdateController(source, journal, downloads, UpdateFiles(temporary.newFolder()), packages)
            core.download(old, metered = true, manual = true)
            task = task!!.copy(phase = DownloadPhase.FAILED)
            val shown = core.resume() as UpdateStatus.Failed
            assertEquals(1L, shown.taskId)
            assertThrows(IllegalArgumentException::class.java) { core.recheckForRetry(101, "other", shown.taskId) }
            assertEquals(shown, core.recheckForRetry(102, identity, 99))
            val failed = requireNotNull(task)
            task = failed.copy(phase = DownloadPhase.PAUSED)
            assertTrue(core.recheckForRetry(103, identity, shown.taskId) is UpdateStatus.Transferring)
            task = failed.copy(source = stable)
            assertEquals(UpdateStatus.AwaitingOwnership, core.recheckForRetry(104, identity, shown.taskId))
            assertEquals(listOf("enqueue:github:true"), events)
            task = failed
            val retry = core.recheckForRetry(105, identity, shown.taskId) as UpdateStatus.Available
            assertEquals(mirror(), retry.snapshot)
            val alternate = retry.snapshot.checked().first.identity
            val metered = allowMeteredForCandidate(true, identity, alternate)
            core.download(retry.snapshot, metered = metered, manual = true)
            assertEquals(listOf("enqueue:github:true", "remove:1", "enqueue:mirror:false"), events)
            assertEquals(UpdateStatus.Cancelled, core.cancel())
            assertEquals(UpdateStatus.Cancelled, core.download(old))
            assertEquals(UpdateStatus.Cancelled, core.check(100_000_000))
            assertEquals(2L, sequence)
            githubUp = false
            val pending = journal.read().pending!!.checked().first.identity
            val again = core.recheckForRetry(100_000_001, pending, null) as UpdateStatus.Available
            core.download(again.snapshot, manual = true)
            task = task!!.copy(phase = DownloadPhase.FAILED)
            val next = core.resume() as UpdateStatus.Failed
            githubUp = true
            refuseRemoval = true
            assertEquals(UpdateStatus.AwaitingOwnership, core.recheckForRetry(100_000_002, alternate, next.taskId))
            assertNotNull(journal.read().entry)
            assertEquals(3L, sequence)
        }
    }
}
