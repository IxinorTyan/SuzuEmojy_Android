package com.suzu.test.ui.components

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.bumptech.glide.Glide
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.suzu.test.R
import com.suzu.test.databinding.ViewSuzuSheetBinding

/** Shared shell for app action menus and share targets. No business or preference access. */
internal class SuzuSheetDialog(context: Context, title: CharSequence, preview: Any? = null) :
    BottomSheetDialog(context, R.style.ThemeOverlay_Suzu_Sheet) {
    private val binding = ViewSuzuSheetBinding.inflate(LayoutInflater.from(context))

    init {
        setContentView(binding.root)
        binding.sheetTitle.text = title
        binding.sheetPreview.isVisible = preview != null
        if (preview != null) Glide.with(context).asBitmap().load(preview).into(binding.sheetPreview)
        binding.btnCancel.setOnClickListener { dismiss() }
        val bottom = binding.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bottom + bars.bottom)
            insets
        }
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true
        behavior.setShouldRemoveExpandedCorners(false)
        setOnShowListener {
            findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { sheet ->
                val params = sheet.layoutParams
                params.width = minOf(context.resources.displayMetrics.widthPixels, dp(560))
                sheet.layoutParams = params
            }
            ViewCompat.requestApplyInsets(binding.root)
        }
    }

    fun setBody(view: View) {
        binding.sheetBody.removeAllViews()
        binding.sheetBody.addView(view, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
