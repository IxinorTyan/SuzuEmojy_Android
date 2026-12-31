package com.suzu.test.ui.library

import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.ui.components.CategoryRows
import kotlinx.coroutines.launch

internal fun FragmentActivity.editKeywords(resource: ResourceEntity, onSaved: (String) -> Unit) {
    val input = EditText(this).apply {
        setText(resource.keywords)
        setSelection(text.length)
        hint = "多个关键词用空格分隔"
        setPadding(40, 30, 40, 30)
    }
    AlertDialog.Builder(this)
        .setTitle("编辑关键词")
        .setMessage("输入关键词（多个词用空格分隔）：")
        .setView(input)
        .setPositiveButton("保存") { _, _ ->
            val dao = DatabaseProvider.getDatabase(this).resourceDao()
            lifecycleScope.launch { onSaved(dao.replaceKeywords(resource.id, input.text.toString())) }
        }
        .setNegativeButton("取消", null)
        .show()
}

internal fun FragmentActivity.editAssignments(resourceId: Long, onEmpty: () -> Unit, onSaved: () -> Unit = {}) {
    val db = DatabaseProvider.getDatabase(this)
    lifecycleScope.launch {
        val groups = db.categoryDao().getAllCategories()
        if (groups.isEmpty()) {
            onEmpty()
            return@launch
        }
        val links = db.resourceCategoryDao()
        val selected = links.getCategoryIdsByResourceId(resourceId).toSet()
        CategoryRows.pickMany(this@editAssignments, lifecycleScope, "归类表情", groups, selected) { chosen ->
            lifecycleScope.launch {
                links.saveAssignments(resourceId, groups, chosen)
                onSaved()
            }
        }
    }
}
