package io.github.youxiangyu.keepsite

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.CoordinatesProvider
import androidx.test.espresso.action.GeneralSwipeAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Swipe
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.youxiangyu.keepsite.core.*
import java.io.Closeable
import java.io.File
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

// Start on a ticket rather than the floating add button or collapsed timeline.
internal fun browseWall(up: Boolean) = GeneralSwipeAction(
    Swipe.FAST, point(if (up) .70f else .25f), point(if (up) .25f else .70f), Press.FINGER
)
private fun point(y: Float) = CoordinatesProvider { view ->
    val at = IntArray(2)
    view.getLocationOnScreen(at)
    floatArrayOf(at[0] + view.width * .5f, at[1] + view.height * y)
}

internal fun closeIme(scene: ActivityScenario<MainActivity>) = awaitIme(scene, false)

/** Visibility alone flips before the window releases its IME back callback. */
internal fun awaitIme(scene: ActivityScenario<MainActivity>, visible: Boolean, requestHide: Boolean = !visible) {
    val ime = WindowInsetsCompat.Type.ime()
    var animating = false
    var stable = 0
    var previous = -1
    val callback = object : WindowInsetsAnimationCompat.Callback(WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
        override fun onPrepare(animation: WindowInsetsAnimationCompat) {
            if (animation.typeMask and ime != 0) animating = true
        }
        override fun onProgress(insets: WindowInsetsCompat, runningAnimations: MutableList<WindowInsetsAnimationCompat>): WindowInsetsCompat {
            animating = runningAnimations.any { it.typeMask and ime != 0 }
            return insets
        }
        override fun onEnd(animation: WindowInsetsAnimationCompat) {
            if (animation.typeMask and ime != 0) animating = false
        }
    }
    scene.onActivity { activity ->
        ViewCompat.setWindowInsetsAnimationCallback(activity.findViewById(R.id.content), callback)
        if (requestHide && ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(ime) == true) {
            WindowCompat.getInsetsController(activity.window, activity.window.decorView).hide(ime)
        }
    }
    try {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (stable < 4 && SystemClock.elapsedRealtime() < deadline) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scene.onActivity { activity ->
                val decor = activity.window.decorView
                val insets = ViewCompat.getRootWindowInsets(decor)
                val bottom = insets?.getInsets(ime)?.bottom ?: -1
                val settled = !animating && activity.hasWindowFocus() && !decor.isLayoutRequested &&
                    insets?.isVisible(ime) == visible && (if (visible) bottom > 0 else bottom == 0)
                stable = if (settled && bottom == previous) stable + 1 else 0
                previous = bottom
            }
            if (stable < 4) SystemClock.sleep(40)
        }
        assertTrue("IME animation must settle with visible=$visible, last inset=$previous", stable >= 4)
    } finally {
        scene.onActivity { ViewCompat.setWindowInsetsAnimationCallback(it.findViewById(R.id.content), null) }
    }
}

