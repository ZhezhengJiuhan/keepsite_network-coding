package io.github.youxiangyu.keepsite

import android.widget.LinearLayout
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialog
import io.github.youxiangyu.keepsite.core.AppState
import io.github.youxiangyu.keepsite.core.Ticket
import io.github.youxiangyu.keepsite.ui.*
import io.github.youxiangyu.keepsite.ui.Design.Space
import io.github.youxiangyu.keepsite.ui.Design.Type
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Project live account data. An upload time and a screening time have different meanings. */
internal fun Ticket.needsAttention(): Boolean =
    processingStatus !in setOf("ready", "no_match") || fields.title.isBlank() || original.cloudStatus != "saved" ||
        (poster != null && poster.cloudStatus != "saved")

internal class JournalInbox(
    private val sheets: JournalSheets,
    private val onTicket: (Ticket) -> Unit,
    private val onEditor: () -> Unit,
) {
    private val date = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm", Locale.CHINA).withZone(ZoneId.systemDefault())
    private val activity = sheets.activity
    private val sheet = BottomSheetDialog(activity)
    private val body = activity.column()
    private var onlyTasks = false
    private var limit = 20
    private var previous: AppState? = null

    fun open() = sheets.showSheet(sheet, "站内信", body) { state ->
        if (previous?.tickets !== state.tickets || previous?.draft != state.draft ||
            previous?.session?.guestExpiresAt != state.session?.guestExpiresAt || previous?.connected != state.connected ||
            previous?.catalogError != state.catalogError || previous?.coverPreferenceError != state.coverPreferenceError ||
            previous?.ready != state.ready || previous?.capabilities?.collections != state.capabilities?.collections) {
            previous = state
            display(state)
        }
    }

    private fun display(state: AppState): Unit = with(activity) {
        val tickets = state.tickets.sortedByDescending { it.createdAt }
        val tasks = tickets.filter { it.needsAttention() }
        val total = tasks.size + if (state.draft != null) 1 else 0
        val feed = if (onlyTasks) tasks else tickets
        body.removeAllViews()
        val reminders = buildList {
            state.session?.guestExpiresAt?.takeIf { it > 0 }?.let {
                add("游客票夹到期时间 · ${date.format(Instant.ofEpochMilli(it))}。绑定登录方式可保留票根。")
            }
            if (state.ready && !state.connected) add("同步暂未连接。已载入的电影票仍可查看。")
            if (state.catalogError.isNotBlank()) add("收藏未能同步，请在票夹核对后重试。")
            if (state.coverPreferenceError.isNotBlank()) add("封面设置读取失败，请在账户与登录中重新读取。")
        }
        if (reminders.isNotEmpty()) body.add(panel().apply {
            add(label("账号提醒", Type.Subtitle, heading = true))
            for (reminder in reminders) add(label(reminder, Type.Label, R.color.mv_muted), Space.XS)
        }, Space.S)
        body.add(panel().apply {
            background = rounded(R.color.mv_tint, Design.Radius.CONTROL)
            add(label("版本说明 · ${BuildConfig.VERSION_NAME}", Type.Subtitle, R.color.mv_accent))
            val text = if (state.capabilities?.collections == true) {
                "点亮星标，在首页左右翻看喜欢的电影。新建收藏夹，还能按主题整理票根。"
            } else "点底部 ＋，从相册选一张原票，或打开相机拍摄。收藏夹需要服务端支持。"
            add(label(text, Type.Label), Space.XS)
        }, Space.S)
        body.add(row().apply {
            listOf("最近动态", "待处理 $total").forEachIndexed { i, text ->
                val selected = onlyTasks == (i == 1)
                addView(action(text, if (selected) ButtonKind.Primary else ButtonKind.Text) {
                    if (!selected) {
                        onlyTasks = !onlyTasks
                        limit = 20
                        refresh()
                    }
                }.apply {
                    isSelected = selected
                    style(Type.Label)
                    setPadding(dp(Space.XS), 0, dp(Space.XS), 0)
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
        }, Space.M)
        state.draft?.let { draft ->
            body.add(listRow(R.drawable.ic_note, "继续编辑草稿") {
                val live = sheets.current(sheet) ?: return@listRow
                if (live.draft?.operationId == draft.operationId) {
                    sheets.dismiss()
                    onEditor()
                } else refresh()
            }, Space.S)
            body.addDivider()
        }
        if (!state.ready || feed.isEmpty() && state.draft == null) {
            val text = when {
                !state.ready -> "正在读取票夹…"
                onlyTasks -> "没有待处理的电影票"
                else -> "还没有录入记录"
            }
            body.add(label(text, Type.Body, R.color.mv_muted), Space.L)
        }
        for (ticket in feed.take(limit)) {
            val title = ticket.fields.title.ifBlank { "片名待补充" }
            val stamp = date.format(Instant.ofEpochMilli(ticket.createdAt))
            val status = buildList {
                add("$stamp 添加")
                add(Presentation.processing(ticket.processingStatus))
                if (ticket.original.cloudStatus != "saved") add("原票尚未云存")
                if (ticket.poster != null && ticket.poster.cloudStatus != "saved") add("海报尚未云存")
            }.joinToString(" · ")
            val item = column().apply {
                isFocusable = true
                background = ripple()
                setPadding(0, dp(Space.M), 0, dp(Space.M))
                add(label(title, Type.Subtitle).apply { singleLine() })
                add(label(status, Type.Label, if (ticket.processingStatus == "failed") R.color.mv_error else R.color.mv_muted), Space.XS)
                contentDescription = "$title，$status，查看详情"
                setOnClickListener {
                    val current = sheets.current(sheet) ?: return@setOnClickListener
                    val latest = current.tickets.find { it.id == ticket.id }
                    if (latest == null) {
                        Toast.makeText(context, "这张票已移除。", Toast.LENGTH_SHORT).show()
                        refresh()
                    } else {
                        sheets.dismiss()
                        onTicket(latest)
                    }
                }
            }
            body.add(item)
            body.addDivider()
        }
        if (feed.size > limit) body.add(action("查看更多", ButtonKind.Text) {
            limit += 20
            refresh()
        })
    }

    private fun refresh() { sheets.current(sheet)?.let { display(it) } }
}
