package com.suzu.test.ui.library

import android.content.Context
import android.content.DialogInterface
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.suzu.test.R
import com.suzu.test.db.CategoryIconResolver
import com.suzu.test.db.CategoryIconResult
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.log.TestLog
import com.suzu.test.ui.components.CategoryRows
import com.suzu.test.ui.components.SuzuAction
import com.suzu.test.ui.components.SuzuActionMenu
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

import com.suzu.test.resource.delete.ResourceDeleteHelper
import com.suzu.test.resource.export.ResourceExportHelper

class CategoryDialogHelper(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onEnterSortingMode: (() -> Unit)? = null,
    private val onReorderCategories: (() -> Unit)? = null
) {

    fun showCategoryMenuDialog(category: CategoryEntity, categories: List<CategoryEntity>, onDeleteSuccess: () -> Unit) {
        SuzuActionMenu.show(context, category.name, listOf(
            SuzuAction("reorder", "调整分类夹顺序", R.drawable.ic_reorder_24) { onReorderCategories?.invoke() },
            SuzuAction("sort", "调整图片位置", R.drawable.ic_batch_top) { onEnterSortingMode?.invoke() },
            SuzuAction("icon", "设置文本图标", R.drawable.ic_home_library, newGroup = true) { showSetTextIconDialog(category) },
            SuzuAction("rename", "重命名", R.drawable.ic_edit_24) { showRenameCategoryDialog(category) },
            SuzuAction("export", "导出分类夹", R.drawable.ic_export_simple) { exportCategoryResources(category) },
            SuzuAction("delete", "删除", R.drawable.ic_batch_delete, destructive = true) { showDeleteCategoryDialog(category, onDeleteSuccess) },
            SuzuAction("delete-many", "批量删除分类夹", R.drawable.ic_select_multiple_24, destructive = true) { showBatchDeleteDialog(categories) }
        ))
    }

    private fun showBatchDeleteDialog(categories: List<CategoryEntity>) {
        val title = "批量删除分类夹"
        CategoryRows.pickMany(context, scope, title, categories, positive = "继续", requireSelection = true) { ids ->
            val selected = categories.filter { it.id in ids }
            AlertDialog.Builder(context)
                .setTitle(title)
                .setMessage("确定删除选中的 ${selected.size} 个分类夹吗？只删除分类夹，保留表情原图。")
                .setPositiveButton("删除") { _, _ ->
                    scope.launch {
                        try {
                            val count = withContext(Dispatchers.IO) {
                                DatabaseProvider.getDatabase(context).categoryDao().deleteCategories(selected)
                            }
                            Toast.makeText(context, "已删除 $count 个分类夹", Toast.LENGTH_SHORT).show()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            TestLog.e("CategoryDialogHelper", "批量删除分类夹失败: ${e.message}", e)
                            Toast.makeText(context, "分类夹删除失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun exportCategoryResources(category: CategoryEntity) {
        scope.launch {
            val resources = withContext(Dispatchers.IO) {
                val db = DatabaseProvider.getDatabase(context)
                db.resourceCategoryDao().getResourcesForCategoryList(category.id)
            }
            ResourceExportHelper.exportResources(
                context = context,
                scope = scope,
                resources = resources,
                subFolder = category.name
            )
        }
    }

    private fun showSetTextIconDialog(category: CategoryEntity) {
        val currentText = when (val res = CategoryIconResolver.resolve(category.iconPath)) {
            is CategoryIconResult.Text -> res.content
            else -> ""
        }
        val editText = EditText(context).apply {
            hint = "输入文字或 emoji (留空恢复默认)"
            setText(currentText)
            setSingleLine()
        }
        AlertDialog.Builder(context)
            .setTitle("设置文本图标")
            .setView(editText)
            .setPositiveButton("保存") { _, _ ->
                val input = editText.text.toString().trim()
                val newIconPath = if (input.isEmpty()) null else "text:$input"
                updateCategoryIcon(category, newIconPath)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun updateCategoryIcon(category: CategoryEntity, newIconPath: String?) {
        scope.launch {
            withContext(Dispatchers.IO) {
                val db = DatabaseProvider.getDatabase(context)
                db.categoryDao().updateCategory(category.copy(iconPath = newIconPath))
            }
        }
    }

    private fun showRenameCategoryDialog(category: CategoryEntity) {
        val container = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(50, 20, 50, 10)
        }
        val editText = EditText(context).apply {
            hint = "输入新名称"
            setText(category.name)
            setSingleLine()
        }
        val tvError = TextView(context).apply {
            setTextColor(context.getColor(R.color.ui_danger))
            textSize = 12f
            visibility = View.GONE
            setPadding(8, 4, 8, 0)
        }
        container.addView(editText)
        container.addView(tvError)

        val dialog = AlertDialog.Builder(context)
            .setTitle("重命名分类夹")
            .setView(container)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            val saveBtn = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            saveBtn.setOnClickListener {
                val name = editText.text.toString().trim()
                tvError.visibility = View.GONE

                if (name.isEmpty()) {
                    tvError.text = "分类夹名称不能为空"
                    tvError.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (name == "全部") {
                    tvError.text = "不能使用系统预留名称「全部」"
                    tvError.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (name == category.name) {
                    dialog.dismiss()
                    return@setOnClickListener
                }

                scope.launch {
                    val db = DatabaseProvider.getDatabase(context)
                    val existing = withContext(Dispatchers.IO) {
                        db.categoryDao().getCategoryByName(name)
                    }
                    if (existing != null && existing.id != category.id) {
                        tvError.text = "已存在同名分类夹「$name」"
                        tvError.visibility = View.VISIBLE
                        return@launch
                    }

                    val success = withContext(Dispatchers.IO) {
                        try {
                            db.categoryDao().updateCategory(category.copy(name = name))
                            true
                        } catch (e: Exception) {
                            TestLog.e("CategoryDialogHelper", "重命名分类夹失败: ${e.message}", e)
                            false
                        }
                    }
                    if (success) {
                        dialog.dismiss()
                    } else {
                        tvError.text = "重命名失败，名称可能已存在"
                        tvError.visibility = View.VISIBLE
                    }
                }
            }
        }
        dialog.show()
    }

    fun showCreateCategoryDialog() {
        val container = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(50, 20, 50, 10)
        }
        val editText = EditText(context).apply {
            hint = "请输入分类夹名称"
            setSingleLine()
        }
        val tvError = TextView(context).apply {
            setTextColor(context.getColor(R.color.ui_danger))
            textSize = 12f
            visibility = View.GONE
            setPadding(8, 4, 8, 0)
        }
        container.addView(editText)
        container.addView(tvError)

        val dialog = AlertDialog.Builder(context)
            .setTitle("新建分类夹")
            .setView(container)
            .setPositiveButton("创建", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            val createBtn = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            createBtn.setOnClickListener {
                val name = editText.text.toString().trim()
                tvError.visibility = View.GONE

                if (name.isEmpty()) {
                    tvError.text = "分类夹名称不能为空"
                    tvError.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (name == "全部") {
                    tvError.text = "不能使用系统预留名称「全部」"
                    tvError.visibility = View.VISIBLE
                    return@setOnClickListener
                }

                scope.launch {
                    val db = DatabaseProvider.getDatabase(context)
                    val existing = withContext(Dispatchers.IO) {
                        db.categoryDao().getCategoryByName(name)
                    }
                    if (existing != null) {
                        tvError.text = "已存在同名分类夹「$name」"
                        tvError.visibility = View.VISIBLE
                        return@launch
                    }

                    val success = withContext(Dispatchers.IO) {
                        try {
                            val maxSort = db.categoryDao().getMaxSortOrder() ?: 0
                            db.categoryDao().insertCategory(CategoryEntity(name = name, sortOrder = maxSort + 1))
                            true
                        } catch (e: Exception) {
                            TestLog.e("CategoryDialogHelper", "新建分类夹失败: ${e.message}", e)
                            false
                        }
                    }
                    if (success) {
                        dialog.dismiss()
                    } else {
                        tvError.text = "创建失败，分类夹名称已存在"
                        tvError.visibility = View.VISIBLE
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showDeleteCategoryDialog(category: CategoryEntity, onDeleteSuccess: () -> Unit) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 20, 60, 10)
        }
        val tvMessage = TextView(context).apply {
            text = "确定删除分类夹「${category.name}」吗？"
            textSize = 15f
            setTextColor(context.getColor(R.color.ui_ink))
        }
        val cbDeleteImages = CheckBox(context).apply {
            text = "同时彻底删除该分类夹下的所有图片（资源库内文件，不可恢复）"
            textSize = 14f
            isChecked = false
            setPadding(8, 20, 8, 10)
        }
        container.addView(tvMessage)
        container.addView(cbDeleteImages)

        AlertDialog.Builder(context)
            .setTitle("删除分类夹")
            .setView(container)
            .setPositiveButton("删除") { _, _ ->
                val shouldDeleteImages = cbDeleteImages.isChecked
                scope.launch {
                    val db = DatabaseProvider.getDatabase(context)
                    if (shouldDeleteImages) {
                        val resources = withContext(Dispatchers.IO) {
                            db.resourceCategoryDao().getResourcesForCategoryList(category.id)
                        }
                        ResourceDeleteHelper.deleteResources(
                            context = context,
                            scope = scope,
                            database = db,
                            resources = resources,
                            title = "删除分类夹图片"
                        ) { result ->
                            if (result.isCancelled || result.failedCount > 0) {
                                val status = if (result.isCancelled) "已取消删除" else "图片删除失败"
                                Toast.makeText(context, "$status，分类夹未删除", Toast.LENGTH_SHORT).show()
                                return@deleteResources
                            }

                            scope.launch {
                                val success = withContext(Dispatchers.IO) {
                                    try {
                                        db.categoryDao().deleteCategory(category)
                                        true
                                    } catch (e: Exception) {
                                        TestLog.e("CategoryDialogHelper", "删除分类夹异常: ${e.message}", e)
                                        false
                                    }
                                }
                                if (success) {
                                    TestLog.i(
                                        "CategoryDialogHelper",
                                        "已连同分类夹「${category.name}」删除 ${result.deletedCount} 张图片"
                                    )
                                    onDeleteSuccess()
                                } else {
                                    Toast.makeText(context, "分类夹删除失败", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    } else {
                        val success = withContext(Dispatchers.IO) {
                            try {
                                db.categoryDao().deleteCategory(category)
                                true
                            } catch (e: Exception) {
                                TestLog.e("CategoryDialogHelper", "删除分类夹异常: ${e.message}", e)
                                false
                            }
                        }
                        if (success) {
                            TestLog.i("CategoryDialogHelper", "已删除分类夹「${category.name}」(保留原图)")
                            onDeleteSuccess()
                        } else {
                            Toast.makeText(context, "分类夹删除失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
