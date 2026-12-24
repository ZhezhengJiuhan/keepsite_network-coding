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
    private val inbox: () -> Unit,
    private val shuffle: () -> Unit,
    private val toTop: () -> Unit,
) {
    private val journal = model.journal
    private val selection = model.selection
    private val heading = context.row()
    private val searchRow = context.row()
    private val results = context.row()
    private val count = context.label("", Type.Label, R.color.mv_muted)
    private val resultCount = context.label("", Type.Caption, R.color.mv_muted)
    private val selected = context.label("", Type.Label, R.color.mv_accent)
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
    private val focusSearch = Runnable {
        if (model.searching && search.isShown && search.requestFocus() && !keyboard) {
            WindowCompat.getInsetsController(context.window, search).show(WindowInsetsCompat.Type.ime())
        }
    }
    private val options = context.iconAction(R.drawable.ic_sliders, "票夹选项", ::showOptions)
    private val foldedOptions = context.iconAction(R.drawable.ic_sliders, "更多票夹选项", ::showOptions)
    private val rail = JournalTimeline(context, false, ::jump)
    private val dial = JournalTimeline(context, true, ::jump)
    private fun scopeButton() = compact("").apply {
        setIconResource(R.drawable.ic_close)
        singleLine()
        setOnClickListener {
            selection.cancel()
            model.scope = LibraryScope.All
            model.listPosition = null
            update()
            toTop()
        }
    }
    private val scopeLabel = scopeButton()
    private val foldedScope = scopeButton()
    private val clearFilter = compact("").apply {
        setIconResource(R.drawable.ic_close)
        setOnClickListener { model.filter = JournalFilter.ALL; selection.cancel(); update() }
    }
    private val error = context.label("", Type.Caption, R.color.mv_error)
    private val catalogStatus = context.row().apply {
        flex(error)
        addView(compact("重试").apply { setOnClickListener { model.controller.refreshCatalog() } })
    }
    private var lastTickets: List<Ticket>? = null
    private var lastPeriod: String? = null
    private var slots: List<PeriodTab> = emptyList()
    private var collapsed = false
    private var fileEnabled = false

    val density = context.iconAction(R.drawable.ic_journal_layout, "切换到紧凑视图") {
        journal.changeLayout(if (journal.layout == JournalLayout.LARGE) JournalLayout.COMPACT else JournalLayout.LARGE)
        update()
    }
    val prompt = context.row().apply {
        minimumHeight = context.dp(Size.TOUCH)
        isFocusable = true
        contentDescription = "搜索电影票"
        setOnClickListener { openSearch() }
        val inner = context.row().apply {
            background = context.pill(R.color.mv_soft, R.color.mv_line)
            setPadding(context.dp(Space.M), 0, context.dp(Space.M), 0)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_search)
                setColorFilter(context.getColor(R.color.mv_muted))
            }, LinearLayout.LayoutParams(context.dp(Size.INDICATOR), context.dp(Size.INDICATOR)))
            flex(context.label("片名、影院或拼音", Type.Label, R.color.mv_muted).apply {
                singleLine()
                setPadding(context.dp(Space.S), 0, 0, 0)
            })
        }
        addView(inner, LinearLayout.LayoutParams(-1, context.dp(Size.SEARCH - Space.S)))
    }
    val sticky = context.row().apply {
        isVisible = false
        isClickable = true
        setBackgroundColor(context.getColor(R.color.mv_background))
        setPadding(context.dp(Space.M), 0, context.dp(Space.XS), 0)
        elevation = context.dp(2).toFloat()
        flex(dial)
        flex(foldedScope)
        tool(foldedOptions)
        tool(context.iconAction(R.drawable.ic_search, "展开搜索", ::openSearch))
    }
    val reviewDay = compact("选择日期")
    val guest = compact("").apply {
        isVisible = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
    }
    val cancel = compact("取消")
    val all = compact("全选")
    val file = context.iconAction(R.drawable.ic_journal_album, "加入收藏夹") {}
    val delete = compact("删除").apply { setTextColor(context.getColor(R.color.mv_error)) }
    val tray = context.row().apply {
        minimumHeight = context.dp(Size.NAV_ITEM)
        addView(cancel)
        flex(selected)
        addView(all)
        tool(file)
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
                setImageResource(R.drawable.keepsite_k)
                background = rounded(R.color.mv_soft, Radius.THUMBNAIL)
                clipToOutline = true
                contentDescription = "keepsite"
            }, LinearLayout.LayoutParams(dp(Size.BRAND_ICON), dp(Size.BRAND_ICON)).apply { marginEnd = dp(Space.M) })
            heading.flex(prompt)
            heading.tool(density)
            heading.tool(iconAction(R.drawable.ic_journal_mail, "站内信", inbox))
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
            parent.add(heading)
            parent.add(searchRow)
            results.flex(rail)
            results.flex(resultCount)
            results.addView(clearFilter)
            results.tool(options)
            parent.add(results)
            parent.add(guest)
            parent.add(scopeLabel)
        } else {
            heading.flex(label(Presentation.monthLabel(month), Type.Title, heading = true))
            heading.addView(count)
            heading.addView(reviewDay)
            heading.tool(options)
            parent.add(heading)
        }
        parent.add(catalogStatus)
    }

    private fun jump(key: String?) {
        if (selection.active) return
        model.scope = key?.let { LibraryScope.Period(it) } ?: LibraryScope.All
        model.listPosition = null
        if (key == null) {
            model.filter = JournalFilter.ALL
            model.libraryQuery = ""
            model.searching = false
            if (search.text.isNotEmpty()) search.text.clear()
        }
        update()
        toTop()
    }

    fun activeDial() = if (sticky.isVisible) dial else rail

    fun fold(value: Boolean) {
        collapsed = value
        sticky.isVisible = collapsed && !model.searching && !keyboard && month == null && !selection.active
    }

    private fun openSearch() {
        if (selection.active) selection.cancel()
        model.searching = true
        update()
        toTop()
        search.removeCallbacks(focusSearch)
        search.post(focusSearch)
    }

    fun hideKeyboard() {
        search.removeCallbacks(focusSearch)
        search.clearFocus()
        if (keyboard) WindowCompat.getInsetsController(context.window, context.window.decorView).hide(WindowInsetsCompat.Type.ime())
    }

    fun exitSearch() {
        hideKeyboard()
        model.searching = false
        search.text.clear()
        update()
        toTop()
    }

    fun updateVisibility(ime: Boolean = keyboard) {
        keyboard = ime
        val searching = month == null && model.searching
        heading.isVisible = !searching
        searchRow.isVisible = searching
        val filtering = month == null && model.filter != JournalFilter.ALL
        clearFilter.isVisible = filtering
        guest.isVisible = guest.text.isNotEmpty() && !searching && !ime
        val grouped = model.scope is LibraryScope.Album || model.scope == LibraryScope.Stars
        rail.isVisible = !searching && !grouped
        scopeLabel.isVisible = grouped || searching && model.scope is LibraryScope.Period
        dial.isVisible = !grouped
        foldedScope.isVisible = grouped
        resultCount.isVisible = searching || grouped
        fold(collapsed)
    }

    fun update(state: AppState, visible: List<Ticket>) {
        val filtering = month == null && model.filter != JournalFilter.ALL
        count.text = context.getString(R.string.journal_count, visible.size)
        resultCount.text = context.getString(R.string.journal_results, visible.size, state.tickets.size)
        if (filtering) clearFilter.text = model.filter.label
        val active = filtering || month == null && model.librarySort != 0
        for (button in listOf(options, foldedOptions)) {
            button.isSelected = active
            button.background = if (active) context.pill(R.color.mv_tint) else context.ripple(true)
        }
        val catalog = state.catalog?.takeIf { it.userId == state.session?.userId }
        val supported = state.capabilities?.collections == true
        fileEnabled = supported && catalog != null
        catalogStatus.isVisible = supported && state.catalogError.isNotBlank()
        error.text = state.catalogError
        val scope = model.scope
        val grouping = when (scope) {
            LibraryScope.Stars -> "星标收藏"
            is LibraryScope.Album -> catalog?.albums?.find { it.id == scope.id }?.name ?: if (catalog == null) "收藏夹" else "收藏夹已移除"
            else -> null
        }
        val period = (scope as? LibraryScope.Period)?.key
        if (month == null && (lastTickets !== state.tickets || lastPeriod != period)) {
            lastTickets = state.tickets
            lastPeriod = period
            slots = periodTabs(state.tickets, period)
        }
        val name = grouping ?: period?.let { key -> slots.find { it.key == key }?.title }
        if (name != null) {
            scopeLabel.text = context.getString(R.string.journal_scope_label, name, visible.size)
            scopeLabel.contentDescription = "清除范围 · $name"
            foldedScope.text = scopeLabel.text
            foldedScope.contentDescription = "清除当前范围 · $name"
        }
        density.contentDescription = if (journal.layout == JournalLayout.LARGE) "切换到紧凑视图" else "切换到大图视图"
        density.isSelected = journal.layout == JournalLayout.COMPACT
        hasResults = visible.isNotEmpty()
        reviewDay.text = model.day?.let { "${it.toInt()} 日 · 整月" } ?: "选择日期"
        updateSelection(visible.size, state.busy.isNotEmpty())
    }

    fun updateSelection(size: Int, busy: Boolean) {
        selected.text = context.getString(R.string.journal_selection, selection.ids.size)
        all.text = if (size != 0 && selection.ids.size == size) "全不选" else "全选"
        delete.isEnabled = selection.ids.isNotEmpty() && !busy
        file.isEnabled = fileEnabled && delete.isEnabled
        file.isVisible = fileEnabled
        selectAction?.apply {
            isEnabled = selection.active || hasResults && !busy
            text = if (selection.active) "取消选择" else "选择"
        }
        if (month == null) {
            val tabs = if (model.filter == JournalFilter.ALL) slots else slots.map {
                if (it.key == lastPeriod) it.copy(count = size) else it
            }
            rail.update(tabs, lastPeriod, !selection.active)
            dial.update(tabs, lastPeriod, !selection.active)
        }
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
        if (month == null) body.add(shortcut(R.drawable.ic_shuffle, "随机回看", shuffle).apply {
            isEnabled = hasResults && !selection.active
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
        body.add(label("大图显示首张精选和双列原图，紧凑缩略图居中裁切。", Type.Caption, R.color.mv_muted), Space.XS)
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
}