/** Exercise the shipped native views with an in-memory controller, never an alternate server. */
@RunWith(AndroidJUnit4::class)
class JournalFlowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val main = Handler(Looper.getMainLooper())
    private val images = mutableMapOf<String, ByteArray>()
    private val visitor = Session(userId = "journal-test-" + System.nanoTime(), name = "游客",
        configured = true, emailEnabled = true, googleEnabled = true, guestExpiresAt = System.currentTimeMillis() + 604800000L)
    private val signedOut = AppState(session = Session(configured = true, emailEnabled = true, googleEnabled = true))
    @Volatile private var state = signedOut
    private var deferNote = false
    private var failNextCoverSave = false
    private val deletionScopes = mutableListOf<String?>()
    private var publish: ((AppState) -> Unit)? = null
    @Volatile private var loads = 0

    private fun examples(): List<Ticket> {
        val titles = listOf("海边来信", "雨夜列车", "一张旧票", "春日放映", "散场之后", "光影之间")
        val cinemas = listOf("海岸影城", "百老汇电影中心", "光明电影院", "露天电影公园", "中央影城", "时光电影院")
        val dates = listOf("10-12", "10-05", "10-01", "09-28", "09-20", "09-15")
        return titles.mapIndexed { i, title ->
            val bytes = instrumentation.context.assets.open("${i + 1}.png").use { it.readBytes() }
            val sha = sha256(bytes)
            images[sha] = bytes
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val ref = MediaRef(sha, sha, bytes.size.toLong(), "image/png", bounds.outWidth, bounds.outHeight, "saved")
            val fields = TicketFields(title, cinemas[i], "${i + 1} 号厅", "${7 + i} 排 8 座", "2026-${dates[i]}T19:30")
            Ticket("example-$i", fields, FIELD_NAMES.associateWith { "migration" }, 10L - i, 10L, 1, 1,
                ref, null, "not_started", null, "op-$i")
        }
    }
    private fun update(next: AppState) { state = next; publish?.invoke(state) }
    @Suppress("UNCHECKED_CAST")
    private fun fake(tickets: List<Ticket>) = Proxy.newProxyInstance(
        AppController::class.java.classLoader, arrayOf(AppController::class.java)
    ) { _, fn, args ->
        when (fn.name) {
            "snapshot" -> state
            "subscribe" -> { publish = args!![0] as (AppState) -> Unit; Closeable { publish = null } }
            "startGuest" -> update(AppState(session = visitor, ready = true, connected = true, tickets = tickets,
                capabilities = Capabilities(true, true, null, collections = true), coverPreference = "poster",
                catalog = TicketCatalog(requireNotNull(visitor.userId))))
            "saveCatalog" -> {
                val value = args!![0] as TicketCatalog
                assertEquals(state.session?.userId, value.userId)
                assertEquals(state.catalog?.version, value.version)
                update(state.copy(catalog = value.copy(version = java.util.UUID.randomUUID().toString())))
            }
            "refreshCatalog" -> Unit
            "loadMedia" -> {
                loads++
                val ref = args!![0] as MediaRef
                val notify = args[1] as (MediaLoad) -> Unit
                val result = Runnable { notify(MediaLoad(status = "cached", source = "cache", bytes = images.getValue(ref.sha256))) }
                main.post(result)
                Closeable { main.removeCallbacks(result) }
            }
            "setCoverPreference" -> {
                if (failNextCoverSave) {
                    failNextCoverSave = false
                    update(state.copy(busy = "正在保存封面设置"))
                    main.post { update(state.copy(busy = "", error = "网络请求超时")) }
                } else update(state.copy(coverPreference = args!![0] as String, busy = "", error = ""))
            }
            "editDraft" -> {
                val ticket = state.tickets.single { it.id == args!![0] }
                update(state.copy(draft = DraftView(ticket.id, ticket.fields, false, "", "edit-op", "upload",
                    note = ticket.note, initialNote = ticket.note)))
            }
            "setDraftNote" -> {
                assertEquals(state.session?.userId, args!![1])
                assertEquals(state.draft!!.operationId, args[2])
                if (!deferNote) update(state.copy(draft = state.draft!!.copy(note = args[0] as String)))
            }
            "setDraftFields" -> {
                assertEquals(state.session?.userId, args!![1])
                assertEquals(state.draft!!.operationId, args[2])
                update(state.copy(draft = state.draft!!.copy(fields = args[0] as TicketFields)))
            }
            "newDraft" -> update(state.copy(draft = DraftView(null, TicketFields(), false, "", "new-op", "upload")))
            "resolveNoteConflict" -> {
                val latest = args!![0] as String
                val draft = state.draft!!
                assertEquals(state.session?.userId, args[2])
                assertEquals(draft.operationId, args[3])
                update(state.copy(draft = draft.copy(initialNote = latest, note = if (args[1] as Boolean) draft.note else latest,
                    needsNoteReview = false)))
            }
            "discardDraft" -> {
                assertEquals(state.session?.userId, args!![0])
                assertEquals(state.draft!!.operationId, args[1])
                update(state.copy(draft = null))
            }
            "saveDraft" -> {
                val draft = state.draft!!
                assertEquals(state.session?.userId, args!![0])
                assertEquals(draft.operationId, args[1])
                update(state.copy(draft = null, tickets = state.tickets.map {
                    if (it.id == draft.ticketId) it.copy(note = draft.note, version = it.version + 1) else it
                }))
            }
            "deleteTickets" -> {
                assertEquals(state.session?.userId, args!![0])
                val targets = args[1] as List<Ticket>
                val scope = args[2] as String?
                if (scope != null) assertEquals(state.catalog?.version, scope)
                deletionScopes.add(scope)
                for (ticket in targets) assertEquals(ticket.version, state.tickets.single { it.id == ticket.id }.version)
                val ids = targets.map(Ticket::id).toSet()
                val catalog = state.catalog
                update(state.copy(tickets = state.tickets.filterNot { it.id in ids }, catalog = catalog?.copy(
                    version = "deleted-${deletionScopes.size}",
                    starred = catalog.starred - ids,
                    albums = catalog.albums.map { it.copy(ticketIds = it.ticketIds - ids) })))
            }
            "setForeground", "close", "clearNotice" -> Unit
            else -> error("Unexpected journal action ${fn.name}")
        }
    } as AppController

    private fun render(name: String) {
        instrumentation.waitForIdleSync()
        if (InstrumentationRegistry.getArguments().getString("capture") != "1") return
        SystemClock.sleep(430)
        instrumentation.waitForIdleSync()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val dir = File(instrumentation.targetContext.filesDir, "afterglow-qa").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private fun withJournal(number: Int = 6, block: (ActivityScenario<MainActivity>) -> Unit) {
        val connectivity = instrumentation.targetContext.getSystemService(android.net.ConnectivityManager::class.java)
        check(Build.FINGERPRINT.contains("emulator") || Build.MODEL.startsWith("sdk_") || Build.PRODUCT.startsWith("sdk_")) {
            "Run this suite only on an isolated emulator"
        }
        check(connectivity.activeNetwork == null) { "Keep the test emulator offline to prevent the real update checker from connecting" }
        val originals = examples()
        val controller = fake(List(number) { i ->
            val ticket = originals[i % originals.size]
            if (i < originals.size) ticket else ticket.copy(id = "example-$i", createdAt = 10L - i,
                fields = ticket.fields.copy(title = if (i == 6) "超长中英文片名 The Last Show ".repeat(4) else "第 ${i + 1} 场",
                    cinema = "影剧院".repeat(14)), processingStatus = if (i == 7) "no_match" else "ready")
        })
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val inject = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.PRE_ON_CREATE) {
                ViewModelProvider(activity, object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = UiViewModel(activity.application, controller) as T
                })[UiViewModel::class.java]
            }
        }
        instrumentation.runOnMainSync { monitor.addLifecycleCallback(inject) }
        try {
            if (Build.VERSION.SDK_INT >= 29) instrumentation.uiAutomation.adoptShellPermissionIdentity("android.permission.START_ACTIVITIES_FROM_BACKGROUND")
            val scenario = try { ActivityScenario.launch(MainActivity::class.java) }
            finally { if (Build.VERSION.SDK_INT >= 29) instrumentation.uiAutomation.dropShellPermissionIdentity() }
            scenario.use(block)
        } finally { instrumentation.runOnMainSync { monitor.removeLifecycleCallback(inject) } }
    }

    private fun tap(value: String) = onView(withText(value)).perform(click())
    private fun icon(value: String) = onView(withContentDescription(value)).perform(click())
    private fun options() = icon("票夹选项")

    private fun enterNote(scene: ActivityScenario<MainActivity>, value: String) {
        val note = onView(withContentDescription("备注"))
        note.perform(click())
        awaitIme(scene, true)
        note.perform(replaceText(value))
        note.check(matches(withText(value)))
        closeIme(scene)
    }
    private fun grid(activity: MainActivity) =
        activity.findViewById<android.widget.FrameLayout>(R.id.content)
            .let { it.getChildAt(it.childCount - 1) as android.widget.FrameLayout }.getChildAt(0) as RecyclerView

    /** Conservative geometric estimate. Count the pill's full bounding box, including its corners. */
    private fun unobstructed(activity: MainActivity, name: String): Float {
        val list = grid(activity)
        val root = activity.findViewById<View>(R.id.root)
        val usable = Rect()
        assertTrue(list.getGlobalVisibleRect(usable))
        val header = list.layoutManager!!.findViewByPosition(0)
        val rect = Rect()
        if (header?.getGlobalVisibleRect(rect) == true) usable.top = maxOf(usable.top, rect.bottom)
        val surface = list.parent as android.widget.FrameLayout
        val overlays = (1 until surface.childCount).map { surface.getChildAt(it) } + activity.findViewById<View>(R.id.navigation)
        val covered = overlays.sumOf { view ->
            if (view.isShown && view.getGlobalVisibleRect(rect) && rect.intersect(usable)) rect.width() * rect.height() else 0
        }
        val area = usable.width() * usable.height() - covered
        val screen = root.width * root.height
        val fraction = area.toFloat() / screen
        android.util.Log.i("JournalArea", "$name net=$area/$screen covered=$covered fraction=$fraction")
        return fraction
    }

    private fun checkAllRows(scene: ActivityScenario<MainActivity>, expected: List<String>) {
        val positions = sortedMapOf<Int, String>()
        repeat(6) {
            scene.onActivity { activity ->
                val list = grid(activity)
                for (i in 0 until list.childCount) {
                    val child = list.getChildAt(i)
                    val index = list.getChildAdapterPosition(child)
                    if (index > 0) positions[index] = child.contentDescription.toString()
                }
                if (list.canScrollVertically(1)) list.scrollBy(0, list.height / 2)
            }
            instrumentation.waitForIdleSync()
        }
        assertEquals(expected.map { "打开${it}详情" }, positions.values.toList())
        scene.onActivity { (grid(it).layoutManager as StaggeredGridLayoutManager).scrollToPositionWithOffset(0, 0) }
        instrumentation.waitForIdleSync()
    }
    private fun guest() {
        onView(withText("以游客身份体验")).perform(scrollTo(), click())
        onView(withText("跳过教学")).check(matches(isDisplayed()))
    }

    @Test fun viewportRemainsNavigable() = withJournal { scenario ->
        guest()
        var firstHeight: Int? = null
        fun verifyViewport(step: String) {
            scenario.onActivity { activity ->
                val collection = grid(activity)
                val root = activity.findViewById<View>(R.id.root)
                val layout = collection.layoutManager as StaggeredGridLayoutManager
                val header = checkNotNull(layout.findViewByPosition(0))
                if (firstHeight == null) firstHeight = header.height
                assertEquals("Teaching must never resize the library header", firstHeight, header.height)
                val usable = collection.height - header.bottom
                val fraction = usable.toFloat() / root.height
                android.util.Log.i("JournalArea", "$step $usable/${root.height} = $fraction")
                assertTrue("Grid must fill the content panel", collection.height >= activity.findViewById<View>(R.id.content).height * 0.95)
                val config = activity.resources.configuration
                if (config.screenHeightDp >= 700 && config.fontScale <= 1.1f && config.screenWidthDp >= 350) {
                    val minimum = if (step == "everyday") 0.72f else 0.48f
                    assertTrue("Too little room for tickets in $step: $fraction", fraction >= minimum)
                    if (step == "everyday") assertTrue(unobstructed(activity, "guest") > .63f)
                } else if (config.screenWidthDp >= 600 && config.screenHeightDp in 340..499 && config.fontScale <= 1.2f) {
                    assertTrue("Landscape must show tickets during every lesson", fraction > 0.20f)
                } else {
                    assertTrue("A short screen must still allow scrolling into the grid", usable > 0 || collection.canScrollVertically(1))
                }
            }
        }
        verifyViewport("welcome")
        render("compact-guide")
        tap("下一步 →")
        verifyViewport("covers")
        render("compact-covers")
        tap("下一步 →")
        verifyViewport("find")
        tap("下一步 →")
        verifyViewport("select")
        tap("跳过教学")
        onView(withText("跳过教学")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        verifyViewport("everyday")
        render("compact")
        options()
        onView(withText("选择")).check(matches(isDisplayed()))
        pressBack()
        icon("搜索电影票")
        onView(withHint("搜索电影票")).check(matches(isDisplayed()))
    }

    @Test fun aDelayedNoteSurvivesRecreationAndRemoteEditsRequireConfirmation() = withJournal { scene ->
        guest(); tap("跳过教学")
        icon("打开海边来信详情")
        tap("添加备注")
        deferNote = true
        enterNote(scene, "本地的最后一个字")
        scene.recreate()
        onView(withContentDescription("备注")).check(matches(withText("本地的最后一个字")))
        onView(withText("保存备注")).check(matches(org.hamcrest.Matchers.not(isEnabled())))
        scene.onActivity {
            deferNote = false
            update(state.copy(draft = state.draft!!.copy(note = "本地的最后一个字"),
                tickets = state.tickets.map { ticket ->
                    if (ticket.id == "example-0") ticket.copy(note = "另一端已保存") else ticket
                }))
        }
        onView(withText("保存备注")).check(matches(org.hamcrest.Matchers.not(isEnabled())))
        tap("保留我的草稿")
        assertEquals("另一端已保存", state.draft?.initialNote)
        // A saved draft can still need review when the server has since restored the original value.
        scene.onActivity { update(state.copy(draft = state.draft!!.copy(needsNoteReview = true))) }
        scene.recreate()
        onView(withText("保存备注")).check(matches(org.hamcrest.Matchers.not(isEnabled())))
        tap("保留我的草稿")
        assertFalse(state.draft!!.needsNoteReview)
        tap("保存备注")
        assertEquals("本地的最后一个字", state.tickets.first().note)
    }

    @Test fun failedCoverChoiceRemainsRecoverableInsideTheGuide() = withJournal {
        guest()
        tap("下一步 →")
        failNextCoverSave = true
        tap("原票照片")
        onView(withText("封面未保存，网络请求超时")).check(matches(isDisplayed()))
        assertEquals("poster", state.coverPreference)
        tap("重试保存")
        assertEquals("original", state.coverPreference)
        onView(withText("重试保存")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        pressBack()
        onView(withText("跳过教学")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        onView(withContentDescription("打开海边来信详情")).check(matches(isDisplayed()))
    }

    @Test fun openingSearchResultHidesKeyboardAndOneBackRestoresQuery() = withJournal { scene ->
        guest()
        tap("跳过教学")
        icon("搜索电影票")
        awaitIme(scene, true)
        onView(withHint("搜索电影票")).perform(replaceText("海边"))
        onView(withText("找到 1 张 · 共 6 张")).check(matches(isDisplayed()))
        awaitIme(scene, true)
        icon("打开海边来信详情")
        onView(withText("电影票信息")).check(matches(isDisplayed()))
        // Observe the app's own hide request, without closing the IME in this test.
        awaitIme(scene, false, requestHide = false)
        pressBack()
        onView(withHint("搜索电影票")).check(matches(withText("海边")))
    }

    @Test fun tutorialLeavesWithGridAndSearchDoesNotHideReplay() = withJournal(50) { scene ->
        guest()
        tap("跳过教学")
        scene.onActivity { activity -> grid(activity).scrollBy(0, grid(activity).height) }
        instrumentation.waitForIdleSync()
        scene.onActivity { activity ->
            val list = grid(activity)
            val layout = list.layoutManager as StaggeredGridLayoutManager
            assertNull("Expanded header must scroll away", layout.findViewByPosition(0))
            assertTrue(list.canScrollVertically(-1))
        }
        render("reading")
        onView(withContentDescription("展开搜索")).check(matches(isDisplayed()))
        icon("票夹")
        icon("切换到紧凑视图")
        render("wall")
        options()
        render("tools")
        tap("有备注")
        onView(withText("选择")).check(matches(org.hamcrest.Matchers.not(isEnabled())))
        tap("全部电影票")
        onView(withText("选择")).check(matches(isEnabled()))
        tap("完成")
        icon("搜索电影票")
        awaitIme(scene, true)
        onView(withHint("搜索电影票")).perform(replaceText("第 42 场"))
        closeIme(scene)
        onView(withText("找到 1 张 · 共 50 张")).check(matches(isDisplayed()))
        onView(withText("影剧院".repeat(14))).check { view, _ ->
            assertEquals(1, (view as android.widget.TextView).lineCount)
        }
        render("search")
        icon("打开第 42 场详情")
        onView(withText("电影票信息")).check(matches(isDisplayed()))
        scene.onActivity { activity ->
            assertEquals(false, ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()))
        }
        pressBack()
        onView(withHint("搜索电影票")).check(matches(withText("第 42 场")))
        icon("我的")
        onView(withText("新手教学")).perform(scrollTo(), click())
        onView(withText("跳过教学")).check(matches(isDisplayed()))
        tap("跳过教学")
        scene.onActivity { activity ->
            val list = grid(activity)
            list.scrollBy(0, list.height * 2)
        }
        instrumentation.waitForIdleSync()
        fun anchor(activity: MainActivity): Pair<Int, Int> {
            val layout = grid(activity).layoutManager as StaggeredGridLayoutManager
            val index = layout.findFirstVisibleItemPositions(null).filter { it > 0 }.min()
            return index to layout.getDecoratedTop(checkNotNull(layout.findViewByPosition(index)))
        }
        var before = 0 to 0
        scene.onActivity { before = anchor(it) }
        assertTrue(before.first > 1)
        scene.recreate()
        scene.onActivity { assertEquals(before, anchor(it)) }
        scene.onActivity { activity ->
            val list = grid(activity)
            list.scrollBy(0, Int.MAX_VALUE / 2)
            assertFalse(list.canScrollVertically(1))
            val last = checkNotNull(list.layoutManager!!.findViewByPosition(50))
            assertTrue(last.bottom <= list.height)
        }
    }

    @Test fun memoryOnlyNoteIsVisibleAndAccountSwitchDropsIt() = withJournal { scene ->
        guest(); tap("跳过教学"); icon("打开海边来信详情"); tap("添加备注")
        scene.onActivity {
            update(state.copy(draft = state.draft!!.copy(note = "本机尚未落盘", memoryOnly = true)))
        }
        onView(withContentDescription("备注")).check(matches(withText("本机尚未落盘")))
        onView(withText(org.hamcrest.Matchers.containsString("草稿暂时只在内存中"))).check(matches(isDisplayed()))
        scene.onActivity {
            val id = "other-" + visitor.userId
            update(state.copy(session = visitor.copy(userId = id), draft = null, tickets = emptyList(), catalog = TicketCatalog(id)))
        }
        onView(withText("本机尚未落盘")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        onView(org.hamcrest.Matchers.allOf(withText("电影"), isDisplayed())).check(matches(isDisplayed()))
        onView(withText("跳过教学")).check(matches(isDisplayed()))
    }

    @Test fun regularWalletShowsContentAndPreservesReadingPositionAfterDetail() = withJournal(150) { scene ->
        guest(); tap("跳过教学")
        icon("切换到紧凑视图")
        scene.onActivity {
            val id = "member-" + visitor.userId
            update(state.copy(session = visitor.copy(userId = id,
                guestExpiresAt = null, name = "影迷", email = "viewer@example.test"), catalog = TicketCatalog(id)))
            assertEquals(JournalLayout.LARGE, ViewModelProvider(it)[UiViewModel::class.java].journal.layout)
        }
        tap("跳过教学")
        render("regular")
        fun anchor(activity: MainActivity): Pair<Int, Int> {
            val layout = grid(activity).layoutManager as StaggeredGridLayoutManager
            val first = layout.findFirstVisibleItemPositions(null).filter { it >= 0 }.min()
            return first to layout.getDecoratedTop(checkNotNull(layout.findViewByPosition(first)))
        }
        var before = 0 to 0
        scene.onActivity { activity ->
            val list = grid(activity)
            val header = checkNotNull(list.layoutManager!!.findViewByPosition(0))
            val root = activity.findViewById<View>(R.id.root)
            val visibleHeight = list.height - header.bottom
            android.util.Log.i("JournalArea", "regular $visibleHeight/${root.height} scrolling ${list.height}/${root.height}")
            assertTrue(visibleHeight > root.height * 0.77)
            assertTrue(list.height > root.height * 0.84)
            assertTrue(unobstructed(activity, "regular") > .71f)
            list.scrollBy(0, list.height)
        }
        instrumentation.waitForIdleSync()
        scene.onActivity { activity ->
            before = anchor(activity)
            val list = grid(activity)
            checkNotNull(list.layoutManager!!.findViewByPosition(before.first + 2)).performClick()
        }
        onView(withText("电影票信息")).check(matches(isDisplayed()))
        pressBack()
        scene.onActivity { assertEquals(before, anchor(it)) }
        val wall = onView(isAssignableFrom(RecyclerView::class.java))
        wall.perform(browseWall(up = true))
        onView(withId(R.id.navigation)).check(matches(org.hamcrest.Matchers.not(isDisplayed())))
        scene.onActivity { activity ->
            val screen = activity.findViewById<View>(R.id.root).height
            val area = grid(activity).height
            android.util.Log.i("JournalArea", "immersive $area/$screen")
            assertTrue(area > screen * 0.9)
            assertTrue(unobstructed(activity, "immersive") > .83f)
        }
        render("immersive")
        wall.perform(browseWall(up = false))
        onView(withId(R.id.navigation)).check(matches(isDisplayed()))
        scene.onActivity { activity ->
            val list = grid(activity)
            list.scrollBy(0, Int.MAX_VALUE / 2)
            list.scrollBy(0, -list.height / 4)
        }
        wall.perform(browseWall(up = true))
        onView(withId(R.id.navigation)).check(matches(isDisplayed()))
        scene.onActivity { activity ->
            val list = grid(activity)
            assertFalse(list.canScrollVertically(1))
            val nav = activity.findViewById<View>(R.id.navigation)
            assertTrue(checkNotNull(list.layoutManager!!.findViewByPosition(150)).bottom <= nav.top)
        }
        icon("票夹")
        options()
        tap("大图")
        tap("完成")
        render("large")
        scene.recreate()
        scene.onActivity { activity ->
            val model = ViewModelProvider(activity)[UiViewModel::class.java]
            assertEquals(JournalLayout.LARGE, model.journal.layout)
            update(state.copy(session = visitor, catalog = TicketCatalog(requireNotNull(visitor.userId))))
            assertEquals(JournalLayout.COMPACT, model.journal.layout)
        }
    }

    @Test fun selectionEndsOnNewDraftAndReviewRestoresItsSource() = withJournal { scene ->
        guest(); tap("跳过教学")
        options(); tap("选择"); icon("选择海边来信")
        onView(withId(R.id.navigation)).check(matches(org.hamcrest.Matchers.not(isDisplayed())))
        pressBack()
        icon("录入电影票")
        onView(withText("从相册选择电影票")).check(matches(isDisplayed()))
        onView(withText("相机添加电影票")).check(matches(isDisplayed()))
        onView(withText("创建收藏夹")).check(matches(isDisplayed()))
        render("add-menu")
        tap("打开录入页")
        onView(withId(R.id.navigation)).check(matches(org.hamcrest.Matchers.not(isDisplayed())))
        onView(withText("选择原票照片")).check(matches(isDisplayed()))
        onView(withContentDescription("待保存的原票照片")).check(matches(org.hamcrest.Matchers.not(isDisplayed())))
        onView(withHint("座位")).check(matches(isDisplayed()))
        render("editor")
        pressBack()
        scene.onActivity { assertFalse(ViewModelProvider(it)[UiViewModel::class.java].selection.active) }
        options()
        onView(withText("选择")).check(matches(isDisplayed()))
        pressBack()
        icon("我的"); icon("观影回顾")
        pressBack()
        onView(withText("按月回看")).perform(scrollTo()).check(matches(isDisplayed()))
    }

    @Test fun guestLibraryAndNotes() = withJournal { scene ->
        render("login")
        guest()
        assertEquals(6, state.tickets.size)
        render("guide")
        tap("下一步 →")
        tap("原票照片")
        assertEquals("original", state.coverPreference)
        tap("电影海报")
        tap("跳过教学")
        render("library")
        icon("打开海边来信详情")
        render("detail")
        tap("添加备注")
        enterNote(scene, "散场时，窗外也在下雨。")
        scene.recreate()
        onView(withContentDescription("备注")).check(matches(withText("散场时，窗外也在下雨。")))
        render("note")
        tap("保存备注")
        onView(withText("散场时，窗外也在下雨。")).check(matches(isDisplayed()))
        icon("设为票夹背景")
        pressBack()
        render("pinned")
        icon("我的")
        if (InstrumentationRegistry.getArguments().getString("capture") == "1") SystemClock.sleep(1700)
        render("mine")
        icon("观影回顾")
        render("review")
        icon("2026年10月 · 3 张")
        tap("选择日期")
        tap("12 日 · 1 场")
        onView(withText("海边来信")).check(matches(isDisplayed()))
        render("month")
        options()
        onView(withText("观影回顾")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        pressBack()
        pressBack()
        onView(withContentDescription("2026年10月 · 3 张")).check(matches(isDisplayed()))
        pressBack()
        onView(withText("按月回看")).perform(scrollTo()).check(matches(isDisplayed()))
    }

    @Test fun periodTabsScopeResultsAndAdaptToHistory() = withJournal { scene ->
        guest(); tap("跳过教学")
        fun visible(value: String) = onView(org.hamcrest.Matchers.allOf(withText(value), isDisplayed()))
        fun count(number: Int) = scene.onActivity { activity ->
            assertEquals(number + 1, grid(activity).adapter!!.itemCount)
        }
        visible("2026年9月").perform(click())
        count(3)
        for (text in listOf("2026年9月", "3 张")) {
            visible(text).check { view, error ->
                if (error != null) throw error
                val label = view as android.widget.TextView
                assertEquals("The selected tab must not truncate $text", 0, label.layout.getEllipsisCount(0))
                assertTrue("The selected tab must keep $text in frame", label.getGlobalVisibleRect(Rect()))
            }
        }
        onView(withText("海边来信")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        onView(withText("春日放映")).check(matches(isDisplayed()))
        render("september")
        icon("搜索电影票")
        awaitIme(scene, true)
        onView(withHint("搜索电影票")).perform(replaceText("海边"))
        closeIme(scene)
        count(0)
        icon("清除范围 · 2026年9月")
        count(1)
        onView(withHint("搜索电影票")).check(matches(withText("海边")))
        icon("退出搜索")
        visible("2026年9月").perform(click())
        count(3)
        visible("电影").perform(click())
        count(6)
        scene.onActivity {
            val previousYear = state.tickets.last().let { ticket ->
                ticket.copy(fields = ticket.fields.copy(showtime = ""),
                    createdAt = java.time.Instant.parse("2025-08-09T20:00:00Z").toEpochMilli())
            }
            update(state.copy(tickets = state.tickets.dropLast(1) + previousYear))
        }
        visible("2025年").perform(click())
        count(1)
        onView(withText("光影之间")).check(matches(isDisplayed()))
        render("year")
        visible("电影").perform(click())
        count(6)
        scene.onActivity {
            val base = state.tickets.first()
            update(state.copy(tickets = state.tickets + List(18) { i -> base.copy(id = "more-$i", createdAt = 1L) }))
        }
        visible("2026年10月").perform(click())
        count(21)
        visible("电影").perform(click())
        count(24)
    }

    @Test fun foldedDialFollowsTouchAndReturnsToFlatText() = withJournal(50) { scene ->
        guest(); tap("跳过教学")
        scene.onActivity { activity -> grid(activity).scrollBy(0, grid(activity).height) }
        instrumentation.waitForIdleSync()
        onView(withContentDescription("展开搜索")).check(matches(isDisplayed()))
        fun visibleViews(root: View): Sequence<View> = sequence {
            if (!root.isShown) return@sequence
            yield(root)
            if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(visibleViews(root.getChildAt(i)))
        }
        val at = IntArray(2)
        var x = 0f
        var y = 0f
        var delta = 0f
        scene.onActivity { activity ->
            val dial = visibleViews(activity.window.decorView).filterIsInstance<JournalTimeline>().single()
            dial.getLocationOnScreen(at)
            x = at[0] + dial.width * 0.79f
            y = at[1] + dial.height / 2f
            delta = activity.resources.displayMetrics.density * 63f
        }
        val down = SystemClock.uptimeMillis()
        fun touch(action: Int, fraction: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x - delta * fraction, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
        }
        touch(MotionEvent.ACTION_DOWN, 0f)
        try {
            touch(MotionEvent.ACTION_MOVE, .4f)
            touch(MotionEvent.ACTION_MOVE, 1f)
            instrumentation.waitForIdleSync()
            scene.onActivity { activity ->
                val labels = visibleViews(activity.window.decorView).filterIsInstance<android.widget.TextView>()
                assertTrue(labels.count { kotlin.math.abs(it.rotationY) > 1f } >= 2)
                assertEquals(LibraryScope.All, ViewModelProvider(activity)[UiViewModel::class.java].scope)
            }
            render("wheel")
        } finally { touch(MotionEvent.ACTION_UP, 1f) }
        val deadline = SystemClock.elapsedRealtime() + 4000
        var settled = false
        while (!settled && SystemClock.elapsedRealtime() < deadline) {
            scene.onActivity { activity ->
                settled = ViewModelProvider(activity)[UiViewModel::class.java].scope == LibraryScope.Period("2026-10") &&
                    visibleViews(activity.window.decorView).none { it.rotationY != 0f }
            }
            if (!settled) SystemClock.sleep(40)
        }
        assertTrue("The wheel must snap to October and return to flat text", settled)
        scene.onActivity { activity ->
            assertEquals(27, grid(activity).adapter!!.itemCount)
        }
        render("wheel-settled")
    }

    @Test fun featureSwipeAndWallSwipeStayIndependent() = withJournal { scene ->
        guest(); tap("跳过教学")
        fun firstTitle(title: String) = scene.onActivity { activity ->
            val first = checkNotNull(grid(activity).layoutManager!!.findViewByPosition(1))
            assertTrue((first.layoutParams as StaggeredGridLayoutManager.LayoutParams).isFullSpan)
            assertEquals("打开${title}详情", first.contentDescription)
            assertEquals(7, grid(activity).adapter!!.itemCount)
        }
        firstTitle("海边来信")
        onView(withText("最近添加")).check(matches(isDisplayed()))
        assertTrue(state.catalog!!.starred.isEmpty())
        icon("星标海边来信")
        icon("星标雨夜列车")
        assertEquals(listOf("example-1", "example-0"), state.catalog!!.starred)
        firstTitle("雨夜列车")
        render("favorites")
        checkAllRows(scene, listOf("雨夜列车", "海边来信", "一张旧票", "春日放映", "散场之后", "光影之间"))
        onView(withContentDescription("打开雨夜列车详情")).perform(swipeLeft())
        firstTitle("海边来信")
        checkAllRows(scene, listOf("海边来信", "雨夜列车", "一张旧票", "春日放映", "散场之后", "光影之间"))
        onView(withText("海边来信")).check(matches(isDisplayed()))
        onView(withContentDescription("打开雨夜列车详情")).perform(swipeLeft())
        scene.onActivity { activity ->
            assertEquals(LibraryScope.Period("2026-10"), ViewModelProvider(activity)[UiViewModel::class.java].scope)
            assertEquals(4, grid(activity).adapter!!.itemCount)
        }
        pressBack()
        firstTitle("海边来信")
        icon("站内信")
        onView(withText("最近动态")).check(matches(isDisplayed()))
        val guestReminder = withText(org.hamcrest.Matchers.startsWith("游客票夹到期时间"))
        val syncReminder = withText("同步暂未连接。已载入的电影票仍可查看。")
        onView(guestReminder).check(matches(isDisplayed()))
        onView(syncReminder).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        scene.onActivity { update(state.copy(connected = false)) }
        onView(syncReminder).check(matches(isDisplayed()))
        render("inbox")
        scene.onActivity { update(state.copy(connected = true, session = visitor.copy(guestExpiresAt = null))) }
        onView(syncReminder).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        onView(guestReminder).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        pressBack()
    }

    @Test fun albumsDoNotOwnTheTicketsOrStars() = withJournal { scene ->
        guest(); tap("跳过教学")
        icon("星标海边来信")
        icon("加入收藏夹 海边来信")
        tap("创建收藏夹")
        onView(withHint("收藏夹名称")).perform(replaceText("海边假期"), closeSoftKeyboard())
        tap("创建")
        assertEquals(listOf("example-0"), state.catalog!!.albums.single().ticketIds)
        icon("我的")
        onView(withText("海边假期　1 张")).perform(scrollTo(), click())
        scene.onActivity { assertEquals(2, grid(it).adapter!!.itemCount) }
        onView(withContentDescription("打开海边来信详情")).check(matches(isDisplayed()))
        pressBack()
        onView(withText("我的收藏夹")).perform(scrollTo(), click())
        render("albums")
        icon("删除收藏夹海边假期")
        tap("确认删除收藏夹")
        assertTrue(state.catalog!!.albums.isEmpty())
        assertEquals(listOf("example-0"), state.catalog!!.starred)
        assertEquals(6, state.tickets.size)
        pressBack()
        onView(withText("星标收藏")).perform(scrollTo(), click())
        scene.onActivity { assertEquals(2, grid(it).adapter!!.itemCount) }
        pressBack()
        onView(withText("我的收藏夹")).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
    }

    @Test fun changingMembershipInvalidatesBothDeleteAndFileEvenWhenTheTicketVersionIsUnchanged() = withJournal { scene ->
        guest(); tap("跳过教学")
        val initial = state.tickets
        // The poll has updated the snapshot but the user still sees an empty star.
        scene.onActivity {
            state = state.copy(catalog = state.catalog!!.toggleStar("example-0").copy(version = "remote-1"))
        }
        icon("星标海边来信")
        assertEquals(listOf("example-0"), state.catalog!!.starred)
        scene.onActivity { update(state) }
        icon("我的")
        onView(withText("星标收藏")).perform(scrollTo(), click())
        fun remoteStar(version: String) {
            scene.onActivity {
                update(state.copy(catalog = state.catalog!!.toggleStar("example-0").copy(version = version)))
            }
        }
        onView(withContentDescription("打开海边来信详情")).perform(longClick())
        tap("删除")
        remoteStar("remote-2")
        onView(withId(android.R.id.button1)).perform(click())
        assertEquals(initial, state.tickets)
        scene.onActivity { assertFalse(ViewModelProvider(it)[UiViewModel::class.java].selection.active) }
        remoteStar("remote-3")
        onView(withContentDescription("打开海边来信详情")).perform(longClick())
        icon("加入收藏夹")
        remoteStar("remote-4")
        onView(withText("选中的电影票已更新或移除，请关闭后重新选择。")).check(matches(isDisplayed()))
        onView(withText("创建收藏夹")).check(matches(org.hamcrest.Matchers.not(isEnabled())))
        onView(withText("重新核对收藏夹")).check(matches(org.hamcrest.Matchers.not(isDisplayed())))
        pressBack()
        assertEquals(initial, state.tickets)
        assertTrue(state.catalog!!.albums.isEmpty())
        assertTrue(state.catalog!!.starred.isEmpty())
    }

    @Test fun onlyCollectionListsSendTheCatalogVersionCapturedAtConfirmation() = withJournal { scene ->
        guest(); tap("跳过教学")
        scene.onActivity {
            update(state.copy(catalog = state.catalog!!.copy(version = "v1",
                starred = listOf("example-0", "example-1"),
                albums = listOf(TicketAlbum("folder", "旅行", listOf("example-2", "example-3"))))))
        }
        icon("我的")
        onView(withText("星标收藏")).perform(scrollTo(), click())
        onView(withContentDescription("打开海边来信详情")).perform(longClick())
        tap("删除")
        // Membership remains, but the original confirmation was against another catalog revision.
        scene.onActivity { update(state.copy(catalog = state.catalog!!.copy(version = "v2"))) }
        onView(withId(android.R.id.button1)).perform(click())
        assertTrue(deletionScopes.isEmpty())
        tap("删除")
        onView(withId(android.R.id.button1)).perform(click())
        assertEquals(listOf("v2"), deletionScopes)
        icon("打开雨夜列车详情")
        onView(withText("删除电影票")).perform(scrollTo(), click())
        onView(withId(android.R.id.button1)).perform(click())
        assertEquals(listOf("v2", null), deletionScopes)
        pressBack()
        pressBack()
        onView(withText("旅行　2 张")).perform(scrollTo(), click())
        onView(withContentDescription("打开一张旧票详情")).perform(longClick())
        tap("全选")
        tap("删除")
        onView(withId(android.R.id.button1)).perform(click())
        assertEquals(listOf("v2", null, "deleted-2"), deletionScopes)
        assertEquals(2, state.tickets.size)
    }

    @Test fun addSheetAdaptsToServerCapabilityAndClosesOnAccountChange() = withJournal { scene ->
        guest(); tap("跳过教学")
        icon("录入电影票")
        onView(withText("创建收藏夹")).check(matches(isDisplayed()))
        scene.onActivity {
            update(state.copy(catalog = null, capabilities = state.capabilities!!.copy(collections = false)))
        }
        onView(withText("创建收藏夹")).check(matches(org.hamcrest.Matchers.not(isDisplayed())))
        onView(withText("从相册选择电影票")).check(matches(isEnabled()))
        scene.onActivity {
            update(state.copy(session = visitor.copy(userId = "other-" + visitor.userId), tickets = emptyList()))
        }
        onView(withText("从相册选择电影票")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        onView(withText("跳过教学")).check(matches(isDisplayed()))
    }

    @Test fun discardDialogCannotFollowAReplacementDraftOrAnotherAccount() = withJournal { scene ->
        guest(); tap("跳过教学")
        icon("打开海边来信详情")
        tap("添加备注")
        enterNote(scene, "这段备注尚未保存")
        tap("取消")
        onView(withText("放弃")).check(matches(isDisplayed()))
        scene.onActivity {
            update(state.copy(draft = state.draft!!.copy(operationId = "replacement", note = "新草稿")))
        }
        onView(withText("放弃")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        assertEquals("replacement", state.draft!!.operationId)
        tap("取消")
        onView(withText("放弃")).check(matches(isDisplayed()))
        scene.onActivity {
            val owner = "new-" + visitor.userId
            update(state.copy(session = visitor.copy(userId = owner), catalog = TicketCatalog(owner),
                draft = state.draft!!.copy(operationId = "other-draft", note = "另一份")))
        }
        onView(withText("放弃")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        assertEquals("other-draft", state.draft!!.operationId)
    }

    @Test fun clearCacheDialogDoesNotSurviveAccountChange() = withJournal { scene ->
        guest(); tap("跳过教学")
        icon("我的")
        onView(withText("同步与设备")).perform(scrollTo(), click())
        onView(withText("清空本机图片缓存")).perform(scrollTo(), click())
        onView(withText("清空")).check(matches(isDisplayed()))
        scene.onActivity {
            val owner = "new-" + visitor.userId
            update(state.copy(session = visitor.copy(userId = owner), catalog = TicketCatalog(owner)))
        }
        onView(withText("清空")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        onView(withText("跳过教学")).check(matches(isDisplayed()))
    }

    @Test fun lateInputFromAnOldEditorCannotChangeAnotherDraftOrAccount() = withJournal { scene ->
        guest(); tap("跳过教学")
        icon("录入电影票"); tap("打开录入页")
        lateinit var title: android.widget.EditText
        lateinit var note: android.widget.EditText
        onView(withHint("片名")).check { view, _ -> title = view as android.widget.EditText }
        onView(withContentDescription("备注")).check { view, _ -> note = view as android.widget.EditText }
        scene.onActivity { activity ->
            title.setText("正常录入")
            assertEquals("正常录入", state.draft!!.fields.title)
            val original = state
            val current = original.draft!!
            // Change the controller snapshot before publishing to the old Activity's listeners.
            for (replacement in listOf(
                original.copy(draft = current.copy(operationId = "replacement")),
                original.copy(session = visitor.copy(userId = "new-owner"))
            )) {
                state = replacement
                title.setText("旧片名")
                note.setText("旧备注")
                assertEquals(replacement, state)
                assertNull(ViewModelProvider(activity)[UiViewModel::class.java].typedNote)
            }
            update(original)
        }
    }

    @Test fun selectionDoesNotReloadAndRequiresConfirmation() = withJournal {
        guest(); tap("跳过教学")
        render("before-selection")
        val before = loads
        onView(withContentDescription("打开海边来信详情")).perform(longClick())
        onView(withText("已选 1 张")).check(matches(isDisplayed()))
        onView(withContentDescription("选择雨夜列车")).perform(longClick())
        assertEquals(before, loads)
        render("selected")
        tap("删除")
        onView(withId(android.R.id.button2)).perform(click())
        assertEquals(6, state.tickets.size)
        tap("删除")
        onView(withId(android.R.id.button1)).perform(click())
        assertEquals(4, state.tickets.size)
        assertEquals(listOf<String?>(null), deletionScopes)
        options()
        tap("列表")
        tap("完成")
        render("list")
        options()
        tap("切换到夜场")
        render("night")
        options()
        tap("切换到日场")
        assertEquals(4, state.tickets.size)
    }
}
