package com.suzu.test.ime.ui

import android.content.Context
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import com.suzu.test.databinding.ViewImeKeyboardBinding
import com.suzu.test.ime.config.KeyboardConfig

/** Shared geometry for the live IME and the settings preview. Grid height excludes the header. */
internal object KeyboardLayoutApplier {
    fun apply(context: Context, binding: ViewImeKeyboardBinding) {
        val density = context.resources.displayMetrics.density
        val size = (KeyboardConfig.getTabIconSizeDp(context) * density).toInt()
        val padding = (8 * density).toInt()
        binding.flGridContainer.layoutParams = binding.flGridContainer.layoutParams.apply {
            height = (KeyboardConfig.getGridHeightDp(context) * density).toInt()
        }
        binding.llTabHeaderBar.layoutParams = binding.llTabHeaderBar.layoutParams.apply { height = size }
        fun configure(button: ImageButton, visible: Boolean) {
            button.visibility = if (visible) View.VISIBLE else View.GONE
            button.layoutParams = button.layoutParams.apply { width = size; height = size }
            button.minimumWidth = 0
            button.minimumHeight = 0
            button.setPadding(padding, padding, padding, padding)
            button.scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        configure(binding.btnTabDropdown, KeyboardConfig.isTabDropdownEnabled(context))
        binding.btnTabDropdown.setImageResource(KeyboardConfig.getDropdownIconRes(context))
        if (!KeyboardConfig.isTabDropdownEnabled(context)) binding.svImeTabDropdown.visibility = View.GONE
        configure(binding.btnExit, KeyboardConfig.isExitButtonEnabled(context))
        val header = binding.llTabHeaderBar
        val dropdown = binding.btnTabDropdown
        val index = if (KeyboardConfig.getDropdownPosition(context) == KeyboardConfig.DROPDOWN_POSITION_RIGHT) {
            header.childCount - 2
        } else 0
        if (header.indexOfChild(dropdown) != index) {
            header.removeView(dropdown)
            header.addView(dropdown, index)
        }
    }
}
