package io.github.youxiangyu.keepsite

import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.bottomsheet.BottomSheetDialog
import io.github.youxiangyu.keepsite.core.AppState
import io.github.youxiangyu.keepsite.core.Ticket
import io.github.youxiangyu.keepsite.core.TicketAlbum
import io.github.youxiangyu.keepsite.core.TicketCatalog
import io.github.youxiangyu.keepsite.ui.*
import io.github.youxiangyu.keepsite.ui.Design.Size
import io.github.youxiangyu.keepsite.ui.Design.Space
import io.github.youxiangyu.keepsite.ui.Design.Type

internal fun albumNameError(raw: String, catalog: TicketCatalog, editing: String? = null): String? {
    val name = raw.trim()
    return when {
        name.isBlank() -> "请输入收藏夹名称。"
        name.codePointCount(0, name.length) > 40 -> "收藏夹名称最多 40 个字。"
        name.any { it.code < 32 || it.code == 127 } -> "请移除名称中的特殊控制字符。"
        catalog.albums.any { it.id != editing && it.name.lowercase() == name.lowercase() } -> "已有同名收藏夹。"
        else -> null
    }
}

/** Includes/excludes apply to the selected tickets only. Mixed folders remain unchanged until tapped. */
internal class AlbumMembership(private val selected: List<String>) {
    private val changes = mutableMapOf<String, Boolean>()
    fun count(album: TicketAlbum): Int {
        val include = changes[album.id]
        if (include != null) return if (include) selected.size else 0
        val current = album.ticketIds.toSet()
        return selected.count { it in current }
    }
    fun toggle(album: TicketAlbum) {
        changes[album.id] = count(album) != selected.size
    }
    fun applyTo(value: TicketCatalog): TicketCatalog =
        changes.entries.fold(value) { result, (id, include) -> result.setAlbumTickets(id, selected, include) }
}

