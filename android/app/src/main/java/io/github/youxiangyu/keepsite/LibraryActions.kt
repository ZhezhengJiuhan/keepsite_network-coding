package io.github.youxiangyu.keepsite

import android.app.Activity
import android.app.Dialog
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import io.github.youxiangyu.keepsite.core.AppState
import io.github.youxiangyu.keepsite.core.Ticket
import io.github.youxiangyu.keepsite.ui.*
import io.github.youxiangyu.keepsite.ui.Design.Radius
import io.github.youxiangyu.keepsite.ui.Design.Size
import io.github.youxiangyu.keepsite.ui.Design.Space
import io.github.youxiangyu.keepsite.ui.Design.Type

/** The title and the lesson belong to the collection. Selection replaces the bottom navigation. */
internal class LibraryActions(
    private val context: Activity,
    private val model: UiViewModel,
    private val month: String?,
    private val update: () -> Unit,
    private val show: (Dialog) -> Unit,
    private val review: () -> Unit,
    private val toggleTheme: () -> Unit,
    private val backgroundPicker: () -> Unit,
    private val refresh: () -> Unit,
    private val begin: () -> Unit,
) {
    private val journal = model.journal
    private val selection = model.selection
    private val wide = context.resources.configuration.run { screenWidthDp >= 600 && fontScale <= 1.2f }
    private val heading = context.row()
    private val searchRow = context.row()
    private val results = context.row()
    private val count = context.label("", Type.Label, R.color.mv_muted)
    private val resultCount = context.label("", Type.Caption, R.color.mv_muted)
    private val selected = context.label("", Type.Label, R.color.mv_accent)
    private val guide = context.column().apply {
        background = context.rounded(R.color.mv_soft, Radius.CONTROL)
        setPadding(context.dp(Space.M), context.dp(Space.S), context.dp(Space.M), 0)
    }
    private var lessonState: List<Any?>? = null
    private var guideReady = false
    private var keyboard = false
    private var hasResults = false
    private var selectAction: android.widget.Button? = null
    private val search = context.input("搜索电影票").apply {
        contentDescription = "搜索片名、影院或拼音"
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        setText(model.libraryQuery)
        setSelection(text.length)
    }
    private val clearFilter = compact("").apply {
        setIconResource(R.drawable.ic_close)
        setOnClickListener { model.filter = JournalFilter.ALL; selection.cancel(); update() }
    }
    private val options = context.iconAction(R.drawable.ic_sliders, "票夹选项", ::showOptions)

    val shuffle = context.iconAction(R.drawable.ic_shuffle, "随机回看") {}
    val searchShuffle = context.iconAction(R.drawable.ic_shuffle, "从搜索结果随机回看") { shuffle.performClick() }
    val reviewDay = compact("选择日期")
    val guest = compact("").apply {
        isVisible = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
    }
    val cancel = compact("取消")
    val all = compact("全选")
    val delete = compact("删除").apply { setTextColor(context.getColor(R.color.mv_error)) }
    val tray = context.row().apply {
        minimumHeight = context.dp(Size.NAV_ITEM)
        addView(cancel)
        flex(selected)
        addView(all)
        addView(delete)
    }

    private fun compact(title: String) = context.action(title, ButtonKind.Text) {}.apply {
        style(Type.Label)
        iconPadding = context.dp(Space.XS)
        setPadding(context.dp(Space.S), 0, context.dp(Space.S), 0)
    }
    private fun LinearLayout.flex(view: View) = addView(view, LinearLayout.LayoutParams(0, -2, 1f))
    private fun LinearLayout.tool(view: View) = addView(view, LinearLayout.LayoutParams(context.dp(Size.TOUCH), context.dp(Size.TOUCH)))

    fun attach(parent: LinearLayout) = with(context) {
        if (month == null) {
            heading.addView(ImageView(context).apply {
                setImageResource(R.mipmap.ic_launcher)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(Size.BRAND_ICON), dp(Size.BRAND_ICON)).apply { marginEnd = dp(Space.S) })
            heading.addView(label("电影", Type.Title, heading = true))
            count.setPadding(dp(Space.S), 0, 0, 0)
            heading.flex(count)
            if (wide) heading.addView(guest)
            heading.tool(shuffle)
            heading.tool(iconAction(R.drawable.ic_search, "搜索电影票") {
                if (selection.active) selection.cancel()
                model.searching = true
                update()
                search.requestFocus()
                WindowCompat.getInsetsController(window, search).show(WindowInsetsCompat.Type.ime())
            })
            searchRow.tool(iconAction(R.drawable.ic_chevron_left, "退出搜索") { exitSearch() })
            val clear = iconAction(R.drawable.ic_close, "清除搜索") { search.text.clear(); search.requestFocus() }
            val searchBox = FrameLayout(context)
            search.apply {
                background = pill(R.color.mv_panel, R.color.mv_line)
                setPadding(dp(Space.L), 0, dp(Size.TOUCH), 0)
                minimumHeight = dp(Size.SEARCH)
                doAfterTextChanged {
                    selection.cancel()
                    model.libraryQuery = it.toString()
                    clear.isVisible = !it.isNullOrEmpty()
                    update()
                }
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId != EditorInfo.IME_ACTION_SEARCH) false
                    else { hideKeyboard(); true }
                }
            }
            clear.isVisible = model.libraryQuery.isNotEmpty()
            searchBox.addView(search, FrameLayout.LayoutParams(-1, -2))
            searchBox.addView(clear, FrameLayout.LayoutParams(dp(Size.TOUCH), dp(Size.TOUCH), Gravity.END or Gravity.CENTER_VERTICAL))
            searchRow.flex(searchBox)
            results.flex(resultCount)
            results.addView(clearFilter)
            results.tool(searchShuffle)
        } else {
            heading.flex(label(Presentation.monthLabel(month), Type.Title, heading = true))
            heading.addView(count)
            heading.addView(reviewDay)
        }
        parent.add(row().apply {
            flex(heading)
            if (month == null) flex(searchRow)
            tool(options)
        })
        if (month == null) {
            parent.add(results)
            if (!wide) parent.add(guest)
            parent.add(guide, Space.XS)
        }
    }

    fun hideKeyboard() {
        search.clearFocus()
        WindowCompat.getInsetsController(context.window, context.window.decorView).hide(WindowInsetsCompat.Type.ime())
    }

    fun exitSearch() {
        hideKeyboard()
        model.searching = false
        search.text.clear()
        update()
    }

    fun updateVisibility(ime: Boolean = keyboard) {
        keyboard = ime
        val searching = month == null && model.searching
        heading.isVisible = !searching
        searchRow.isVisible = searching
        val filtering = month == null && model.filter != JournalFilter.ALL
        results.isVisible = filtering || searching
        clearFilter.isVisible = filtering
        searchShuffle.isVisible = searching
        guest.isVisible = guest.text.isNotEmpty() && !searching && !ime
        guide.isVisible = guideReady && month == null && journal.step != null && !searching && !ime
    }

    fun update(state: AppState, visible: List<Ticket>) {
        val filtering = month == null && model.filter != JournalFilter.ALL
        count.text = context.getString(R.string.journal_count, visible.size)
        resultCount.text = context.getString(R.string.journal_results, visible.size, state.tickets.size)
        if (filtering) clearFilter.text = model.filter.label
        val active = filtering || month == null && model.librarySort != 0
        options.isSelected = active
        options.background = if (active) context.pill(R.color.mv_tint) else context.ripple(true)
        hasResults = visible.isNotEmpty()
        reviewDay.text = model.day?.let { "${it.toInt()} 日 · 整月" } ?: "选择日期"
        guideReady = state.ready && state.coverPreference != null
        if (month == null) updateGuide(state)
        updateSelection(visible.size, state.busy.isNotEmpty())
    }

    fun updateSelection(size: Int, busy: Boolean) {
        selected.text = context.getString(R.string.journal_selection, selection.ids.size)
        all.text = if (size != 0 && selection.ids.size == size) "全不选" else "全选"
        delete.isEnabled = selection.ids.isNotEmpty() && !busy
        selectAction?.apply {
            isEnabled = selection.active || hasResults && !busy
            text = if (selection.active) "取消选择" else "选择"
        }
        shuffle.isEnabled = hasResults && !selection.active
        searchShuffle.isEnabled = shuffle.isEnabled
        updateVisibility()
    }

    private fun showOptions() = with(context) {
        hideKeyboard()
        val dialog = BottomSheetDialog(this)
        val body = column().apply { setPadding(dp(Space.L), dp(Space.S), dp(Space.L), dp(Space.L)) }
        fun closeAnd(run: () -> Unit) { dialog.dismiss(); run() }
        fun shortcut(icon: Int, title: String, run: () -> Unit) = compact(title).apply {
            setIconResource(icon)
            setOnClickListener { closeAnd(run) }
        }
        body.add(row().apply {
            flex(label("票夹选项", Type.Title, heading = true))
            tool(iconAction(R.drawable.ic_close, "关闭选项") { dialog.dismiss() })
        })
        body.add(row().apply {
            val select = compact(if (selection.active) "取消选择" else "选择").apply {
                isEnabled = selection.active || hasResults && model.controller.snapshot().busy.isBlank()
                setOnClickListener { closeAnd { if (selection.active) cancel.performClick() else begin() } }
            }
            selectAction = select
            dialog.setOnDismissListener { if (selectAction === select) selectAction = null }
            flex(select)
            if (month == null) flex(compact("观影回顾").apply { setOnClickListener { closeAnd(review) } })
            flex(compact("刷新票夹").apply { setOnClickListener { closeAnd(refresh) } })
        })
        fun choices(title: String, labels: List<String>, current: Int, columns: Int,
                    icons: List<Int> = emptyList(), choose: (Int) -> Unit) {
            body.add(label(title, Type.Label, R.color.mv_muted, heading = true), Space.M)
            val buttons = labels.map { text -> compact(text) }
            fun select(index: Int) {
                buttons.forEachIndexed { i, button ->
                    button.isSelected = i == index
                    button.backgroundTintList = android.content.res.ColorStateList.valueOf(
                        getColor(if (i == index) R.color.mv_tint else R.color.mv_soft))
                    button.setTextColor(getColor(if (i == index) R.color.mv_accent else R.color.mv_ink))
                    button.setIconResource(if (i == index) R.drawable.ic_check else icons.getOrNull(i) ?: 0)
                    button.iconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START
                    button.iconSize = dp(Size.INDICATOR)
                }
            }
            select(current)
            buttons.forEachIndexed { i, button ->
                button.setOnClickListener { select(i); choose(i) }
            }
            val narrow = resources.configuration.run { screenWidthDp < 350 || fontScale > 1.2f }
            buttons.chunked(if (narrow) 1 else columns).forEach { group ->
                body.add(row().apply {
                    group.forEachIndexed { i, button ->
                        addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(Space.XS) })
                    }
                }, Space.XS)
            }
        }
        choices("布局", JournalLayout.entries.map { it.label }, journal.layout.ordinal, 3,
            listOf(R.drawable.ic_grid, R.drawable.ic_image, R.drawable.ic_list)) {
            journal.changeLayout(JournalLayout.entries[it])
            update()
        }
        body.add(label("紧凑视图裁切缩略图，大图保留完整比例。", Type.Caption, R.color.mv_muted), Space.XS)
        if (month == null) {
            choices("排序", listOf("最近添加", "最早添加", "最近观影"), model.librarySort, 3) {
                model.librarySort = it
                selection.cancel()
                update()
            }
            choices("筛选", JournalFilter.entries.map { it.label }, model.filter.ordinal, 2) {
                model.filter = JournalFilter.entries[it]
                selection.cancel()
                update()
            }
        }
        body.add(row().apply {
            if (month == null) flex(shortcut(R.drawable.ic_image, "票夹背景", backgroundPicker))
            flex(shortcut(if (journal.night) R.drawable.ic_sun else R.drawable.ic_moon,
                if (journal.night) "切换到日场" else "切换到夜场", toggleTheme))
            addView(compact("完成").apply { setOnClickListener { dialog.dismiss() } })
        }, Space.M)
        dialog.setContentView(NestedScrollView(this).apply { addView(body) })
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        show(dialog)
    }

    private fun updateGuide(state: AppState) {
        val current = listOf(journal.step, state.coverPreference, state.coverPreferenceError, state.session?.guestExpiresAt)
        if (lessonState == current) return
        lessonState = current
        guide.removeAllViews()
        val step = journal.step ?: return
        with(context) {
            val lessons = listOf(
                (if (state.session?.guestExpiresAt != null) "新游客自带 6 张示例票。" else "") + "点底部 ＋，选原票照片保存。",
                "保留原票，之后可在「账户与设备」更改。",
                "搜片名、影院或拼音。点开票根就能写备注。",
                "长按一张，再长按另一张可连选。删除前会请你确认。"
            )
            val titles = listOf("录入电影票", "选择封面", "找回一场电影", "整理电影票")
            val lesson = column()
            lesson.add(label("新手教学 · ${step + 1} / 4　${titles[step]}", Type.Label, R.color.mv_accent, heading = true))
            lesson.add(label(lessons[step], Type.Label, R.color.mv_muted), Space.XS)
            if (step == 1) {
                lesson.add(row().apply {
                    listOf("poster" to "电影海报", "original" to "原票照片").forEach { (key, title) ->
                        flex(compact(title).apply {
                            isSelected = key == state.coverPreference
                            if (isSelected) setIconResource(R.drawable.ic_check)
                            setOnClickListener {
                                if (key != model.controller.snapshot().coverPreference) model.controller.setCoverPreference(key)
                            }
                        })
                    }
                }, Space.XS)
            }
            val actions = row().apply {
                addView(compact("跳过教学").apply { setOnClickListener { journal.finishGuide(); update() } })
                if (!wide) flex(View(context))
                if (step > 0) addView(compact("上一步").apply { setOnClickListener { journal.step = step - 1; update() } })
                addView(compact(if (step == lessons.lastIndex) "完成教学" else "下一步 →").apply {
                    setOnClickListener {
                        if (step == lessons.lastIndex) journal.finishGuide() else journal.step = step + 1
                        update()
                    }
                })
            }
            if (wide) {
                guide.add(row().apply { flex(lesson); addView(actions) }, Space.XS)
                guide.setPadding(dp(Space.M), dp(Space.XS), dp(Space.M), dp(Space.S))
            } else {
                guide.add(lesson)
                guide.add(actions)
            }
        }
    }
}
