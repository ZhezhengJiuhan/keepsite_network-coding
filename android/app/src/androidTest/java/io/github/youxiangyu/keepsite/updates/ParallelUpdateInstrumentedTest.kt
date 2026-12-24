package io.github.youxiangyu.keepsite.updates

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.youxiangyu.keepsite.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Offline: exercise Android JSON, PackageManager and an isolated journal, without enqueuing a system download. */
@RunWith(AndroidJUnit4::class)
class ParallelUpdateInstrumentedTest {
    @Test fun currentVersionWithGithubUnavailableNeverDownloadsAndSurvivesJournalReopen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val packages = AndroidUpdatePackages(context)
        val installed = packages.installed()
        assertEquals(BuildConfig.APPLICATION_ID, installed.name)
        assertEquals(BuildConfig.VERSION_CODE.toLong(), installed.code)
        assertEquals(BuildConfig.VERSION_NAME, installed.versionName)
        assertEquals(installed, packages.archive(File(context.applicationInfo.sourceDir)))
        val manifest = JSONObject().put("applicationId", installed.name).put("apiBaseUrl", "https://keepsite.space")
            .put("versionName", installed.versionName).put("versionCode", installed.code).put("minSdk", 26)
            .put("artifact", "keepsite-v${installed.versionName}-android.apk").put("bytes", 1024)
            .put("certificateSha256", KeepsiteRelease.CERTIFICATE).put("sha256", "a".repeat(64))
            .put("sourceCommit", "b".repeat(40)).put("notes", "本次更新\n时间轴与收藏夹").toString()
        val started = CountDownLatch(2)
        fun rendezvous() {
            started.countDown()
            assertTrue(started.await(3, TimeUnit.SECONDS))
        }
        val github = UpdateSource { rendezvous(); throw IOException("offline") }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            rendezvous()
            assertEquals("https://keepsite.space/api/android/releases/latest", chain.request().url.toString())
            assertNull(chain.request().header("Cookie"))
            assertNull(chain.request().header("Authorization"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("offline")
                .code(200).body(manifest.toResponseBody()).build()
        }.build()
        val snapshot = ParallelUpdateSource(packages::installed, github, KeepsiteUpdateSource(packages::installed, client)).use {
            requireNotNull(it.latest())
        }
        val state = File.createTempFile("update-check-", ".json", context.cacheDir)
        try {
            FileUpdateJournal(state).write(UpdateJournal(pending = snapshot))
            val restored = requireNotNull(FileUpdateJournal(state).read().pending)
            assertEquals(snapshot, restored)
            val (candidate, record) = restored.checked()
            assertEquals(UpdateOrigin.KEEPSITE, candidate.origin)
            assertEquals(UpdatePolicy.Action.CURRENT, UpdatePolicy.action(candidate, record, installed))
            assertEquals("本次更新\n时间轴与收藏夹", candidate.notes)
            if (installed.signers != setOf(KeepsiteRelease.CERTIFICATE)) {
                val previous = installed.copy(code = installed.code - 1)
                val rejection = runCatching { UpdatePolicy.action(candidate, record, previous) }.exceptionOrNull()
                assertTrue(rejection is IllegalArgumentException)
            }
        } finally { state.delete() }
    }
}