internal class AlbumSheets(
    private val sheets: JournalSheets,
    private val onAlbum: (String) -> Unit,
) {
    fun manage() = Editor(Mode.MANAGE).open()
    fun create() = Editor(Mode.CREATE).open()
    fun file(tickets: List<Ticket>, sourceCurrent: (AppState) -> Boolean, onSaved: () -> Unit) {
        if (tickets.isNotEmpty()) Editor(Mode.FILE, tickets, sourceCurrent, onSaved).open()
    }

    private enum class Mode { MANAGE, CREATE, RENAME, DELETE, FILE }

    private inner class Editor(
        private val initial: Mode,
        targets: List<Ticket> = emptyList(),
        private val sourceCurrent: (AppState) -> Boolean = { true },
        private val onSaved: () -> Unit = {},
    ) {
        private val activity = sheets.activity
        private val dialog = BottomSheetDialog(activity)
        private val ids = targets.associate { it.id to it.version }
        private val body = activity.column()
        private val content = activity.column()
        private val alert = activity.label("", Type.Label, R.color.mv_error).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        private val retry = activity.action("重新核对收藏夹", ButtonKind.Text) {
            if (sheets.current(dialog) != null) {
                sheets.controller.refreshCatalog()
                reset()
            }
        }
        private var mode = initial
        private var base: TicketCatalog? = null
        private var writing: TicketCatalog? = null
        private var validation = ""
        private var limit = 20
        private var selection = AlbumMembership(ids.keys.toList())
        private val controls = mutableListOf<View>()

        fun open() {
            val title = when (mode) {
                Mode.CREATE -> "创建收藏夹"
                Mode.FILE -> "加入收藏夹"
                else -> "我的收藏夹"
            }
            body.add(alert, Space.S)
            body.add(retry)
            body.add(content)
            sheets.showSheet(dialog, title, body, ::render)
            if (base == null && sheets.current(dialog)?.capabilities?.collections == true) sheets.controller.refreshCatalog()
        }

        private fun reset() {
            mode = initial
            base = null
            validation = ""
            limit = 20
            selection = AlbumMembership(ids.keys.toList())
            sheets.current(dialog)?.let(::render)
        }

        private fun render(state: AppState) {
            val catalog = state.catalog?.takeIf { it.userId == state.session?.userId }
            val busy = state.busy.isNotBlank()
            val pending = writing
            if (pending != null && !busy) {
                writing = null
                if (catalog != null && state.catalogError.isBlank() && pending.copy(version = catalog.version) == catalog) {
                    if (initial == Mode.MANAGE) reset() else {
                        sheets.dismiss()
                        onSaved()
                    }
                    return
                }
                validation = state.catalogError.ifBlank { "未能保存，请先刷新票夹再重试。" }
            }
            if (catalog != null && (base == null || mode == Mode.MANAGE && base != catalog && !busy)) {
                base = catalog
                directory(catalog)
            }
            val changed = catalog != base
            val stale = !sourceCurrent(state) || ids.isNotEmpty() && state.tickets.count { ids[it.id] == it.version } != ids.size
            val supported = state.capabilities?.collections == true
            val message = when {
                !state.ready -> "正在读取票夹…"
                !supported -> "当前服务尚未提供收藏夹，请稍后刷新票夹。"
                stale -> "选中的电影票已更新或移除，请关闭后重新选择。"
                state.catalogError.isNotBlank() -> state.catalogError
                catalog == null -> "正在读取收藏夹…"
                changed -> "收藏夹已在其他设备更新，请重新核对。"
                busy -> state.busy
                else -> validation
            }
            alert.text = message
            alert.isVisible = message.isNotEmpty()
            retry.isVisible = supported && !stale && !busy && (changed || state.catalogError.isNotBlank())
            val enabled = state.ready && supported && catalog != null && !busy && !changed && !stale && writing == null
            controls.forEach { it.isEnabled = enabled }
        }

        private fun submit(next: TicketCatalog) {
            val state = sheets.current(dialog) ?: return
            if (state.busy.isNotEmpty() || writing != null) return
            if (state.catalog != base || next.version != base?.version || next.userId != state.session?.userId ||
                !state.ready || state.capabilities?.collections != true || !sourceCurrent(state) ||
                ids.isNotEmpty() && state.tickets.count { ids[it.id] == it.version } != ids.size) {
                render(state)
                return
            }
            if (next == base) {
                if (initial == Mode.MANAGE) reset() else sheets.dismiss()
                return
            }
            writing = next
            controls.forEach { it.isEnabled = false }
            sheets.controller.saveCatalog(next)
            // If the session is being re-confirmed the controller can reject without entering busy state.
            if (writing === next) sheets.current(dialog)?.takeIf { it.busy.isBlank() }?.let(::render)
        }

        private fun replace(next: Mode) {
            mode = next
            validation = ""
            controls.clear()
            content.removeAllViews()
        }

        private fun <T : View> T.control(): T = apply { controls.add(this) }

        private fun directory(catalog: TicketCatalog) {
            if (initial == Mode.CREATE) {
                name(catalog, null)
                return
            }
            replace(initial)
            with(activity) {
                if (mode == Mode.FILE) content.add(label("已选 ${ids.size} 张，可同时加入或移出多个收藏夹。", Type.Label, R.color.mv_muted))
                content.add(action("创建收藏夹", ButtonKind.Secondary) { name(catalog, null) }.control().apply {
                    setIconResource(R.drawable.ic_add)
                }, Space.S)
                if (catalog.albums.isEmpty()) content.add(label("还没有收藏夹", Type.Label, R.color.mv_muted), Space.M)
                for (album in catalog.albums.take(limit)) {
                    content.addDivider(Space.XS)
                    if (mode == Mode.FILE) membership(album)
                    else content.add(row().apply {
                        val open = action(album.name + " · " + album.ticketIds.size + " 张", ButtonKind.Text) {
                            if (sheets.current(dialog)?.catalog?.albums?.any { it.id == album.id } == true) {
                                sheets.dismiss()
                                onAlbum(album.id)
                            } else reset()
                        }.control().apply {
                            style(Type.Subtitle)
                            gravity = Gravity.START or Gravity.CENTER_VERTICAL
                            setPadding(0, dp(Space.S), 0, dp(Space.S))
                        }
                        addView(open, LinearLayout.LayoutParams(0, -2, 1f))
                        addView(iconAction(R.drawable.ic_note, "重命名" + album.name) { name(catalog, album) }.control())
                        addView(iconAction(R.drawable.ic_trash, "删除收藏夹" + album.name) { confirmDelete(catalog, album) }.control())
                    })
                }
                if (catalog.albums.size > limit) content.add(action("查看更多", ButtonKind.Text) {
                    limit += 20
                    directory(catalog)
                }.control())
                if (mode == Mode.FILE && catalog.albums.isNotEmpty()) content.add(action("完成", ButtonKind.Primary) {
                    submit(selection.applyTo(catalog))
                }.control(), Space.M)
            }
        }

        private fun membership(album: TicketAlbum) = with(activity) {
            val button = action("", ButtonKind.Text) {}.control().apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(Space.S), dp(Space.XS), dp(Space.S), dp(Space.XS))
            }
            fun describe() {
                val count = selection.count(album)
                button.isSelected = count == ids.size
                val status = when (count) {
                    0 -> "未加入"
                    ids.size -> "已加入"
                    else -> "已加入 $count / ${ids.size}"
                }
                button.text = getString(R.string.journal_album_membership, album.name, status)
                button.setIconResource(if (button.isSelected) R.drawable.ic_check else R.drawable.ic_journal_album)
                button.contentDescription = "${album.name}，$status，" + if (button.isSelected) "移出" else "加入"
            }
            describe()
            button.setOnClickListener {
                selection.toggle(album)
                describe()
            }
            content.add(button)
        }

        private fun name(catalog: TicketCatalog, album: TicketAlbum?) = with(activity) {
            replace(if (album == null) Mode.CREATE else Mode.RENAME)
            val input = input("收藏夹名称").control().apply {
                setText(album?.name.orEmpty())
                setSelection(text.length)
                imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            }
            val submit = action(if (album == null) "创建" else "保存名称", ButtonKind.Primary) {
                val raw = input.text.toString()
                val error = albumNameError(raw, catalog, album?.id)
                if (error != null) {
                    input.error = error
                    input.requestFocus()
                } else if (album != null) submit(catalog.renameAlbum(album.id, raw))
                else submit(selection.applyTo(catalog).createAlbum(raw, ids.keys))
            }.control()
            input.doAfterTextChanged { input.error = null }
            input.setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_DONE && submit.isEnabled) submit.performClick() else false
            }
            content.add(label(if (album == null) "收藏夹名称" else "重命名收藏夹", Type.Label))
            content.add(input, Space.S)
            content.add(label("最多 40 个字。", Type.Caption, R.color.mv_muted), Space.XS)
            content.add(submit, Space.M)
            if (initial != Mode.CREATE) content.add(action("返回收藏夹", ButtonKind.Text) { directory(catalog) }.control())
        }

        private fun confirmDelete(catalog: TicketCatalog, album: TicketAlbum) = with(activity) {
            replace(Mode.DELETE)
            content.add(label("删除「${album.name}」？电影票和星标都会保留。", Type.Body))
            content.add(action("确认删除收藏夹", ButtonKind.Danger) { submit(catalog.deleteAlbum(album.id)) }.control(), Space.M)
            content.add(action("取消", ButtonKind.Text) { directory(catalog) }.control())
        }
    }
}
