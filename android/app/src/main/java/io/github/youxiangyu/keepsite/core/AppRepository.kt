package io.github.youxiangyu.keepsite.core

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.Base64
import io.github.youxiangyu.keepsite.BuildConfig
import io.github.youxiangyu.keepsite.peer.NativePeer
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class AppRepository(context: Context) : AppController {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val mediaWorkers = Executors.newFixedThreadPool(4)
    private val photoImporter = PhotoImporter(this.context.contentResolver)
    private val listeners = CopyOnWriteArrayList<(AppState) -> Unit>()
    private val mediaJobs = CopyOnWriteArrayList<MediaJob>()
    private val secrets = SecretStore(context)
    private val api = HttpApi(BuildConfig.API_BASE_URL, secrets)
    private val lock = Any()
    private val actionScope = ThreadLocal<Long>()
    @Volatile private var state = AppState()
    @Volatile private var foreground = false
    @Volatile private var closed = false
    @Volatile private var peerWanted = true
    @Volatile private var peer: NativePeer? = null
    @Volatile private var cache: FileCache? = null
    private var cacheSubscription: Closeable? = null
    private var events: SyncEvents? = null
    private var sync: SyncEngine? = null
    private var accountId: String? = null
    private var draft: Draft? = null
    private val syncing = AtomicBoolean()
    private var pendingCoverRead: Triple<Long, String, Long>? = null
    private var confirmedSessionEpoch: Long? = null
    private val accountReadWorker = Executors.newSingleThreadExecutor()
    private val catalogSync = CatalogSync { path, method, body -> api.json(path, method, body) }
    private var catalogRead: Any? = null
    private var catalogWriting = false
    private var coverGeneration = 0L
    private var coverWriting = false
    private val accountRefresh = object : Runnable {
        override fun run() {
            if (!foreground || closed) return
            refreshCoverPreference()
            readCatalog(manual = false)
            main.postDelayed(this, 15_000)
        }
    }
    private val pending = HashMap<String, Pair<String, JSONObject>>()

    private data class Draft(
        val ticketId: String?, val createId: String, val fields: TicketFields, val initialFields: TicketFields,
        val operationId: String, val uploadId: String, val photo: File? = null, val mime: String = "",
        val pending: Boolean = false, val uploaded: MediaRef? = null, val uploadPending: Boolean = false,
        val note: String = "", val initialNote: String = "", val needsNoteReview: Boolean = false,
    ) {
        val awaitingConfirmation get() = pending || uploadPending
        fun view() = DraftView(ticketId, fields, photo != null, if (photo != null) "已选择原票照片" else "",
            operationId, uploadId, awaitingConfirmation, photo, initialFields, note, initialNote, needsNoteReview = needsNoteReview)
    }

    private fun current(expected: Long) = !closed && expected == api.epoch()
    private fun guard(expected: Long) { if (!current(expected)) throw CancellationException() }
    private fun publish(expected: Long? = actionScope.get(), predicate: () -> Boolean = { true }, update: (AppState) -> AppState) {
        val latest = synchronized(lock) {
            if (closed || expected?.let { it != api.epoch() } == true || !predicate()) return
            update(state).also { state = it }
        }
        main.post { if (!closed && state === latest) listeners.forEach { it(latest) } }
    }
    override fun snapshot() = state
    override fun subscribe(listener: (AppState) -> Unit): Closeable {
        listeners.add(listener); main.post { if (!closed && listener in listeners) listener(state) }
        return Closeable { listeners.remove(listener) }
    }
    private fun run(label: String = "", expected: Long = api.epoch(), completed: () -> Unit = {},
                    allowed: () -> Boolean = { true }, block: (Long) -> Unit) {
        val accepted = synchronized(lock) {
            if (!current(expected) || !allowed() || label.isNotEmpty() && state.busy.isNotEmpty()) false
            else {
                if (label.isNotEmpty()) publish(expected) { it.copy(busy = label, error = "", message = "", completedAuth = null) }
                true
            }
        }
        if (!accepted) { completed(); return }
        val action = Runnable {
            actionScope.set(expected)
            try {
                synchronized(lock) { guard(expected); if (!allowed()) throw CancellationException() }
                api.withScope(expected) { block(expected) }; guard(expected)
            }
            catch (_: CancellationException) { }
            catch (failure: Exception) {
                if (current(expected)) {
                    if (failure is ApiFailure && failure.status == 401 && api.session?.authenticated == true) expire(expected)
                    else publish(expected, predicate = allowed) { it.copy(error = failure.message?.take(500) ?: "操作未完成，请重试。") }
                }
            } finally {
                completed(); if (current(expected) && label.isNotEmpty()) publish(expected) { it.copy(busy = "") }
                actionScope.remove()
            }
        }
        try { worker.execute(action) }
        catch (_: java.util.concurrent.RejectedExecutionException) { completed() }
    }
    override fun clearNotice() = publish { it.copy(error = "", message = "", catalogError = "") }
    override fun setForeground(foreground: Boolean) {
        if (!foreground) photoImporter.cancel()
        synchronized(lock) {
            if (closed || this.foreground == foreground) return
            this.foreground = foreground
            if (!foreground) {
                api.cancelRequests(); stopNetwork(); mediaJobs.forEach(MediaJob::close)
                catalogRead = null
                publish { it.copy(connected = false, busy = "", peer = it.peer.copy(registered = false, sending = 0, receiving = 0)) }
            }
        }
        main.removeCallbacks(accountRefresh)
        if (foreground) { refresh(); main.postDelayed(accountRefresh, 15_000) }
    }
    private fun stopNetwork() {
        peer?.close(); peer = null; events?.close(); events = null
    }
    private fun stopAccount() {
        stopNetwork(); mediaJobs.forEach(MediaJob::close)
        cacheSubscription?.close(); cacheSubscription = null; cache?.close(); cache = null
        sync = null; accountId = null; draft = null; pending.clear()
        catalogRead = null; catalogWriting = false
        coverGeneration++; coverWriting = false; confirmedSessionEpoch = null
    }
    private fun expire(expected: Long, converted: Boolean = false) {
        synchronized(lock) {
            if (!current(expected)) return
            api.clearSession(); stopAccount()
            // This intentional invalidation owns the new anonymous generation.
            actionScope.set(api.epoch())
            publish { AppState(session = Session(configured = it.session?.configured ?: true,
                emailEnabled = it.session?.emailEnabled ?: true, googleEnabled = it.session?.googleEnabled ?: false),
                error = if (converted) "" else "登录状态已失效，请重新登录。",
                message = if (converted) "票夹已保留，请使用刚绑定的方式登录。" else "") }
        }
    }
    override fun refresh() = refresh(api.epoch())
    override fun refreshLibrary() = refreshLibraryFor(null)
    private fun refreshLibraryFor(recheck: String?, operation: String? = null, epoch: Long = api.epoch()) = run(
        if (recheck == null) "正在刷新票夹" else "正在核对账号与票夹", expected = epoch,
        allowed = { recheck == null || ticketGate(recheck, epoch, operation) != TicketActionGate.REJECT }
    ) { expected ->
        val before = state.tickets.associate { it.id to it.version }
        val oldCatalog = state.catalog?.version
        val owner = accountId ?: return@run
        val session = Wire.session(api.json("/api/auth/session", authenticated = false))
        guard(expected); install(session, expected)
        if (!session.authenticated || !foreground) return@run
        synchronize(expected, manual = true)
        if (owner != accountId) return@run
        val after = state.tickets.associate { it.id to it.version }
        val changes = (before.keys + after.keys).count { before[it] != after[it] }
        val result = when {
            recheck != null -> "账号与票夹已核对，请重新确认刚才的操作。"
            state.catalogError.isNotEmpty() -> "票夹已刷新，收藏同步失败"
            changes > 0 -> "更新了 $changes 张"
            oldCatalog != state.catalog?.version -> "收藏已更新"
            else -> "已是最新"
        }
        publish(expected) { it.copy(feedback = LibraryFeedback(result)) }
    }
    private fun refresh(expected: Long, owner: SyncEvents? = null) = run(expected = expected,
        allowed = { owner == null || events === owner && foreground }) {
        val session = Wire.session(api.json("/api/auth/session", authenticated = false))
        guard(it); install(session, it)
        if (session.authenticated && foreground) synchronize(it)
    }
    private fun install(session: Session, expected: Long) {
        synchronized(lock) {
            guard(expected)
            if (session.userId != accountId) {
                stopAccount()
                publish { AppState(session = session, busy = it.busy, peer = PeerView(enabled = peerWanted)) }
                accountId = session.userId
                if (session.userId != null) {
                    val directory = File(context.cacheDir, "media-v1/${sha256(session.userId.toByteArray())}")
                    val created = FileCache(directory)
                    cache = created
                    cacheSubscription = created.subscribe { publish(predicate = { cache === created }) { it.copy(cache = created.info()) } }
                    sync = SyncEngine(session.userId) { path -> api.json(path) }
                    restoreDraft()
                }
            }
            api.session = session
            confirmedSessionEpoch = expected
            publish { it.copy(session = session, error = "") }
            if (session.authenticated && foreground) {
                refreshCoverPreference()
                if (events == null) startNetwork(expected)
            }
        }
    }
    private fun startNetwork(expected: Long) {
        val userId = accountId ?: return
        val local = cache ?: return
        val owner = java.util.concurrent.atomic.AtomicReference<SyncEvents>()
        val port = SyncEvents(api, userId, hint = { server, cursor ->
            owner.get()?.let { source ->
                if (sync?.current?.serverId != server || (sync?.current?.cursor ?: -1) < cursor) scheduleSync(expected, source)
            }
        }, changed = { connected ->
            publish(expected, predicate = { owner.get() != null && events === owner.get() }) { it.copy(connected = connected) }
        }, authCheck = {
            owner.get()?.let { refresh(expected, it) }
        })
        owner.set(port)
        events = port
        if (peerWanted) peer = createPeer(userId, port, local, expected)
        sync?.current?.let { port.align(it.serverId) }
    }
    private fun scheduleSync(expected: Long, owner: SyncEvents) {
        if (!syncing.compareAndSet(false, true)) return
        run(expected = expected, completed = { syncing.set(false) },
            allowed = { events === owner && foreground }) { synchronize(it) }
    }
    private fun synchronize(expected: Long, receipt: Receipt? = null, manual: Boolean = false) {
        guard(expected)
        val engine = sync ?: throw ApiFailure(401, message = "请先登录。")
        val previousServer = engine.current?.serverId
        val value = engine.sync(receipt)
        guard(expected)
        cache?.setRefs(value.tickets.flatMap { listOfNotNull(it.original, it.poster) })
        guard(expected)
        val retainCatalog = value.capabilities.collections && previousServer == value.serverId
        publish {
            // A ticket deletion may also change the catalog. An earlier poll cannot
            // stand in for the read following the committed ticket change.
            if (!retainCatalog || it.cursor != value.cursor) catalogRead = null
            it.copy(tickets = value.tickets.sortedWith(compareByDescending<Ticket> { ticket -> ticket.createdAt }.thenBy { ticket -> ticket.id }),
                ready = true, lastSyncMillis = System.currentTimeMillis(), cursor = value.cursor, capabilities = value.capabilities, error = "",
                catalog = if (retainCatalog) it.catalog else null, catalogError = if (retainCatalog) it.catalogError else "")
        }
        events?.align(value.serverId)
        cache?.refresh()
        if (value.capabilities.collections) readCatalog(manual)
    }
    private fun authAction(label: String, path: String, body: JSONObject, success: String, submission: AuthSubmission? = null) = run(label) { expected ->
        api.json(path, "POST", body, false); guard(expected); publish { it.copy(message = success, completedAuth = submission) }
    }
    override fun startGuest() = signIn("/api/auth/guest", JSONObject())
    override fun login(email: String, password: String) =
        signIn("/api/auth/login", JSONObject().put("email", email).put("password", password))

    private fun signIn(path: String, body: JSONObject) = run("正在登录") { expected ->
        if (accountId != null) return@run
        val session = try {
            Wire.session(api.json(path, "POST", body, false))
        } catch (failure: ApiFailure) {
            if (path == "/api/auth/guest" && failure.status in setOf(404, 405))
                throw ApiFailure(message = "当前服务暂未开放游客体验，请使用其他方式登录。")
            throw failure
        }
        if (!session.authenticated || (path == "/api/auth/guest" && session.guestExpiresAt == null)) Wire.invalid()
        guard(expected); install(session, expected); if (foreground) synchronize(expected)
    }
    override fun register(submission: AuthSubmission, password: String) = authAction("正在注册", "/api/auth/register",
        JSONObject().put("email", submission.email).put("password", password), "请查收验证邮件，并输入验证码。", submission)
    override fun confirmEmail(email: String, code: String) = authAction("正在验证邮箱", "/api/auth/verify-email",
        JSONObject().put("email", email).put("code", code), "邮箱已验证，可以登录。")
    override fun resendEmail(email: String) = authAction("正在发送验证码", "/api/auth/resend-code", JSONObject().put("email", email), "验证码请求已提交，请查收邮件。")
    override fun resetPassword(submission: AuthSubmission) = authAction("正在发送重置邮件", "/api/auth/forgot-password", JSONObject().put("email", submission.email), "重置请求已提交，请查收邮件。", submission)
    override fun confirmPassword(email: String, code: String, password: String) = authAction("正在重置密码", "/api/auth/reset-password",
        JSONObject().put("email", email).put("code", code).put("password", password), "密码已重置，请重新登录。")
    private fun checkedCoverPreference(value: JSONObject): String =
        Wire.text(value, "coverPreference").also { if (it !in setOf("poster", "original")) Wire.invalid() }

    override fun refreshCoverPreference() {
        val scope = synchronized(lock) {
            val user = state.session?.userId ?: return
            val epoch = api.epoch()
            if (closed || !foreground || coverWriting || confirmedSessionEpoch != epoch) return
            val read = Triple(epoch, user, coverGeneration)
            if (pendingCoverRead == read) return
            pendingCoverRead = read
            read
        }
        val (expected, user, generation) = scope
        fun valid() = foreground && state.session?.userId == user && coverGeneration == generation && !coverWriting
        fun finished() = synchronized(lock) { if (pendingCoverRead == scope) pendingCoverRead = null }
        try {
            accountReadWorker.execute {
                try {
                    val value = api.withScope(expected) { checkedCoverPreference(api.json("/api/account/cover-preference")) }
                    publish(expected, predicate = { valid() && (state.coverPreference != value || state.coverPreferenceError.isNotEmpty()) }) {
                        it.copy(coverPreference = value, coverPreferenceError = "",
                            feedback = if (it.coverPreference != null && it.coverPreference != value)
                                LibraryFeedback("已同步封面设置 · " + if (value == "poster") "电影海报" else "原票照片")
                            else it.feedback)
                    }
                } catch (_: CancellationException) {
                } catch (failure: Exception) {
                    synchronized(lock) {
                        if (current(expected) && valid()) {
                            if (failure is ApiFailure && failure.status == 401) {
                                run(expected = expected, allowed = ::valid) {
                                    synchronized(lock) { if (valid()) expire(expected) }
                                }
                            } else publish(expected) { it.copy(coverPreferenceError = failure.message ?: "封面设置读取失败") }
                        }
                    }
                } finally { finished() }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { finished() }
    }

    override fun setCoverPreference(value: String) = run("正在保存封面设置") { expected ->
        require(value in setOf("poster", "original"))
        synchronized(lock) { guard(expected); coverGeneration++; coverWriting = true }
        try {
            val saved = checkedCoverPreference(api.json("/api/account/cover-preference", "PUT", JSONObject().put("coverPreference", value)))
            guard(expected)
            publish(expected) { it.copy(coverPreference = saved, coverPreferenceError = "", feedback = LibraryFeedback("封面偏好已保存")) }
        } finally {
            synchronized(lock) { coverGeneration++; coverWriting = false }
        }
    }
    // Called under lock. A foreground transition must first re-confirm the signed-in session.
    private fun ticketGate(owner: String, epoch: Long, operation: String? = null): TicketActionGate {
        if (!current(epoch) || operation != null && draft?.operationId != operation) return TicketActionGate.REJECT
        return state.ticketActionGate(owner, accountId, foreground, epoch, confirmedSessionEpoch, operation)
    }

    private fun canUseCatalog(owner: String, epoch: Long) =
        ticketGate(owner, epoch) == TicketActionGate.ALLOW && state.capabilities?.collections == true

    override fun refreshCatalog() {
        val reconfirm = synchronized(lock) {
            foreground && state.session?.authenticated == true && state.capabilities?.collections == true &&
                confirmedSessionEpoch != api.epoch()
        }
        if (reconfirm) refreshLibrary() else readCatalog(manual = false)
    }

    private fun readCatalog(manual: Boolean) {
        val owner = state.session?.userId ?: return
        val expected = api.epoch()
        val token = Any()
        val previous = synchronized(lock) {
            if (!canUseCatalog(owner, expected) || catalogWriting || !manual && catalogRead != null) return
            catalogRead = token
            state.catalog
        }
        fun valid() = catalogRead === token && canUseCatalog(owner, expected)
        fun finished() = synchronized(lock) { if (catalogRead === token) catalogRead = null }
        val read = Runnable {
            var expireOnWorker = false
            try {
                synchronized(lock) { if (!valid()) return@Runnable }
                val result = api.withScope(expected) { catalogSync.read(owner, previous) }
                publish(expected, predicate = { valid() && (result != previous || state.catalogError.isNotEmpty()) }) {
                    it.copy(catalog = result, catalogError = "")
                }
            } catch (_: CancellationException) {
            } catch (failure: Exception) {
                if (failure is ApiFailure && failure.status == 401) {
                    if (manual) throw failure
                    // Serialize expiry with login/logout and recheck this exact request before invalidating.
                    expireOnWorker = true
                    run(expected = expected, allowed = ::valid, completed = ::finished) { expire(it) }
                } else publish(expected, predicate = ::valid) {
                    it.copy(catalogError = failure.message?.take(500) ?: "收藏读取失败，请重试。")
                }
            } finally { if (!expireOnWorker) finished() }
        }
        // Only an explicit library refresh waits for the catalog. Polling never delays editing.
        if (manual) read.run()
        else try { accountReadWorker.execute(read) } catch (_: java.util.concurrent.RejectedExecutionException) { finished() }
    }

    override fun saveCatalog(value: TicketCatalog) {
        val expected = api.epoch()
        synchronized(lock) {
            if (!current(expected) || !foreground || state.session?.userId != value.userId || accountId != value.userId) return
            if (confirmedSessionEpoch != expected) {
                // Returning from the background can expose an old catalog before the session check completes.
                val message = "正在核对账号，请刷新票夹后重试。"
                publish(expected) { it.copy(catalogError = it.catalogError.ifBlank { message }, feedback = LibraryFeedback(message)) }
                return
            }
        }
        fun allowed() = canUseCatalog(value.userId, expected) && state.catalog != null
        run("正在保存收藏", expected, allowed = ::allowed) { epoch ->
            val previous = synchronized(lock) {
                guard(epoch)
                val snapshot = state.catalog ?: return@run
                catalogRead = null
                catalogWriting = true
                snapshot
            }
            try {
                val result = catalogSync.save(previous, value)
                val notice = when {
                    result.error.isNotEmpty() -> result.error
                    previous.starred.size < value.starred.size -> "已加入星标收藏"
                    previous.starred.size > value.starred.size -> "已取消星标"
                    previous.albums.size < value.albums.size -> "已创建收藏夹"
                    previous.albums.size > value.albums.size -> "已删除收藏夹，电影票已保留"
                    else -> "收藏夹已更新"
                }
                publish(epoch, predicate = ::allowed) {
                    it.copy(catalog = result.catalog, catalogError = result.error, feedback = LibraryFeedback(notice))
                }
            } catch (failure: ApiFailure) {
                if (failure.status == 401) throw failure
                val message = failure.message?.take(500) ?: "收藏未保存，请重试。"
                publish(epoch, predicate = ::allowed) { it.copy(catalogError = message, feedback = LibraryFeedback(message)) }
            } finally { synchronized(lock) { catalogWriting = false } }
        }
    }

    override fun refreshAccountMethods() = run("正在读取登录方式") { expected ->
        val methods = Wire.accountMethods(api.json("/api/auth/account/methods"))
        guard(expected); publish { it.copy(accountMethods = methods) }
    }
    override fun addAccountPassword(action: String, email: String, password: String, code: String) = run("正在添加邮箱密码") { expected ->
        require(action in setOf("register", "confirm", "link"))
        val body = JSONObject().put("email", email).put("password", password)
        if (action == "confirm") body.put("code", code)
        val result = api.json("/api/auth/account/password/$action", "POST", body)
        guard(expected)
        if (action == "register") {
            if (!Wire.bool(result, "verificationRequired")) Wire.invalid()
            val verifiedEmail = Wire.text(result, "email", 254)
            publish { it.copy(accountPasswordEmail = verifiedEmail, message = "请查收验证邮件，再输入验证码和刚设置的密码。") }
        } else {
            val methods = Wire.accountMethods(result)
            if (api.session?.guestExpiresAt != null) expire(expected, converted = true)
            else publish { it.copy(accountMethods = methods, accountPasswordEmail = null, message = "邮箱密码登录方式已添加。") }
        }
    }
    override fun startGoogle(openBrowser: (String) -> Unit) = startGoogle(false, openBrowser)
    override fun linkGoogle(openBrowser: (String) -> Unit) = startGoogle(true, openBrowser)
    private fun startGoogle(link: Boolean, openBrowser: (String) -> Unit) = run(if (link) "正在打开 Google 绑定" else "正在打开 Google 登录") { expected ->
        val verifier = randomProof(); val appState = randomProof()
        val challenge = Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val prefix = if (link) "/api/auth/account/google/native" else "/api/auth/native/google"
        val result = api.json("$prefix/start", "POST", JSONObject().put("challenge", challenge).put("state", appState), link)
        guard(expected)
        val url = Wire.text(result, "browserUrl", 4096)
        val parsed = Uri.parse(url)
        val origin = Uri.parse(api.origin)
        val launchPath = if (link) "/api/auth/account/google/launch" else "/api/auth/native/google/launch"
        if (parsed.scheme != "https" || parsed.authority != origin.authority || parsed.path != launchPath
            || parsed.fragment != null || parsed.queryParameterNames != setOf("flow") || parsed.getQueryParameter("flow").isNullOrEmpty()) Wire.invalid()
        val expires = Wire.number(result, "expiresAt")
        if (expires <= System.currentTimeMillis() || expires > System.currentTimeMillis() + 11 * 60_000) Wire.invalid()
        secrets.write("google-proof", NativeGoogleProof(verifier, appState, expires, if (link) "link" else "login", if (link) accountId else null).toJson().toString())
        main.post { if (current(expected)) openBrowser(url) }
    }
    override fun handleGoogleCallback(uri: Uri) = run("正在完成 Google 登录") { expected ->
        val saved = secrets.read("google-proof")?.let(::JSONObject)?.let(NativeGoogleProof::fromJson) ?: throw ApiFailure(message = "登录流程已结束，请重新发起。")
        // A browser return may recreate the process before onStart refreshes the stored session.
        if (saved.link && api.session == null) {
            val session = Wire.session(api.json("/api/auth/session", authenticated = false))
            guard(expected); install(session, expected)
        }
        val query = saved.callback(uri.toString(), accountId, System.currentTimeMillis())
        if (query["error"] != null) { secrets.clear("google-proof"); throw ApiFailure(message = "Google 授权未完成，请重试。") }
        val link = saved.link
        val result = api.json(saved.redeemPath, "POST", saved.redeemBody(query), link)
        guard(expected); secrets.clear("google-proof")
        if (link) {
            val methods = Wire.accountMethods(result)
            if (api.session?.guestExpiresAt != null) expire(expected, converted = true)
            else publish { it.copy(accountMethods = methods, message = "Google 登录方式已绑定。") }
            return@run
        }
        val session = Wire.session(result)
        if (!session.authenticated) Wire.invalid()
        install(session, expected); if (foreground) synchronize(expected)
    }
    private fun randomProof(): String = Base64.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    override fun logout() {
        photoImporter.cancel()
        synchronized(lock) {
            if (closed) return
            api.cancelRequests(); stopAccount(); secrets.clear("google-proof")
            val previous = state.session
            publish { AppState(session = previous?.copy(userId = null, csrfToken = "", email = "", name = "", guestExpiresAt = null), busy = "正在退出") }
        }
        worker.execute {
            var error = ""
            try { api.json("/api/auth/logout", "POST", JSONObject()) }
            catch (_: Exception) { error = "已在本机退出，服务器会话撤销尚未确认。" }
            finally {
                synchronized(lock) {
                    api.clearSession(); stopAccount()
                    publish { it.copy(session = it.session?.copy(userId = null, csrfToken = "", email = "", name = "", guestExpiresAt = null),
                        tickets = emptyList(), ready = false, connected = false, draft = null, busy = "", message = error.ifEmpty { "已退出。" }) }
                }
            }
        }
    }

    private fun draftDirectory(): File {
        val id = accountId ?: throw ApiFailure(401, message = "请先登录。")
        return File(context.noBackupFilesDir, "draft-v1/${sha256(id.toByteArray())}").apply { mkdirs() }
    }
    private fun persistDraft(active: Draft) {
        val file = AtomicFile(File(draftDirectory(), "draft.json"))
        val body = JSONObject().put("ticketId", active.ticketId ?: JSONObject.NULL).put("createId", active.createId)
            .put("note", active.note).put("initialNote", active.initialNote)
            .put("needsNoteReview", active.needsNoteReview)
            .put("fields", Wire.fieldsJson(active.fields)).put("initialFields", Wire.fieldsJson(active.initialFields))
            .put("operationId", active.operationId).put("uploadId", active.uploadId).put("pending", active.pending).put("uploadPending", active.uploadPending)
            .put("photo", active.photo?.name ?: JSONObject.NULL).put("mime", active.mime)
        val output = file.startWrite()
        try { output.write(body.toString().toByteArray()); file.finishWrite(output) }
        catch (failure: Exception) { file.failWrite(output); throw failure }
    }
    private fun restoreDraft() {
        try {
            val directory = draftDirectory()
            val file = File(directory, "draft.json")
            if (!file.isFile || file.length() > 32768) return
            val data = AtomicFile(file).openRead().use { JSONObject(it.readBytes().toString(Charsets.UTF_8)) }
            val filename = Wire.nullable(data, "photo", 100)
            val photo = filename?.let {
                if (!it.matches(Regex("photo-[a-f0-9-]+"))) Wire.invalid()
                File(directory, it).takeIf { selected -> selected.isFile && selected.length() in 1..MAX_IMAGE_BYTES }
                    ?: throw ApiFailure(message = "未提交照片已不可用，请重新选择。")
            }
            draft = Draft(Wire.nullable(data, "ticketId", 120), Wire.id(data, "createId"), Wire.fields(Wire.obj(data, "fields")),
                Wire.fields(Wire.obj(data, "initialFields")), Wire.id(data, "operationId"), Wire.id(data, "uploadId"), photo,
                Wire.string(data, "mime", 50), Wire.bool(data, "pending"),
                uploadPending = if (data.has("uploadPending")) Wire.bool(data, "uploadPending") else false,
                note = if (data.has("note")) Wire.string(data, "note", MAX_NOTE_LENGTH * 2) else "",
                initialNote = if (data.has("initialNote")) Wire.note(data, "initialNote") else "",
                needsNoteReview = data.has("needsNoteReview") && Wire.bool(data, "needsNoteReview"))
            publish { it.copy(draft = draft?.view()) }
        } catch (_: Exception) { publish { it.copy(error = "未提交草稿无法恢复，请重新选择原票。") } }
    }
    private fun setDraft(value: Draft?) {
        if (value != null) persistDraft(value)
        draft = value
        publish { it.copy(draft = value?.view()) }
    }
    private fun freshDraft() = Draft(null, UUID.randomUUID().toString(), TicketFields(), TicketFields(),
        UUID.randomUUID().toString(), UUID.randomUUID().toString())
    override fun newDraft() = run {
        if (draft != null) { publish { it.copy(message = "请先完成或放弃当前草稿。") }; return@run }
        if (accountId == null) throw ApiFailure(401, message = "请先登录。")
        setDraft(freshDraft())
    }
    override fun editDraft(ticketId: String) = run {
        if (draft != null) { publish { it.copy(message = "请先完成或放弃当前草稿。") }; return@run }
        val ticket = state.tickets.find { it.id == ticketId } ?: throw ApiFailure(message = "该电影票已不可用。")
        setDraft(Draft(ticket.id, ticket.id, ticket.fields, ticket.fields, UUID.randomUUID().toString(),
            UUID.randomUUID().toString(), note = ticket.note, initialNote = ticket.note))
    }
    // Photo/network leases end on rotation. A local edit remains valid for this owner and draft.
    private fun localEdit(owner: String, operation: String, update: (Draft) -> Draft) {
        fun allowed() = !closed && accountId == owner && state.acceptsLocalEdit(owner, operation)
        synchronized(lock) {
            if (!allowed()) return
            worker.execute {
                synchronized(lock) {
                    val active = draft
                    if (allowed() && operation == active?.operationId && !active.awaitingConfirmation) {
                        val next = update(active)
                        // Keep the displayed edit authoritative even when AtomicFile fails. saveDraft
                        // must durably record its pending operation before it can send a mutation.
                        draft = next
                        val stored = try { persistDraft(next); true } catch (_: Exception) { false }
                        publish { it.copy(draft = next.view().copy(memoryOnly = !stored)) }
                    }
                }
            }
        }
    }
    override fun setDraftFields(fields: TicketFields, owner: String, operation: String) =
        localEdit(owner, operation) { it.copy(fields = fields) }
    override fun setDraftNote(value: String, owner: String, operation: String) {
        if (value.length <= MAX_NOTE_LENGTH * 2) localEdit(owner, operation) { it.copy(note = value) }
    }
    override fun resolveNoteConflict(latest: String, keepDraft: Boolean, owner: String, operation: String) =
        localEdit(owner, operation) { active ->
            if (state.tickets.find { it.id == active.ticketId }?.note != latest) active
            else active.copy(note = if (keepDraft) active.note else latest, initialNote = latest, needsNoteReview = false)
        }
    override fun newPhotoDraft(uri: Uri, owner: String) = importPhoto(uri, owner, null)
    override fun selectPhoto(uri: Uri, owner: String, operation: String) = importPhoto(uri, owner, operation)
    private fun importPhoto(uri: Uri, owner: String, operation: String?) = run("正在读取照片", allowed = {
        foreground && accountId == owner && state.session?.userId == owner && draft?.operationId == operation
    }) { expected ->
        val previous = draft
        if (previous?.awaitingConfirmation == true) throw ApiFailure(message = "请先核对上次提交结果。")
        val prepared = photoImporter.read(uri)
        val bytes = prepared.bytes
        val ref = prepared.media
        val file = synchronized(lock) {
            guard(expected)
            if (accountId != owner || draft !== previous) throw CancellationException()
            File(draftDirectory(), "photo-${UUID.randomUUID()}")
        }
        try {
            FileOutputStream(file).use { out -> out.write(bytes); out.fd.sync() }
            synchronized(lock) {
                guard(expected)
                if (accountId != owner || draft !== previous) throw CancellationException()
                val active = previous ?: freshDraft()
                setDraft(active.copy(photo = file, mime = ref.mimeType, uploadId = UUID.randomUUID().toString(), uploaded = null))
                active.photo?.delete()
                if (prepared.converted) publish { it.copy(message = "HEIC/HEIF 已转为 JPEG；较大图片会缩小，手机源文件未修改，云端仅保存转换结果。") }
            }
        } catch (failure: Exception) { file.delete(); throw failure }
    }
    private fun applied(operationId: String): Receipt? {
        val value = api.json("/api/operations/$operationId")
        if (Wire.id(value, "operationId") != operationId) Wire.invalid()
        if (!Wire.bool(value, "applied")) {
            if (!value.has("committedCursor") || !value.isNull("committedCursor")) Wire.invalid()
            return null
        }
        return Wire.receipt(value, operationId)
    }
    override fun saveDraft(owner: String, operation: String) = runOwned(owner, "正在保存并核对", operation) { expected ->
        var active = draft ?: throw ApiFailure(message = "当前没有草稿。")
        if (active.needsNoteReview) throw ApiFailure(message = "请核对另一台设备保存的备注后再提交。")
        Wire.validateFields(active.fields)
        if (active.pending) {
            val receipt = applied(active.operationId)
            if (receipt != null) {
                confirmSavedDraft(active, expected, receipt); return@runOwned
            }
        }
        if (active.ticketId == null && active.photo == null) throw ApiFailure(message = "请先选择原票照片。")
        val fields = JSONObject()
        FIELD_NAMES.zip(active.fields.values()).forEachIndexed { index, (key, value) ->
            if (active.ticketId == null && value.isNotEmpty() || active.ticketId != null && value != active.initialFields.values()[index]) fields.put(key, value.trim())
        }
        val noteChanged = active.note.trim() != active.initialNote
        if (active.note.codePointCount(0, active.note.length) > MAX_NOTE_LENGTH)
            throw ApiFailure(message = "备注最多 500 字。")
        if (active.ticketId != null && fields.length() == 0 && active.photo == null && !noteChanged)
            throw ApiFailure(message = "还没有修改内容。")
        val body = JSONObject().put("operationId", active.operationId).put("fields", fields)
        if (noteChanged) {
            body.put("note", active.note.trim())
            if (active.ticketId != null) body.put("expectedNote", active.initialNote)
        }
        if (active.photo != null) {
            publish(expected) { it.copy(busy = "正在上传或核对原票") }
            val uploaded = prepareDraftUpload(prepare = {
                var result = active.uploaded
                if (result == null) {
                    try {
                        val status = api.json("/api/uploads/${active.uploadId}")
                        if (Wire.id(status, "uploadId") != active.uploadId) Wire.invalid()
                        val kind = Wire.text(status, "status", 20)
                        if (kind in setOf("stored", "attached")) result = Wire.media(Wire.obj(status, "asset"), true)
                        else if (kind != "pending" || !status.has("asset") || !status.isNull("asset")) Wire.invalid()
                    } catch (failure: ApiFailure) { if (failure.status != 404) throw failure }
                }
                if (result == null) {
                    // Local preparation cannot leave a fresh draft waiting for a request never sent.
                    ImageFiles.inspect(active.photo!!.readBytes()); guard(expected)
                    active = active.copy(uploadPending = true); setDraft(active)
                    result = api.upload(active.photo!!, active.mime, active.uploadId)
                }
                result
            }, rejected = { if (current(expected)) setDraft(active.copy(uploadPending = false)) })
            guard(expected)
            active = active.copy(uploaded = uploaded, uploadPending = false); setDraft(active)
            body.put("originalAssetId", uploaded.assetId)
        }
        val path: String
        val method: String
        if (active.ticketId == null) { path = "/api/tickets"; method = "POST"; body.put("id", active.createId) }
        else { path = "/api/tickets/${active.ticketId}"; method = "PATCH" }
        publish(expected) { it.copy(busy = "正在确认保存") }
        active = active.copy(pending = true); setDraft(active)
        confirmDraftSubmission(active.operationId,
            write = {
                try { api.json(path, method, body) }
                catch (failure: ApiFailure) {
                    if (failure.status == 412) refresh(expected)
                    throw failure
                }
            },
            rejected = { if (current(expected)) setDraft(active.copy(pending = false)) },
            confirm = { receipt -> confirmSavedDraft(active, expected, receipt) })
    }
    private fun confirmSavedDraft(active: Draft, expected: Long, receipt: Receipt) {
        synchronize(expected, receipt)
        guard(expected)
        if (draft?.operationId != active.operationId) return
        val id = active.ticketId ?: active.createId
        val current = state.tickets.find { it.id == id }
        val submitted = active.note.trim()
        if (submitted != active.initialNote && current?.note != submitted) {
            // The first write was accepted. A retry must edit the saved ticket, never create a second copy.
            val fields = current?.fields ?: active.fields
            setDraft(Draft(id, id, fields, fields, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                note = active.note, initialNote = current?.note.orEmpty(), needsNoteReview = true))
            active.photo?.delete()
            return
        }
        finishDraft(active, expected, "电影票已保存")
    }
    private fun finishDraft(active: Draft, expected: Long, feedback: String) {
        guard(expected)
        if (draft?.operationId != active.operationId) return
        AtomicFile(File(draftDirectory(), "draft.json")).delete(); active.photo?.delete(); draft = null
        publish { it.copy(draft = null, message = "", error = "", feedback = LibraryFeedback(feedback)) }
    }
    override fun discardDraft(owner: String, operation: String) = runOwned(owner, "正在关闭草稿", operation) { expected ->
        val active = draft ?: return@runOwned
        if (active.awaitingConfirmation) {
            val receipt = applied(active.operationId)
            if (receipt == null) throw ApiFailure(message = "提交结果尚未确认，请先核对并重试保存。")
            synchronize(expected, receipt)
        }
        finishDraft(active, expected, if (active.awaitingConfirmation) "已核对保存结果" else "已关闭草稿")
    }
    private fun runOwned(owner: String, label: String, operation: String? = null, block: (Long) -> Unit) {
        val epoch = api.epoch()
        fun gate() = ticketGate(owner, epoch, operation)
        when (synchronized(lock) { gate() }) {
            TicketActionGate.REJECT -> return
            // The user's next explicit action can retry. The old mutation is never queued.
            TicketActionGate.RECHECK -> return refreshLibraryFor(owner, operation, epoch)
            TicketActionGate.ALLOW -> Unit
        }
        // run() checks the original owner both before enqueueing and after any earlier refresh.
        run(label, expected = epoch, allowed = { gate() == TicketActionGate.ALLOW }, block = block)
    }

    private fun ticketAction(owner: String, request: TicketCommand) =
        runOwned(owner, if (request.processing) "正在重新处理" else "正在删除") { expected ->
            if (!state.tickets.mapTo(hashSetOf()) { it.id }.containsAll(request.ids))
                throw ApiFailure(message = "票夹已变化，请重新选择。")
            val (operation, body) = synchronized(lock) {
                guard(expected)
                pending.getOrPut(request.key) {
                    val id = UUID.randomUUID().toString()
                    id to request.body(id)
                }
            }
            val receipt = try {
                applied(operation) ?: Wire.receipt(api.json(request.path, request.method, body), operation)
            } catch (failure: ApiFailure) {
                if (failure.status == 412) {
                    synchronized(lock) { guard(expected); pending.remove(request.key) }
                    if (request.expectedCollectionVersion != null) {
                        // A folder change may leave the ticket cursor untouched. Invalidate any
                        // earlier poll, fetch both snapshots, and never replay the old confirmation.
                        publish(expected) {
                            catalogRead = null
                            it.copy(catalog = null, catalogError = "收藏已变化，正在重新核对。",
                                feedback = LibraryFeedback("电影票或收藏已变化，请重新确认。"))
                        }
                        synchronize(expected, manual = true)
                        throw ApiFailure(412, failure.code, "电影票或收藏已变化，请重新确认。")
                    }
                    refresh(expected)
                }
                throw failure
            }
            guard(expected)
            if (!request.processing) publish(expected) {
                // Do not let a poll begun before the delete resurrect stale membership.
                catalogRead = null
                it.copy(catalog = null, catalogError = "")
            }
            synchronize(expected, receipt, manual = !request.processing)
            synchronized(lock) { guard(expected); pending.remove(request.key) }
            publish { it.copy(message = "", feedback = LibraryFeedback(
                if (request.processing) "处理任务已登记" else "已删除 ${request.ids.size} 张电影票"
            )) }
        }

    override fun deleteTickets(owner: String, tickets: List<Ticket>, expectedCollectionVersion: String?) =
        ticketAction(owner, TicketCommand.delete(tickets, expectedCollectionVersion))
    override fun retryProcessing(owner: String, ticketId: String) = ticketAction(owner, TicketCommand.process(ticketId))
    override fun clearCache(owner: String) = runOwned(owner, "正在清除本机缓存") { expected ->
        mediaJobs.forEach(MediaJob::close); cache?.clear(); guard(expected)
        publish { it.copy(message = "", feedback = LibraryFeedback("本机缓存已清理，云端记录仍保留。")) }
    }
    override fun setPeerEnabled(enabled: Boolean) {
        synchronized(lock) {
            peerWanted = enabled
            publish { it.copy(peer = it.peer.copy(enabled = enabled, registered = if (enabled) it.peer.registered else false)) }
            if (!enabled) { peer?.close(); peer = null }
        }
        if (enabled) {
            run { expected ->
                synchronized(lock) {
                    guard(expected)
                    val port = events; val local = cache; val userId = accountId
                    if (peerWanted && foreground && peer == null && port != null && local != null && userId != null) {
                        peer = createPeer(userId, port, local, expected)
                    }
                }
            }
        }
    }
    private fun createPeer(userId: String, port: SyncEvents, local: FileCache, expected: Long): NativePeer {
        val owner = java.util.concurrent.atomic.AtomicReference<NativePeer>()
        return NativePeer(context, userId, port, local) { view ->
            publish(expected, predicate = { owner.get() != null && peer === owner.get() && peerWanted }) { it.copy(peer = view) }
        }.also { owner.set(it) }
    }

    private inner class MediaJob(val expected: Long, val listener: (MediaLoad) -> Unit) : Closeable {
        val cancelled = AtomicBoolean()
        fun check() { guard(expected); if (cancelled.get() || !foreground) throw CancellationException() }
        fun emit(value: MediaLoad) { main.post { if (!cancelled.get() && current(expected) && foreground) listener(value) } }
        override fun close() { cancelled.set(true); mediaJobs.remove(this) }
    }
    override fun loadMedia(media: MediaRef, listener: (MediaLoad) -> Unit): Closeable {
        val job = MediaJob(api.epoch(), listener)
        mediaJobs.add(job)
        val local = cache
        if (local == null || !foreground) { job.emit(MediaLoad(status = "error", error = "图片引用已不可用。")); return job }
        val token = local.token()
        job.emit(MediaLoad(status = "loading"))
        mediaWorkers.execute {
            try {
                job.check()
                if (!local.live(media)) throw ApiFailure(message = "图片引用已不可用。")
                local.file(media)?.let { cached -> job.check(); job.emit(MediaLoad(cached, "cached", "cache")); return@execute }
                val accelerated = try {
                    peer?.fetch(media) { job.cancelled.get() || !current(job.expected) || !foreground || !local.live(media) }
                } catch (_: CancellationException) {
                    job.check()
                    if (!local.live(media)) throw CancellationException()
                    null // Disabling only P2P preserves this foreground media request and its cloud fallback.
                }
                job.check()
                val (bytes, source) = accelerated?.let { it.bytes to "peer" } ?: api.withScope(job.expected) { api.download(media) }
                job.check(); ImageFiles.validate(bytes, media)
                if (local.commit(media, bytes, token)) {
                    job.check(); val file = local.file(media) ?: throw ApiFailure(message = "本机图片已被回收，请重试。")
                    job.emit(MediaLoad(file, "cached", source))
                } else {
                    job.check()
                    job.emit(MediaLoad(status = "temporary", source = source, error = "未写入本机缓存，可临时查看。", bytes = bytes))
                }
            } catch (_: CancellationException) { job.close() }
            catch (failure: Exception) {
                if (current(job.expected) && !job.cancelled.get()) job.emit(MediaLoad(status = "error", error = failure.message?.take(300) ?: "图片读取失败。"))
            }
        }
        return job
    }
    override fun close() {
        photoImporter.close()
        main.removeCallbacks(accountRefresh)
        synchronized(lock) {
            if (closed) return
            closed = true; foreground = false; api.cancelRequests(); stopAccount(); api.close()
            worker.shutdownNow(); accountReadWorker.shutdownNow(); mediaWorkers.shutdownNow(); listeners.clear()
        }
    }
}
