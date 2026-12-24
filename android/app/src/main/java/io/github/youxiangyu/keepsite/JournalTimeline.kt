package io.github.youxiangyu.keepsite

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import io.github.youxiangyu.keepsite.ui.*
import io.github.youxiangyu.keepsite.ui.Design.Size
import io.github.youxiangyu.keepsite.ui.Design.Space
import io.github.youxiangyu.keepsite.ui.Design.Type
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/** The resting rail uses accessible native labels. Only a horizontal drag creates depth. */
internal class JournalTimeline @JvmOverloads constructor(
    context: Context,
    private val folded: Boolean = false,
    private val change: (String?) -> Unit = {},
) : FrameLayout(context) {
    private val tabRow = context.row()
    private val tabs = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(tabRow, LayoutParams(-2, -2))
    }
    private val wheel = FrameLayout(context).apply {
        isVisible = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    private val faces = List(5) {
        context.label("", Type.Subtitle).apply {
            gravity = Gravity.CENTER
            cameraDistance = context.dp(680).toFloat()
            singleLine()
            wheel.addView(this, LayoutParams(-2, -1, Gravity.CENTER))
        }
    }
    private val stepWidth = context.dp(Size.WHEEL_STEP).toFloat()
    private var slots = emptyList<PeriodTab>()
    private var index = 0
    private var cursor = 0f
    private var animator: ValueAnimator? = null
    private var originX = 0f
    private var originY = 0f
    private var dragging = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    init {
        minimumHeight = context.dp(Size.WHEEL_HEIGHT)
        addView(tabs, LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
        addView(wheel, LayoutParams(-1, -1))
    }

    fun update(items: List<PeriodTab>, current: String?, enabled: Boolean) {
        val selected = items.indexOfFirst { it.key == current }.coerceAtLeast(0)
        if (slots == items && selected == index && enabled == isEnabled) return
        stop()
        isEnabled = enabled
        slots = items
        index = selected
        tabRow.removeAllViews()
        items.forEachIndexed { i, item ->
            if (folded && i != index) return@forEachIndexed
            val chosen = i == index
            val tab = context.column().apply {
                minimumWidth = context.dp(Size.TOUCH)
                minimumHeight = context.dp(Size.TOUCH)
                gravity = Gravity.CENTER
                setPadding(context.dp(if (folded) 0 else Space.S), 0, context.dp(Space.S), 0)
                isSelected = chosen
                isEnabled = enabled
                isFocusable = true
                contentDescription = "${item.title} · ${item.count} 张"
                background = context.ripple()
                setOnClickListener {
                    if (folded && chosen) change(if (i > 0) null else slots.getOrNull(1)?.key)
                    else change(item.key)
                }
                val line = context.row()
                line.addView(context.label(item.title, if (chosen) Type.Subtitle else Type.CoverTitle,
                    if (chosen) R.color.mv_accent else R.color.mv_muted, heading = chosen).apply { singleLine() })
                if (chosen) line.addView(context.label("${item.count} 张", Type.Caption, R.color.mv_muted).apply {
                    setPadding(context.dp(Space.XS), 0, 0, 0)
                    singleLine()
                })
                // The underline's fixed width must not become the tab's only measured width.
                addView(line, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                if (chosen && !folded) addView(View(context).apply {
                    background = context.pill(R.color.mv_accent)
                }, LinearLayout.LayoutParams(context.dp(Space.XL), context.dp(3)).apply { topMargin = context.dp(Space.XS) })
            }
            tabRow.addView(tab, LinearLayout.LayoutParams(-2, -2))
        }
        if (!folded) tabRow.doOnNextLayout {
            val selectedTab = tabRow.getChildAt(index) ?: return@doOnNextLayout
            tabs.scrollTo((selectedTab.left - (width - selectedTab.width) / 2).coerceAtLeast(0), 0)
        }
    }

    fun drag(dx: Float) {
        if (!isEnabled || slots.size < 2) return
        animator?.cancel()
        cursor = (index - dx / stepWidth).coerceIn(0f, slots.lastIndex.toFloat())
        drawWheel()
    }

    private fun drawWheel() {
        wheel.isVisible = true
        tabs.visibility = INVISIBLE
        val center = cursor.roundToInt()
        faces.forEachIndexed { n, face ->
            val i = center + n - 2
            val relative = i - cursor
            face.isVisible = i in slots.indices && abs(relative) < 1.85f
            if (face.isVisible) {
                face.text = slots[i].title
                val angle = 55 * relative
                face.rotationY = angle
                face.translationX = sin(Math.toRadians(angle.toDouble())).toFloat() * stepWidth * 1.18f
                face.alpha = (1f - 0.60f * abs(relative)).coerceIn(0f, 1f)
                face.scaleY = 1f - 0.16f * abs(relative)
                face.setTextColor(context.getColor(if (i == center) R.color.mv_accent else R.color.mv_muted))
            }
        }
    }

    fun finish(cancel: Boolean) {
        if (!wheel.isVisible) return
        val target = if (cancel) index else cursor.roundToInt().coerceIn(0, slots.lastIndex)
        fun complete() {
            wheel.isVisible = false
            tabs.isVisible = true
            if (target != index && isAttachedToWindow && isEnabled) change(slots[target].key)
        }
        if (!ValueAnimator.areAnimatorsEnabled()) return complete()
        animator = ValueAnimator.ofFloat(cursor, target.toFloat()).apply {
            duration = 165L
            addUpdateListener { cursor = it.animatedValue as Float; drawWheel() }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) { if (!cancelled) complete() }
            })
            start()
        }
    }

    fun stop() {
        animator?.cancel()
        animator = null
        dragging = false
        tabs.isVisible = true
        wheel.isVisible = false
    }

    override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || slots.size < 2) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stop()
                originX = event.x; originY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - originX
                if (event.pointerCount == 1 && abs(dx) > slop && abs(dx) > abs(event.y - originY) * 1.4f) {
                    dragging = true
                    parent.requestDisallowInterceptTouchEvent(true)
                    drag(dx)
                    return true
                }
            }
        }
        return false
    }

    override fun performClick(): Boolean {
        if (super.performClick()) return true
        if (!isEnabled) return false
        return tabRow.getChildAt(if (folded) 0 else index)?.performClick() == true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!dragging) {
            if (event.actionMasked == MotionEvent.ACTION_UP && isPressed) return performClick()
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> drag(event.x - originX)
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                finish(event.actionMasked != MotionEvent.ACTION_UP)
            }
        }
        return true
    }
}

