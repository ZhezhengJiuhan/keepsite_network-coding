package io.github.youxiangyu.keepsite

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager

/** One full-width, scrollable row. Keep its edit field and listeners when recycling the wrapper. */
internal class JournalHeaderAdapter(private val header: View) : RecyclerView.Adapter<JournalHeaderAdapter.Holder>() {
    class Holder(val frame: FrameLayout) : RecyclerView.ViewHolder(frame)

    override fun getItemCount() = 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(FrameLayout(parent.context).apply {
            layoutParams = StaggeredGridLayoutManager.LayoutParams(-1, -2).apply { isFullSpan = true }
        })

    override fun onBindViewHolder(holder: Holder, position: Int) {
        if (header.parent !== holder.frame) {
            (header.parent as? ViewGroup)?.removeView(header)
            holder.frame.addView(header, FrameLayout.LayoutParams(-1, -2))
        }
    }
}
