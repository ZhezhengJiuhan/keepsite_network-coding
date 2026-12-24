package io.github.youxiangyu.keepsite

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.youxiangyu.keepsite.core.AppController
import io.github.youxiangyu.keepsite.core.AppState
import io.github.youxiangyu.keepsite.ui.*
import io.github.youxiangyu.keepsite.ui.Design.Radius
import io.github.youxiangyu.keepsite.ui.Design.Space
import io.github.youxiangyu.keepsite.ui.Design.Type
import java.lang.ref.WeakReference

/** A sibling of the app root, never a list item. The spotlight never forwards touches to private records. */
internal class JournalGuide(
    private val activity: AppCompatActivity,
    private val controller: AppController,
    private val settings: JournalSettings,
) {
    private val host get() = requireNotNull(activity.findViewById<ViewGroup>(android.R.id.content))
    private var overlay: Spotlight? = null
    val showing get() = overlay != null
    private var previousAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var visibleLesson: List<Any?>? = null
    private var addButton: WeakReference<View>? = null
    private var searchButton: WeakReference<View>? = null
    private var starButton: WeakReference<View>? = null
    private var requestedCover: Pair<String, String>? = null

    fun targets(add: View, search: View, favorite: View?) {
        addButton = WeakReference(add)
        searchButton = WeakReference(search)
        favoriteAnchor(favorite)
    }

    fun favoriteAnchor(view: View?) {
        starButton = view?.let { WeakReference(it) }
        overlay?.target = target()
    }

    private fun target() = when (settings.step) {
        0 -> addButton?.get()
        2 -> searchButton?.get()
        3 -> starButton?.get()
        else -> null
    }

    fun dismiss(): Boolean {
        if (!showing) return false
        settings.finishGuide()
        hide()
        return true
    }

    fun hide() {
        requestedCover = null
        val layer = overlay ?: return
        overlay = null
        visibleLesson = null
        host.removeView(layer)
        host.getChildAt(0)?.importantForAccessibility = previousAccessibility
    }

    fun stop() {
        hide()
        addButton = null
        searchButton = null
        starButton = null
    }

    fun render(state: AppState, show: Boolean) {
        val step = settings.step
        val owner = state.session?.userId
        if (!show || owner == null || step == null || !state.ready || addButton?.get() == null) {
            hide()
            return
        }
        val layer = overlay ?: Spotlight(activity).also {
            val root = host.getChildAt(0)
            previousAccessibility = root.importantForAccessibility
            root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            overlay = it
            host.addView(it, ViewGroup.LayoutParams(-1, -1))
        }
        layer.target = target()
        val collections = state.capabilities?.collections == true
        if (requestedCover?.first != owner || requestedCover?.second == state.coverPreference) requestedCover = null
        val failedCover = requestedCover?.second?.takeIf { state.error.isNotBlank() && state.busy.isBlank() }
        val key = listOf(owner, step, state.coverPreference, state.coverPreferenceError, failedCover, state.error, state.busy, collections)
        if (visibleLesson == key) return
        visibleLesson = key
        fun valid() = overlay === layer && settings.step == step && controller.snapshot().session?.userId == owner
        fun save(mode: String) {
            if (valid() && controller.snapshot().busy.isEmpty()) {
                requestedCover = owner to mode
                controller.setCoverPreference(mode)
            }
        }
        fun move(next: Int) {
            if (!valid()) return
            if (next > 3) dismiss()
            else {
                settings.step = next
                render(controller.snapshot(), true)
            }
        }
        with(activity) {
            val title = listOf("从这里添加电影票", "选一个封面", "找回一场电影", "收藏喜欢的电影")[step]
            val description = when (step) {
                0 -> (if (state.session.guestExpiresAt != null) "游客自带 6 张示例票。" else "") +
                    if (collections) "点底部 ＋，可以从相册选图、拍摄原票或创建收藏夹。"
                    else "点底部 ＋，可以从相册选图或拍摄原票。"
                1 -> "原票始终保留。以后可以在「账户与设备」更改封面。"
                2 -> "点放大镜，输入片名、影院或拼音。长按票根开始多选，再长按另一张可连选。"
                else -> if (collections) "点亮星标，让喜欢的电影出现在首页。也可以把同一张票放进多个收藏夹。"
                    else "收藏功能需要服务端支持。现在可以点开票根，写下观影感受。"
            }
            val panel = column().apply {
                setPadding(dp(Space.L), dp(Space.XS), dp(Space.L), dp(Space.M))
                add(row().apply {
                    addView(label("新手教学 · ${step + 1} / 4", Type.Label, R.color.mv_accent),
                        LinearLayout.LayoutParams(0, -2, 1f))
                    addView(action("跳过教学", ButtonKind.Text) { if (valid()) dismiss() }.apply {
                        style(Type.Label)
                        setPadding(dp(Space.S), 0, dp(Space.S), 0)
                    })
                })
                add(label(title, Type.Title, heading = true))
                add(label(description, Type.Body, R.color.mv_muted), Space.XS)
                if (step == 1) {
                    add(row().apply {
                        listOf("poster" to "电影海报", "original" to "原票照片").forEachIndexed { index, (mode, text) ->
                            val chosen = state.coverPreference == mode
                            addView(action(text, if (chosen) ButtonKind.Primary else ButtonKind.Secondary) {
                                if (!chosen) save(mode)
                            }.apply {
                                isSelected = chosen
                                isEnabled = state.busy.isEmpty() && state.coverPreference != null
                                style(Type.Label)
                                setPadding(dp(Space.XS), 0, dp(Space.XS), 0)
                            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(index * Space.S) })
                        }
                    }, Space.S)
                    if (failedCover != null) {
                        add(label("封面未保存，${state.error}", Type.Label, R.color.mv_error).apply {
                            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                        }, Space.S)
                        add(action("重试保存", ButtonKind.Text) { save(failedCover) })
                    } else if (state.coverPreferenceError.isNotBlank()) {
                        add(label(state.coverPreferenceError, Type.Label, R.color.mv_error), Space.S)
                        add(action("重新读取设置", ButtonKind.Text) { if (valid()) controller.refreshCoverPreference() })
                    } else if (state.coverPreference == null || state.busy.isNotBlank())
                        add(label(state.busy.ifBlank { "正在读取封面设置…" }, Type.Label, R.color.mv_muted), Space.S)
                }
                add(row().apply {
                    if (step > 0) addView(action("上一步", ButtonKind.Text) { move(step - 1) }.apply {
                        style(Type.Label)
                        setPadding(dp(Space.S), 0, dp(Space.S), 0)
                    })
                    addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                    addView(action(if (step == 3) "完成教学" else "下一步 →", ButtonKind.Primary) {
                        move(step + 1)
                    }.apply {
                        style(Type.CoverTitle)
                        isEnabled = step != 1 || state.busy.isEmpty()
                    })
                }, Space.M)
            }
            layer.present(panel, title)
        }
    }
}

