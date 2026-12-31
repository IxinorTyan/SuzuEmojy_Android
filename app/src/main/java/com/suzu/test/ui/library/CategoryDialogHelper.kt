package com.suzu.test.ui.library

import android.content.Context
import android.content.DialogInterface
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
import com.suzu.test.db.dao.CategoryDao.NameResult
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.log.TestLog
import com.suzu.test.ui.components.CategoryRows
import com.suzu.test.ui.components.SuzuAction
import com.suzu.test.ui.components.SuzuActionMenu
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

import com.suzu.test.resource.delete.ResourceDeleteHelper
import com.suzu.test.resource.export.ResourceExportHelper

class CategoryDialogHelper(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onEnterSortingMode: (() -> Unit)? = null,
    private val onReorderCategories: (() -> Unit)? = null
) {
    private val database by lazy { DatabaseProvider.getDatabase(context) }

    fun showCategoryMenuDialog(category: CategoryEntity, categories: List<CategoryEntity>, onDeleteSuccess: () -> Unit) {
        SuzuActionMenu.show(context, category.name, listOf(
            SuzuAction("reorder", "调整分组顺序", R.drawable.ic_reorder_24) { onReorderCategories?.invoke() },
            SuzuAction("sort", "调整图片位置", R.drawable.ic_batch_top) { onEnterSortingMode?.invoke() },
            SuzuAction("icon", "设置文本图标", R.drawable.ic_home_library, newGroup = true) { showSetTextIconDialog(category) },
            SuzuAction("rename", "重命名", R.drawable.ic_edit_24) { showNameDialog(category) },
            SuzuAction("export", "导出分组", R.drawable.ic_export_simple) { exportCategoryResources(category) },
            SuzuAction("delete", "删除", R.drawable.ic_batch_delete, destructive = true) { showDeleteCategoryDialog(category, onDeleteSuccess) },
            SuzuAction("delete-many", "批量删除分组", R.drawable.ic_select_multiple_24, destructive = true) { showBatchDeleteDialog(categories) }
        ))
    }

    private fun showBatchDeleteDialog(categories: List<CategoryEntity>) {
        val title = "批量删除分组"
        CategoryRows.pickMany(context, scope, title, categories, positive = "继续", requireSelection = true) { ids ->
            val selected = categories.filter { it.id in ids }
            AlertDialog.Builder(context)
                .setTitle(title)
                .setMessage("确定删除选中的 ${selected.size} 个分组吗？只删除分组，保留表情原图。")
                .setPositiveButton("删除") { _, _ ->
                    scope.launch {
                        try {
                            val count = database.categoryDao().deleteCategories(selected)
                            Toast.makeText(context, "已删除 $count 个分组", Toast.LENGTH_SHORT).show()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            TestLog.e("CategoryDialogHelper", "批量删除分组失败: ${e.message}", e)
                            Toast.makeText(context, "分组删除失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun exportCategoryResources(category: CategoryEntity) {
        scope.launch {
            val resources = database.resourceCategoryDao().getResourcesForCategoryList(category.id)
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
                scope.launch { database.categoryDao().setIcon(category.id, newIconPath) }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun showCreateCategoryDialog() = showNameDialog(null)

    private fun showNameDialog(category: CategoryEntity?) {
        val creating = category == null
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 20, 50, 10)
        }
        val editText = EditText(context).apply {
            hint = if (creating) "请输入分组名称" else "输入新名称"
            if (category != null) setText(category.name)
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

        fun showError(message: String) {
            tvError.text = message
            tvError.visibility = View.VISIBLE
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle(if (creating) "新建分组" else "重命名分组")
            .setView(container)
            .setPositiveButton(if (creating) "创建" else "保存", null)
            .setNegativeButton("取消", null)
            .show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val name = editText.text.toString().trim()
            when {
                name.isEmpty() -> showError("分组名称不能为空")
                name == "全部" -> showError("不能使用系统预留名称「全部」")
                name == category?.name -> dialog.dismiss()
                else -> scope.launch {
                    val result = try {
                        database.categoryDao().saveName(category?.id, name)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        TestLog.e("CategoryDialogHelper", "保存分组名称失败: ${e.message}", e)
                        showError(if (creating) "创建失败，分组名称已存在" else "重命名失败，名称可能已存在")
                        return@launch
                    }
                    when (result) {
                        NameResult.SAVED -> dialog.dismiss()
                        NameResult.DUPLICATE -> showError("已存在同名分组「$name」")
                        NameResult.MISSING -> showError("重命名失败，名称可能已存在")
                    }
                }
            }
        }
    }

    private fun deleteGroup(category: CategoryEntity, onDeleteSuccess: () -> Unit) {
        scope.launch {
            try {
                database.categoryDao().deleteCategory(category)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TestLog.e("CategoryDialogHelper", "删除分组异常: ${e.message}", e)
                Toast.makeText(context, "分组删除失败", Toast.LENGTH_SHORT).show()
                return@launch
            }
            onDeleteSuccess()
        }
    }

    private fun showDeleteCategoryDialog(category: CategoryEntity, onDeleteSuccess: () -> Unit) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 20, 60, 10)
        }
        val tvMessage = TextView(context).apply {
            text = "确定删除分组「${category.name}」吗？"
            textSize = 15f
            setTextColor(context.getColor(R.color.ui_ink))
        }
        val cbDeleteImages = CheckBox(context).apply {
            text = "同时彻底删除仅属于该分组的图片（资源库内文件，不可恢复）"
            textSize = 14f
            isChecked = false
            setPadding(8, 20, 8, 10)
        }
        container.addView(tvMessage)
        container.addView(cbDeleteImages)

        AlertDialog.Builder(context)
            .setTitle("删除分组")
            .setView(container)
            .setPositiveButton("删除") { _, _ ->
                if (!cbDeleteImages.isChecked) {
                    deleteGroup(category, onDeleteSuccess)
                } else scope.launch {
                    val resources = database.resourceCategoryDao().getResourcesForCategoryList(category.id)
                    ResourceDeleteHelper.deleteResources(
                        context, scope, database, resources, title = "删除分组图片", deletingCategoryId = category.id
                    ) { result ->
                        if (result.isCancelled || result.failedCount > 0) {
                            val status = if (result.isCancelled) "已取消删除" else "图片删除失败"
                            Toast.makeText(context, "$status，分组未删除", Toast.LENGTH_SHORT).show()
                        } else {
                            deleteGroup(category, onDeleteSuccess)
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
