package io.github.youxiangyu.keepsite

import android.app.Dialog
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import io.github.youxiangyu.keepsite.core.AppController
import io.github.youxiangyu.keepsite.core.AppState
import io.github.youxiangyu.keepsite.core.Ticket
import io.github.youxiangyu.keepsite.ui.*
import io.github.youxiangyu.keepsite.ui.Design.Size
import io.github.youxiangyu.keepsite.ui.Design.Space
import io.github.youxiangyu.keepsite.ui.Design.Type

internal class JournalFeatures(
    private val activity: AppCompatActivity,
    private val controller: AppController,
    journal: JournalSettings,
    private val onEditor: () -> Unit,
    private val onTicket: (Ticket) -> Unit,
    onAlbum: (String) -> Unit,
    onPickingChange: () -> Unit = {},
) {
    private val photos = TicketPhotoIntake(activity, activity, activity.activityResultRegistry, controller, onEditor, onPickingChange)
    private val sheets = JournalSheets(activity, controller)
    private val tutorial = JournalGuide(activity, controller, journal)
    private val folders = AlbumSheets(sheets, onAlbum)

    val picking get() = photos.picking
    val showing get() = sheets.showing || tutorial.showing
    fun guide(add: View, search: View, favorite: View?) = tutorial.targets(add, search, favorite)
    fun dismissGuide() = tutorial.dismiss()
    fun favoriteAnchor(view: View) = tutorial.favoriteAnchor(view)
    fun replacePhoto() = photos.launch(takePhoto = false, replace = true)
    fun inbox() = JournalInbox(sheets, onTicket, onEditor).open()
    fun albums() = folders.manage()
    fun createAlbum() = folders.create()
    fun fileTickets(tickets: List<Ticket>, sourceCurrent: (AppState) -> Boolean, onSaved: () -> Unit) =
        folders.file(tickets, sourceCurrent, onSaved)

    fun add() = with(activity) {
        val state = controller.snapshot()
        if (picking || state.session?.userId == null) return@with
        val dialog = BottomSheetDialog(this)
        val body = column()
        fun option(label: String, icon: Int, run: () -> Unit) = action(label, ButtonKind.Text) {
            if (sheets.current(dialog) != null) {
                sheets.dismiss()
                run()
            }
        }.apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            style(Type.Subtitle)
            setTextColor(getColor(R.color.mv_ink))
            setIconResource(icon)
            iconSize = dp(Size.ICON)
            iconPadding = dp(Space.L)
            minimumHeight = dp(Size.NAV_ITEM)
            setPadding(dp(Space.S), dp(Space.XS), dp(Space.S), dp(Space.XS))
        }
        val album = option("从相册选择电影票", R.drawable.ic_image) { photos.launch(takePhoto = false) }
        val camera = option("相机添加电影票", R.drawable.ic_journal_camera) { photos.launch(takePhoto = true) }
        val folder = option("创建收藏夹", R.drawable.ic_journal_album) { createAlbum() }
        val manual = option("打开录入页", R.drawable.ic_note, onEditor)
        val reminder = label("有未完成的草稿。先继续编辑或放弃草稿，再添加新照片。", Type.Label, R.color.mv_muted)
        body.add(reminder, Space.S)
        body.add(album)
        body.addDivider()
        body.add(camera)
        body.addDivider()
        val folderGroup = column().apply { add(folder); addDivider() }
        body.add(folderGroup)
        body.add(manual)
        body.add(action("取消") { dialog.dismiss() }, Space.S)
        sheets.showSheet(dialog, "添加", body) { latest ->
            val draft = latest.draft != null
            val ready = latest.ready && latest.busy.isBlank()
            reminder.visibility = if (draft) View.VISIBLE else View.GONE
            album.isEnabled = ready && !draft
            camera.isEnabled = ready && !draft
            val supported = latest.capabilities?.collections == true
            folderGroup.visibility = if (supported) View.VISIBLE else View.GONE
            folder.isEnabled = ready && supported
            manual.isEnabled = ready
            manual.text = if (draft) "继续编辑草稿" else "打开录入页"
        }
    }

    fun render(state: AppState, showGuide: Boolean) {
        sheets.render(state)
        tutorial.render(state, showGuide && !sheets.showing && !picking)
        photos.render(state)
    }

    fun stop() {
        sheets.dismiss()
        tutorial.stop()
    }

    fun close() {
        stop()
        photos.close(activity.isChangingConfigurations)
    }
}

/** A sheet has one owner and one active renderer. Switching accounts invalidates old click callbacks. */
internal class JournalSheets(val activity: AppCompatActivity, val controller: AppController) {
    private var dialog: Dialog? = null
    private var owner: String? = null
    private var update: ((AppState) -> Unit)? = null
    val showing get() = dialog?.isShowing == true

    fun current(source: Dialog): AppState? = controller.snapshot().takeIf {
        dialog === source && source.isShowing && owner != null && it.session?.userId == owner
    }

    fun showSheet(sheet: BottomSheetDialog, title: String, body: LinearLayout, refresh: (AppState) -> Unit) = with(activity) {
        val content = column().apply {
            setPadding(dp(Space.L), dp(Space.S), dp(Space.L), dp(Space.L))
            add(row().apply {
                addView(label(title, Type.Title, heading = true), LinearLayout.LayoutParams(0, -2, 1f))
                addView(iconAction(R.drawable.ic_close, "关闭$title") { sheet.dismiss() },
                    LinearLayout.LayoutParams(dp(Size.TOUCH), dp(Size.TOUCH)))
            })
            add(body)
        }
        sheet.setContentView(NestedScrollView(this).apply { addView(content) })
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        show(sheet, refresh)
    }

    fun show(next: Dialog, refresh: (AppState) -> Unit) {
        val state = controller.snapshot()
        val userId = state.session?.userId ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        dismiss()
        owner = userId
        dialog = next
        update = refresh
        next.setOnDismissListener {
            if (dialog === next) clear()
        }
        next.show()
        render(state)
    }

    fun render(state: AppState) {
        if (dialog == null) return
        if (owner != state.session?.userId) dismiss()
        else if (showing) update?.invoke(state)
    }

    private fun clear() {
        dialog = null
        owner = null
        update = null
    }

    fun dismiss() {
        val previous = dialog
        clear()
        previous?.dismiss()
    }
}