/** Horizontal wall gestures change period. The lead card owns its own gesture, even with one slide. */
internal class JournalSwipes(
    private val grid: RecyclerView,
    private val enabled: () -> Boolean,
    private val dial: () -> JournalTimeline,
    private val feature: () -> FeaturedTicket?,
    private val turn: (Int) -> Unit,
) : RecyclerView.SimpleOnItemTouchListener() {
    private val slop = ViewConfiguration.get(grid.context).scaledTouchSlop
    private val edge = grid.context.dp(Size.EDGE_GUARD)
    private val step = grid.context.dp(Size.WHEEL_STEP).toFloat()
    private var x = 0f
    private var y = 0f
    private var candidate = false
    private var slide: View? = null
    private var active: JournalTimeline? = null
    private var featureId: String? = null

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x = e.x; y = e.y
                candidate = enabled() && x >= edge && x <= grid.width - edge
                val child = grid.findChildViewUnder(x, y)
                val position = child?.let(grid::getChildAdapterPosition) ?: RecyclerView.NO_POSITION
                if (position < 1) candidate = false
                featureId = if (position == 1) feature()?.ticket?.id else null
                slide = child.takeIf { featureId != null }
                if (slide != null && feature()?.ids.orEmpty().size < 2) candidate = false
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_DOWN -> candidate = false
            MotionEvent.ACTION_MOVE -> {
                if (!candidate || !enabled() || e.pointerCount != 1) return false
                val dx = abs(e.x - x)
                val dy = abs(e.y - y)
                if (dx < slop && dy < slop) return false
                candidate = false
                if (dx <= dy * 1.4f || rv.scrollState == RecyclerView.SCROLL_STATE_DRAGGING) return false
                if (slide == null) active = dial()
                return true
            }
        }
        return false
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
        val dx = e.x - x
        val card = slide
        val cancel = !enabled() || e.actionMasked == MotionEvent.ACTION_CANCEL || e.pointerCount > 1
        if (e.actionMasked == MotionEvent.ACTION_UP || cancel) {
            if (card != null) {
                card.translationX = 0f
                if (!cancel && featureId == feature()?.ticket?.id && abs(dx) > grid.context.dp(40)) turn(if (dx < 0) 1 else -1)
            } else {
                if (!cancel) active?.drag(dx.coerceIn(-step, step))
                active?.finish(cancel)
            }
            active = null
            slide = null
        } else if (card != null) {
            card.translationX = dx.coerceIn(-card.width * .25f, card.width * .25f)
        } else active?.drag(dx.coerceIn(-step, step))
    }
}
