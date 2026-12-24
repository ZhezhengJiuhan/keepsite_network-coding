package io.github.youxiangyu.keepsite

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.content.FileProvider
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.youxiangyu.keepsite.core.*
import java.io.File
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise AndroidX results and real URI grants on an isolated emulator without opening a camera, account or network. */
@RunWith(AndroidJUnit4::class)
class TicketPhotoIntakeInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var state = AppState(ready = true, session = Session(userId = "test-a"))
    private val requests = mutableListOf<Pair<Uri, String>>()
    private var editors = 0
    private val controller = Proxy.newProxyInstance(
        AppController::class.java.classLoader, arrayOf(AppController::class.java)
    ) { _, method, args ->
        when (method.name) {
            "snapshot" -> state
            "newPhotoDraft" -> {
                requests.add((args!![0] as Uri) to (args[1] as String))
                state = state.copy(busy = "正在读取照片")
            }
            "selectPhoto" -> {
                assertEquals(state.session!!.userId, args!![1])
                requests.add((args[0] as Uri) to (args[2] as String))
                state = state.copy(busy = "正在读取照片")
            }
            else -> error(method.name)
        }
    } as AppController

    private class Owner(saved: Bundle? = null) : SavedStateRegistryOwner {
        override val lifecycle = LifecycleRegistry(this)
        val storage = SavedStateRegistryController.create(this)
        override val savedStateRegistry get() = storage.savedStateRegistry
        init {
            storage.performAttach()
            storage.performRestore(saved)
            lifecycle.currentState = Lifecycle.State.CREATED
        }
    }

    private inner class Registry : ActivityResultRegistry() {
        val launches = mutableListOf<Int>()
        var capture: Intent? = null
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            launches.add(requestCode)
            if (input is Uri) capture = contract.createIntent(context, input)
        }
    }

    private fun main(block: () -> Unit) {
        check(Build.FINGERPRINT.contains("emulator") || Build.MODEL.startsWith("sdk_") || Build.PRODUCT.startsWith("sdk_"))
        var failure: Throwable? = null
        instrumentation.runOnMainSync { try { block() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
    }

    private fun start(owner: Owner, registry: Registry): TicketPhotoIntake {
        val intake = TicketPhotoIntake(context, owner, registry, controller, { editors++ }, {})
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        return intake
    }

    @Test fun cancelledOrStalePickerNeverStartsAnotherOwnersDraft() = main {
        val registry = Registry()
        val intake = start(Owner(), registry)
        try {
            intake.launch(false)
            registry.dispatchResult<Uri?>(registry.launches.last(), null)
            assertFalse(intake.picking)
            intake.launch(false)
            val first = registry.launches.last()
            state = state.copy(session = Session(userId = "test-b"))
            intake.render(state)
            assertFalse(intake.picking)
            intake.launch(false)
            val second = registry.launches.last()
            assertNotEquals(first, second)
            registry.dispatchResult(first, Uri.parse("content://photos/a"))
            assertTrue(requests.isEmpty())
            assertTrue(intake.picking)
            val photo = Uri.parse("content://photos/b")
            registry.dispatchResult(second, photo)
            assertEquals(listOf(photo to "test-b"), requests)
            assertEquals(0, editors)
            state = state.copy(busy = "", draft = DraftView(null, TicketFields(), true, "", "draft", "upload"))
            intake.render(state)
            intake.render(state)
            assertEquals(1, editors)
            assertFalse(intake.picking)
        } finally { intake.close(false) }
    }

    @Test fun replacementIsBoundToTheOriginalDraftOperation() = main {
        val registry = Registry()
        val intake = start(Owner(), registry)
        try {
            val first = DraftView(null, TicketFields(), true, "", "old-draft", "upload")
            state = state.copy(draft = first)
            intake.launch(false, replace = true)
            state = state.copy(draft = first.copy(operationId = "new-draft"))
            registry.dispatchResult(registry.launches.last(), Uri.parse("content://photos/old"))
            assertTrue(requests.isEmpty())
            assertFalse(intake.picking)
            intake.launch(false, replace = true)
            val selected = Uri.parse("content://photos/new")
            registry.dispatchResult(registry.launches.last(), selected)
            assertEquals(listOf(selected to "new-draft"), requests)
            intake.render(state.copy(busy = ""))
            assertEquals(0, editors)
        } finally { intake.close(false) }
    }

    @Test fun galleryRejectsFileUrisAndTheAppsPrivateProviders() = main {
        val registry = Registry()
        val intake = start(Owner(), registry)
        try {
            for (value in listOf("file:///invalid", "content://${context.packageName}.ticketcamera/capture/other.jpg",
                "content://0@${context.packageName}.updates/current.apk")) {
                intake.launch(false)
                registry.dispatchResult(registry.launches.last(), Uri.parse(value))
                assertFalse(intake.picking)
            }
            assertTrue(requests.isEmpty())
            assertEquals(0, editors)
        } finally { intake.close(false) }
    }

    @Test fun restoredCameraLaunchKeepsOnePrivateFileUntilTheImportCompletes() = main {
        val owner = Owner()
        val registry = Registry()
        var intake = start(owner, registry)
        try {
            intake.launch(true)
            val intent = requireNotNull(registry.capture)
            val uri = requireNotNull(intent.clipData?.getItemAt(0)?.uri)
            assertEquals("${context.packageName}.ticketcamera", uri.authority)
            assertTrue(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
            assertThrows(IllegalArgumentException::class.java) {
                FileProvider.getUriForFile(context, uri.authority!!, File(context.cacheDir, "other-file.jpg"))
            }
            val file = File(File(context.cacheDir, "ticket-capture"), requireNotNull(uri.lastPathSegment))
            assertTrue(file.isFile)
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            val saved = Bundle().also { owner.storage.performSave(it) }
            val savedRegistry = Bundle().also { registry.onSaveInstanceState(it) }
            intake.close(true)
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
            assertTrue(file.isFile)
            val resumed = Registry()
            resumed.onRestoreInstanceState(savedRegistry)
            intake = start(Owner(saved), resumed)
            assertTrue(resumed.launches.isEmpty())
            context.contentResolver.openOutputStream(uri)!!.use { it.write(byteArrayOf(1, 2, 3)) }
            resumed.dispatchResult(registry.launches.single(), true)
            assertEquals(listOf(uri to "test-a"), requests)
            assertTrue(file.isFile)
            intake.render(state.copy(busy = "", error = "无效图片"))
            assertFalse(file.exists())
            assertFalse(intake.picking)
            assertEquals(0, editors)
        } finally { intake.close(false) }
    }

    @Test fun cameraCancellationRevokesAndRemovesItsOutput() = main {
        val registry = Registry()
        val intake = start(Owner(), registry)
        try {
            intake.launch(true)
            val uri = requireNotNull(registry.capture?.clipData?.getItemAt(0)?.uri)
            val file = File(File(context.cacheDir, "ticket-capture"), requireNotNull(uri.lastPathSegment))
            assertTrue(file.isFile)
            registry.dispatchResult(registry.launches.single(), false)
            assertFalse(file.exists())
            assertFalse(intake.picking)
            assertTrue(requests.isEmpty())
            assertEquals(0, editors)
        } finally { intake.close(false) }
    }
}
