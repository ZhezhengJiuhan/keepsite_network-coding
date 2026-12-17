package io.github.youxiangyu.keepsite

import android.content.Context
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import io.github.youxiangyu.keepsite.core.MediaRef
import io.github.youxiangyu.keepsite.core.Ticket
import io.github.youxiangyu.keepsite.ui.*
import io.github.youxiangyu.keepsite.ui.Design.Radius
import io.github.youxiangyu.keepsite.ui.Design.Size
import io.github.youxiangyu.keepsite.ui.Design.Space
import io.github.youxiangyu.keepsite.ui.Design.Type

/** The full-width ticket owns one photo, one caption and one set of controls in either mode. */
internal class JournalFeatureCard(
    private val cover: FrameLayout,
    private val image: TicketCoverView,
    private val title: TextView,
    private val date: TextView,
    private val star: JournalFavorite,
    private val album: ImageButton,
    turn: (Int) -> Unit,
) {
    private val context = cover.context
    private val paper = context.getColor(R.color.mv_photo)
    private val ink = context.getColor(R.color.mv_ink)
    private val dim = context.getColor(R.color.mv_muted)
    private val shade = context.getColor(R.color.mv_shade)
    private val gradient = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(ColorUtils.setAlphaComponent(shade, 0), ColorUtils.setAlphaComponent(shade, 139),
            ColorUtils.setAlphaComponent(shade, 233)))
    private val badge = context.label("", Type.Caption)
    private val counter = context.label("", Type.Caption)
    private val navigation = context.row().apply {
        fun arrow(icon: Int, label: String, direction: Int) = context.iconAction(icon, label) { turn(direction) }
        addView(arrow(R.drawable.ic_chevron_left, "上一张收藏", -1))
        addView(counter)
        addView(arrow(R.drawable.ic_chevron_right, "下一张收藏", 1))
    }
    private val caption = context.row().apply {
        gravity = Gravity.BOTTOM
        addView(context.column().apply {
            add(badge)
            add(title)
            add(date)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(navigation)
    }
    val footer = context.column()
    private val actions = context.row().apply {
        for (button in listOf(album, star.view)) {
            addView(button, LinearLayout.LayoutParams(context.dp(Size.TOUCH), context.dp(Size.TOUCH)))
        }
    }
    private val allowOverlay = context.resources.configuration.run { screenWidthDp >= 320 && fontScale <= 1.25f }
    private var expectedArt: String? = null
    private var overlay: Boolean? = null
    private var original: MediaRef? = null

    init {
        cover.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> crop() }
    }

    fun prepare(ticket: Ticket, chosen: MediaRef?, displayedHash: String?) {
        original = ticket.original
        expectedArt = chosen?.sha256?.takeIf { allowOverlay && it == ticket.artwork()?.sha256 }
        // A previous bind may still be showing the original after a failed poster request.
        place(expectedArt != null && (displayedHash == null || displayedHash == expectedArt))
    }

    fun displayed(hash: String) {
        place(expectedArt == hash)
        if (overlay == true) image.post { crop() }
    }

    /** Bias the crop slightly below centre so poster titles at the top aren't cut through twice. */
    private fun crop() {
        if (overlay != true || image.width <= 0 || image.height <= 0) return
        val drawable = image.drawable ?: return
        val w = drawable.intrinsicWidth
        val h = drawable.intrinsicHeight
        if (w <= 0 || h <= 0) return
        val scale = maxOf(image.width.toFloat() / w, image.height.toFloat() / h)
        image.imageMatrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate((image.width - w * scale) / 2f, (image.height - h * scale) * .62f)
        }
    }

    fun place(onPhoto: Boolean) {
        if (overlay == onPhoto) return
        overlay = onPhoto
        (caption.parent as? ViewGroup)?.removeView(caption)
        (actions.parent as? ViewGroup)?.removeView(actions)
        (navigation.parent as? ViewGroup)?.removeView(navigation)
        footer.removeAllViews()
        footer.isVisible = !onPhoto
        if (onPhoto) {
            image.scaleType = ImageView.ScaleType.MATRIX
            image.setRatio(16, 9)
            caption.background = gradient
            caption.setPadding(context.dp(Space.L), context.dp(Space.XXL), context.dp(Space.S), context.dp(Space.M))
            caption.addView(navigation)
            cover.addView(caption, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            cover.addView(actions, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        } else {
            image.scaleType = ImageView.ScaleType.FIT_CENTER
            original?.let { image.setRatio(it.width, it.height) }
            caption.background = null
            caption.setPadding(context.dp(Space.XS), context.dp(Space.XS), 0, 0)
            footer.add(context.row().apply {
                addView(caption, LinearLayout.LayoutParams(0, -2, 1f))
                addView(actions)
            })
            footer.addView(navigation, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END })
        }
        title.style(if (onPhoto) Type.Title else Type.Subtitle)
        title.maxLines = if (onPhoto) 1 else 2
        title.setTextColor(if (onPhoto) paper else ink)
        badge.setTextColor(if (onPhoto) paper else dim)
        date.setTextColor(if (onPhoto) paper else dim)
        counter.setTextColor(if (onPhoto) paper else ink)
        for (i in 0 until navigation.childCount) {
            (navigation.getChildAt(i) as? ImageButton)?.setColorFilter(if (onPhoto) paper else ink)
        }
        star.onCover = onPhoto
        album.background = if (onPhoto) coverButton(context) else context.ripple(true)
        album.setColorFilter(if (onPhoto) paper else ink)
    }

    fun bind(feature: FeaturedTicket?, selecting: Boolean) {
        val total = feature?.ids?.size ?: 0
        badge.text = if (total == 0) "最近添加" else "星标收藏"
        navigation.isVisible = !selecting && total > 1
        if (feature != null && total > 1) counter.text = context.getString(R.string.journal_carousel_count, feature.index + 1, total)
    }
}

private fun coverButton(context: Context) = InsetDrawable(
    context.rounded(R.color.mv_shade, Radius.PANEL), context.dp(Space.S))

/** Keep the hit target at 48dp without obscuring a quarter of a small thumbnail. */
internal class JournalFavorite(context: Context, onPhoto: Boolean, click: () -> Unit) {
    val view: ImageButton = context.iconAction(R.drawable.ic_journal_star, "星标", click).apply {
        if (onPhoto) background = coverButton(context)
    }
    var onCover = onPhoto
        set(value) {
            if (field == value) return
            field = value
            view.background = if (value) coverButton(view.context) else view.context.ripple(true)
            tint()
        }

    private fun tint() {
        view.setColorFilter(view.context.getColor(when {
            view.isSelected && onCover -> android.R.color.holo_orange_light
            onCover -> R.color.mv_photo
            view.isSelected -> R.color.mv_accent
            else -> R.color.mv_muted
        }))
    }

    fun bind(title: String, saved: Boolean, enabled: Boolean) {
        view.contentDescription = (if (saved) "取消星标" else "星标") + title
        view.isSelected = saved
        view.isEnabled = enabled
        view.setImageResource(if (saved) R.drawable.ic_journal_star_on else R.drawable.ic_journal_star)
        tint()
        view.alpha = if (enabled) 1f else Size.DISABLED_ALPHA
    }
}
