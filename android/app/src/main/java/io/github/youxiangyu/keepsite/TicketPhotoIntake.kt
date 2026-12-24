package io.github.youxiangyu.keepsite

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import io.github.youxiangyu.keepsite.core.AppController
import io.github.youxiangyu.keepsite.core.AppState
import io.github.youxiangyu.keepsite.core.sha256
import java.io.File
import java.io.IOException
import java.util.UUID

class TicketCameraProvider : FileProvider()

/** The camera receives a single grant to a random file, never a draft or a cached account image. */
private class CaptureTicket : ActivityResultContracts.TakePicture() {
    override fun createIntent(context: Context, input: Uri): Intent =
        super.createIntent(context, input).apply {
            clipData = ClipData.newRawUri("ticket", input)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
}

internal class TicketPhotoIntake(
    private val context: Context,
    private val host: SavedStateRegistryOwner,
    private val registry: ActivityResultRegistry,
    private val controller: AppController,
    private val openEditor: () -> Unit,
    private val changed: () -> Unit,
) : DefaultLifecycleObserver {
    private enum class Phase { PICKING, READY, IMPORTING }
    private data class Request(
        val ownerKey: String, val draftId: String?, val token: String, val camera: Boolean,
        var phase: Phase = Phase.PICKING, var uri: Uri? = null,
    ) {
        val capture get() = if (camera) "ticket-$token.jpg" else null
    }

    private val directory = File(context.cacheDir, "ticket-capture")
    private val authority = "${context.packageName}.ticketcamera"
    private val providerKey = "keepsite.ticket.intake"
    private var pending: Request? = restore()
    val picking get() = pending != null
    private var resumed = false
    private var launcher: ActivityResultLauncher<*>? = null

    // Bind each system result to its original invocation. A late result cannot satisfy a new account's request.
    private fun register(request: Request, launch: Boolean) {
        val key = "keepsite.ticket.${request.token}"
        fun retain(value: ActivityResultLauncher<*>): Boolean {
            // AndroidX may synchronously deliver a restored result inside register().
            if (pending !== request || request.phase != Phase.PICKING) {
                value.unregister()
                return false
            }
            launcher = value
            return launch
        }
        val name = request.capture
        if (name == null) {
            val picker = registry.register(key, ActivityResultContracts.PickVisualMedia()) { uri ->
                if (pending === request && request.phase == Phase.PICKING) {
                    if (uri == null) finish()
                    else if (uri.scheme != "content" || uri.authority.isNullOrBlank() ||
                        uri.authority.orEmpty().substringAfterLast('@').startsWith(context.packageName + ".")) {
                        finish("无法读取所选照片，请从系统相册重新选择。")
                    } else accept(request, uri)
                }
            }
            if (retain(picker)) picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } else {
            val file = File(directory, name)
            val camera = registry.register(key, CaptureTicket()) { saved ->
                if (pending === request && request.phase == Phase.PICKING) {
                    if (!saved) finish()
                    else if (!file.isFile || file.length() == 0L) finish("没有收到照片，请重拍。")
                    else {
                        val uri = captureUri(file)
                        revoke(uri)
                        accept(request, uri)
                    }
                }
            }
            if (retain(camera)) camera.launch(captureUri(file))
        }
    }

    init {
        host.lifecycle.addObserver(this)
        host.savedStateRegistry.registerSavedStateProvider(providerKey) {
            Bundle().apply {
                pending?.let {
                    putString("owner", it.ownerKey)
                    putString("draft", it.draftId)
                    putString("token", it.token)
                    putBoolean("camera", it.camera)
                    putString("phase", it.phase.name)
                    if (it.phase == Phase.READY) putString("result", it.uri?.toString())
                }
            }
        }
        // A killed process may never receive a cancelled camera result.
        val expired = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        directory.listFiles()?.filter {
            it.name != pending?.capture && validName(it.name) && it.lastModified() < expired
        }?.forEach { it.delete() }
    }

    private fun restore(): Request? {
        val bundle = host.savedStateRegistry.consumeRestoredStateForKey(providerKey) ?: return null
        val owner = bundle.getString("owner") ?: return null
        val phase = Phase.entries.find { it.name == bundle.getString("phase") } ?: return null
        val token = bundle.getString("token") ?: return null
        if (runCatching { UUID.fromString(token).toString() }.getOrNull() != token) return null
        return Request(owner, bundle.getString("draft"), token, bundle.getBoolean("camera"), phase,
            bundle.getString("result")?.let(Uri::parse))
    }

    private fun validName(name: String) = Regex("ticket-[a-f0-9-]{36}[.]jpg").matches(name)
    private fun captureUri(file: File) = FileProvider.getUriForFile(context, authority, file)
    private fun revoke(uri: Uri) {
        context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    fun launch(takePhoto: Boolean, replace: Boolean = false) {
        val state = controller.snapshot()
        val owner = state.session?.userId ?: return
        if (picking || state.busy.isNotEmpty() || !state.ready) return
        if (replace != (state.draft != null) || state.draft?.pendingConfirmation == true) {
            Toast.makeText(context, "草稿有变化，请先查看当前录入。", Toast.LENGTH_SHORT).show()
            return
        }
        val request = Request(sha256(owner.toByteArray()), state.draft?.operationId, UUID.randomUUID().toString(), takePhoto)
        val name = request.capture
        pending = request
        changed()
        try {
            if (name != null) {
                if (!directory.isDirectory && !directory.mkdirs()) throw IOException()
                val file = File(directory, name)
                if (!file.createNewFile()) throw IOException()
            }
            register(request, launch = true)
        } catch (_: IOException) {
            finish("无法创建临时照片，请检查可用空间。")
        } catch (_: RuntimeException) {
            finish(if (takePhoto) "无法打开相机，请尝试从相册选择。" else "无法打开相册，请稍后重试。")
        }
    }

    private fun accept(request: Request, uri: Uri) {
        request.uri = uri
        request.phase = Phase.READY
        render(controller.snapshot())
    }

    override fun onResume(owner: LifecycleOwner) {
        resumed = true
        pending?.takeIf { it.phase == Phase.PICKING && launcher == null }?.let { register(it, launch = false) }
        render(controller.snapshot())
    }

    override fun onPause(owner: LifecycleOwner) { resumed = false }

    fun render(state: AppState) {
        val request = pending ?: return
        if (state.session == null) return
        val owner = state.session.userId
        if (owner == null || sha256(owner.toByteArray()) != request.ownerKey) {
            finish()
            return
        }
        if (!resumed || !state.ready || state.busy.isNotEmpty() || request.phase == Phase.PICKING) return
        if (request.phase == Phase.IMPORTING) {
            val created = request.draftId == null && state.draft?.let { it.hasPhoto && it.ticketId == null } == true
            finish()
            if (created) openEditor()
            return
        }
        val uri = request.uri
        if (uri == null || state.draft?.operationId != request.draftId || state.draft?.pendingConfirmation == true) {
            finish("草稿已变化，未替换原票。")
            return
        }
        request.phase = Phase.IMPORTING
        // AppRepository binds the request again inside its worker. Invalid input never creates a draft.
        if (request.draftId == null) controller.newPhotoDraft(uri, owner)
        else controller.selectPhoto(uri, owner, request.draftId)
        // A lost foreground lease may reject synchronously before a busy notification exists.
        if (pending === request) {
            val latest = controller.snapshot()
            if (latest.busy.isEmpty()) render(latest)
        }
    }

    private fun finish(message: String? = null) {
        val request = pending ?: return
        pending = null
        launcher?.unregister()
        launcher = null
        request.capture?.let { name ->
            val file = File(directory, name)
            if (file.exists()) {
                revoke(captureUri(file))
                file.delete()
            }
        }
        if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        changed()
    }

    fun close(changingConfigurations: Boolean) {
        host.lifecycle.removeObserver(this)
        host.savedStateRegistry.unregisterSavedStateProvider(providerKey)
        if (changingConfigurations) launcher?.unregister() else finish()
    }
}
