package com.suzu.test.ui.components

import android.content.Context
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import androidx.core.widget.NestedScrollView
import com.google.android.material.card.MaterialCardView
import com.suzu.test.R
import com.suzu.test.databinding.ItemSuzuActionBinding

internal data class SuzuAction(
    val id: String,
    val label: String,
    val icon: Int,
    val destructive: Boolean = false,
    val newGroup: Boolean = false,
    val onLongClick: (() -> String)? = null,
    val onClick: () -> Unit
)

/** Typed actions share one themed menu; labels are presentation, never routing keys. */
internal object SuzuActionMenu {
    fun show(context: Context, title: CharSequence, actions: List<SuzuAction>, preview: Any? = null): SuzuSheetDialog {
        val dialog = SuzuSheetDialog(context, title, preview)
        val inflater = LayoutInflater.from(dialog.context)
        fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
        val rows = LinearLayout(dialog.context).apply { orientation = LinearLayout.VERTICAL }
        var group: LinearLayout? = null
        actions.forEachIndexed { index, action ->
            if (index == 0 || action.newGroup || action.destructive != actions[index - 1].destructive) {
                group = LinearLayout(dialog.context).apply { orientation = LinearLayout.VERTICAL }
                val card = MaterialCardView(dialog.context).apply {
                    radius = dp(14).toFloat()
                    cardElevation = 0f
                    strokeWidth = dp(1)
                    strokeColor = context.getColor(R.color.ui_outline)
                    setCardBackgroundColor(context.getColor(R.color.ui_surface))
                    addView(group)
                }
                rows.addView(card, LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = if (index == 0) 0 else dp(10)
                })
            } else {
                group!!.addView(View(dialog.context).apply {
                    setBackgroundColor(context.getColor(R.color.ui_outline))
                }, LinearLayout.LayoutParams(-1, dp(1)).apply { marginStart = dp(52) })
            }
            val row = ItemSuzuActionBinding.inflate(inflater, group, false)
            val color = context.getColor(if (action.destructive) R.color.ui_danger else R.color.ui_ink)
            row.actionIcon.setImageResource(action.icon)
            row.actionIcon.imageTintList = ColorStateList.valueOf(color)
            row.actionLabel.setTextColor(color)
            row.actionLabel.text = action.label
            row.root.tag = "suzu-action:${action.id}"
            row.root.setOnClickListener {
                dialog.dismiss()
                action.onClick()
            }
            action.onLongClick?.let { longClick ->
                row.root.setOnLongClickListener {
                    row.actionLabel.text = longClick()
                    true
                }
            }
            group!!.addView(row.root)
        }
        val scroll = NestedScrollView(dialog.context).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(rows)
        }
        dialog.setBody(scroll)
        // Measure the actual rows, including wrapping text and font scale, before capping scrolling.
        val width = minOf(context.resources.displayMetrics.widthPixels, dp(560)) - dp(40)
        rows.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        scroll.layoutParams.height = minOf(rows.measuredHeight,
            (context.resources.displayMetrics.heightPixels * 0.65f).toInt())
        dialog.show()
        return dialog
    }
}
