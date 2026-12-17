package io.github.youxiangyu.keepsite

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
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
                capabilities = Capabilities(true, true, null), coverPreference = "poster"))
            "loadMedia" -> {
                loads++
                val ref = args!![0] as MediaRef
                val notify = args[1] as (MediaLoad) -> Unit
                val result = Runnable { notify(MediaLoad(status = "cached", source = "cache", bytes = images.getValue(ref.sha256))) }
                main.post(result)
                Closeable { main.removeCallbacks(result) }
            }
            "setCoverPreference" -> update(state.copy(coverPreference = args!![0] as String))
            "editDraft" -> {
                val ticket = state.tickets.single { it.id == args!![0] }
                update(state.copy(draft = DraftView(ticket.id, ticket.fields, false, "", "edit-op", "upload",
                    note = ticket.note, initialNote = ticket.note)))
            }
            "setDraftNote" -> {
                if (!deferNote) update(state.copy(draft = state.draft!!.copy(note = args!![0] as String)))
            }
            "newDraft" -> update(state.copy(draft = DraftView(null, TicketFields(), false, "", "new-op", "upload")))
            "resolveNoteConflict" -> {
                val latest = args!![0] as String
                val draft = state.draft!!
                update(state.copy(draft = draft.copy(initialNote = latest, note = if (args[1] as Boolean) draft.note else latest,
                    needsNoteReview = false)))
            }
            "discardDraft" -> update(state.copy(draft = null))
            "saveDraft" -> {
                val draft = state.draft!!
                update(state.copy(draft = null, tickets = state.tickets.map {
                    if (it.id == draft.ticketId) it.copy(note = draft.note, version = it.version + 1) else it
                }))
            }
            "deleteTickets" -> {
                val targets = args!![0] as List<Ticket>
                for (ticket in targets) assertEquals(ticket.version, state.tickets.single { it.id == ticket.id }.version)
                val ids = targets.map(Ticket::id).toSet()
                update(state.copy(tickets = state.tickets.filterNot { it.id in ids }))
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
    private fun grid(activity: MainActivity) =
        activity.findViewById<android.widget.FrameLayout>(R.id.content)
            .let { it.getChildAt(it.childCount - 1) as android.widget.FrameLayout }.getChildAt(0) as RecyclerView
    private fun guest() {
        onView(withText("以游客身份体验")).perform(scrollTo(), click())
        onView(withText("跳过教学")).check(matches(isDisplayed()))
    }

    @Test fun viewportRemainsNavigable() = withJournal { scenario ->
        guest()
        fun verifyViewport(step: String) {
            scenario.onActivity { activity ->
                val collection = grid(activity)
                val root = activity.findViewById<View>(R.id.root)
                val layout = collection.layoutManager as StaggeredGridLayoutManager
                val header = checkNotNull(layout.findViewByPosition(0))
                val usable = collection.height - header.bottom
                val fraction = usable.toFloat() / root.height
                android.util.Log.i("JournalArea", "$step $usable/${root.height} = $fraction")
                assertTrue("Grid must fill the content panel", collection.height >= activity.findViewById<View>(R.id.content).height * 0.95)
                val config = activity.resources.configuration
                if (config.screenHeightDp >= 700 && config.fontScale <= 1.1f && config.screenWidthDp >= 350) {
                    val minimum = if (step == "everyday") 0.72f else 0.48f
                    assertTrue("Too little room for tickets in $step: $fraction", fraction >= minimum)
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
        onView(withContentDescription("备注")).perform(replaceText("本地的最后一个字"), closeSoftKeyboard())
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

    @Test fun tutorialLeavesWithGridAndSearchDoesNotHideReplay() = withJournal(50) { scene ->
        guest()
        scene.onActivity { activity -> grid(activity).scrollBy(0, grid(activity).height) }
        instrumentation.waitForIdleSync()
        scene.onActivity { activity ->
            val list = grid(activity)
            val layout = list.layoutManager as StaggeredGridLayoutManager
            assertNull("Onboarding must scroll away", layout.findViewByPosition(0))
            assertTrue(list.canScrollVertically(-1))
        }
        render("reading")
        icon("票夹")
        tap("跳过教学")
        render("wall")
        options()
        render("tools")
        tap("有备注")
        onView(withText("选择")).check(matches(org.hamcrest.Matchers.not(isEnabled())))
        tap("全部电影票")
        onView(withText("选择")).check(matches(isEnabled()))
        tap("完成")
        icon("搜索电影票")
        onView(withHint("搜索电影票")).perform(replaceText("第 42 场"), closeSoftKeyboard())
        onView(withText("找到 1 张 · 共 50 张")).check(matches(isDisplayed()))
        onView(withText("影剧院".repeat(14))).check { view, _ ->
            assertEquals(1, (view as android.widget.TextView).lineCount)
        }
        render("search")
        icon("打开第 42 场详情")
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
            update(state.copy(session = visitor.copy(userId = "other-" + visitor.userId), draft = null, tickets = emptyList()))
        }
        onView(withText("本机尚未落盘")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        onView(withText("电影")).check(matches(isDisplayed()))
        onView(withText("跳过教学")).check(matches(isDisplayed()))
    }

    @Test fun regularWalletShowsContentAndPreservesReadingPositionAfterDetail() = withJournal(150) { scene ->
        guest()
        scene.onActivity {
            update(state.copy(session = visitor.copy(userId = "member-" + visitor.userId,
                guestExpiresAt = null, name = "影迷", email = "viewer@example.test")))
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
            list.scrollBy(0, list.height)
        }
        instrumentation.waitForIdleSync()
        scene.onActivity { activity ->
            before = anchor(activity)
            val list = grid(activity)
            checkNotNull(list.layoutManager!!.findViewByPosition(before.first + 3)).performClick()
        }
        onView(withText("电影票信息")).check(matches(isDisplayed()))
        pressBack()
        scene.onActivity { assertEquals(before, anchor(it)) }
        val wall = onView(isAssignableFrom(RecyclerView::class.java))
        wall.perform(swipeUp())
        onView(withId(R.id.navigation)).check(matches(org.hamcrest.Matchers.not(isDisplayed())))
        scene.onActivity { activity ->
            val screen = activity.findViewById<View>(R.id.root).height
            val area = grid(activity).height
            android.util.Log.i("JournalArea", "immersive $area/$screen")
            assertTrue(area > screen * 0.9)
        }
        render("immersive")
        wall.perform(swipeDown())
        onView(withId(R.id.navigation)).check(matches(isDisplayed()))
        scene.onActivity { activity ->
            val list = grid(activity)
            list.scrollBy(0, Int.MAX_VALUE / 2)
            list.scrollBy(0, -list.height / 4)
        }
        wall.perform(swipeUp())
        onView(withId(R.id.navigation)).check(matches(isDisplayed()))
        scene.onActivity { activity ->
            val list = grid(activity)
            assertFalse(list.canScrollVertically(1))
            assertTrue(checkNotNull(list.layoutManager!!.findViewByPosition(150)).bottom <= list.height)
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
            update(state.copy(session = visitor))
            assertEquals(JournalLayout.COMPACT, model.journal.layout)
        }
    }

    @Test fun selectionEndsOnNewDraftAndReviewRestoresItsSource() = withJournal { scene ->
        guest(); tap("跳过教学")
        options(); tap("选择"); icon("选择海边来信")
        onView(withId(R.id.navigation)).check(matches(org.hamcrest.Matchers.not(isDisplayed())))
        pressBack()
        icon("录入电影票")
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
        onView(withText("按月回看")).check(matches(isDisplayed()))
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
        onView(withContentDescription("备注")).perform(replaceText("散场时，窗外也在下雨。"), closeSoftKeyboard())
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
        onView(withText("按月回看")).check(matches(isDisplayed()))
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
