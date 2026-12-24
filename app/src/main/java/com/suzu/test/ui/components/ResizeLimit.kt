package com.suzu.test.ui.components

import android.content.Context
import android.view.inputmethod.EditorInfo
import com.suzu.test.databinding.ViewResizeLimitBinding
import com.suzu.test.resource.ImportSize
import com.suzu.test.resource.clean.ResourceCleaner

internal fun ViewResizeLimitBinding.bindLimit(context: Context, apply: (Int) -> Unit) {
    etMaxSide.setText(ImportSize.read(context).toString())
    btnApplySide.setOnClickListener {
        val limit = etMaxSide.text.toString().toIntOrNull()
        if (limit == null || limit !in 1..ResourceCleaner.MAX_SIDE) {
            etMaxSide.error = "请输入 1–720 之间的整数"
            etMaxSide.requestFocus()
        } else apply(limit)
    }
    etMaxSide.setOnEditorActionListener { _, action, _ ->
        action == EditorInfo.IME_ACTION_DONE && btnApplySide.performClick()
    }
}