private class Spotlight(context: Context) : ViewGroup(context), ViewTreeObserver.OnPreDrawListener {
    private val panel = ScrollView(context).apply {
        background = context.rounded(R.color.mv_panel, Radius.PANEL)
        clipToOutline = true
    }
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.mv_shade) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.mv_photo)
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2).toFloat()
    }
    private val veil = Path()
    private val focus = RectF()
    private val marker = Rect()
    private val location = IntArray(2)
    private val available = Rect()
    private val gap = context.dp(Space.M)
    private val radius = context.dp(Radius.CONTROL).toFloat()
    var target: View? = null
        set(value) {
            if (value !== field) { field = value; requestLayout() }
        }

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true
        addView(panel)
    }

    fun present(content: View, title: String) {
        panel.removeAllViews()
        panel.addView(content)
        panel.scrollTo(0, 0)
        ViewCompat.setAccessibilityPaneTitle(this, title)
        requestFocus()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(this)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(this)
        super.onDetachedFromWindow()
    }

    // Read the actual on-screen control after RecyclerView has bound the first visible card.
    override fun onPreDraw(): Boolean {
        val anchor = target
        if (anchor == null || !anchor.isShown || !anchor.getGlobalVisibleRect(marker)) marker.setEmpty()
        else {
            getLocationOnScreen(location)
            val origin = rootView
            marker.offset(-location[0], -location[1])
            origin.getLocationOnScreen(location)
            marker.offset(location[0], location[1])
        }
        if (focus.left != marker.left.toFloat() || focus.top != marker.top.toFloat() ||
            focus.right != marker.right.toFloat() || focus.bottom != marker.bottom.toFloat()) {
            focus.set(marker)
            requestLayout()
            invalidate()
            return false
        }
        return true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val insets = ViewCompat.getRootWindowInsets(this)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
        )
        available.set((insets?.left ?: 0) + gap, (insets?.top ?: 0) + gap,
            w - (insets?.right ?: 0) - gap, h - (insets?.bottom ?: 0) - gap)
        if (!focus.isEmpty) {
            val right = available.right - focus.right.toInt() - gap
            val left = focus.left.toInt() - available.left - gap
            if (w > h && maxOf(left, right) >= context.dp(280)) {
                if (right > left) available.left = focus.right.toInt() + gap
                else available.right = focus.left.toInt() - gap
            } else if (available.bottom - focus.bottom > focus.top - available.top) {
                available.top = focus.bottom.toInt() + gap
            } else available.bottom = focus.top.toInt() - gap
        }
        panel.measure(MeasureSpec.makeMeasureSpec(available.width().coerceIn(1, context.dp(380)), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(available.height().coerceAtLeast(1), MeasureSpec.AT_MOST))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val left = available.centerX() - panel.measuredWidth / 2
        val top = when {
            !focus.isEmpty && available.bottom <= focus.top -> available.bottom - panel.measuredHeight
            !focus.isEmpty && available.top >= focus.bottom -> available.top
            else -> available.centerY() - panel.measuredHeight / 2
        }
        panel.layout(left, top, left + panel.measuredWidth, top + panel.measuredHeight)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        veil.rewind()
        veil.fillType = Path.FillType.EVEN_ODD
        veil.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
        if (!focus.isEmpty) veil.addRoundRect(focus, radius, radius, Path.Direction.CW)
        canvas.drawPath(veil, shade)
        if (!focus.isEmpty) canvas.drawRoundRect(focus, radius, radius, ring)
    }
}
