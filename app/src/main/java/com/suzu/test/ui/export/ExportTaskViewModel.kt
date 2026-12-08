package com.suzu.test.ui.export

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.resource.exportpkg.PackageExportScope
import com.suzu.test.resource.exportpkg.PackageExportStage
import com.suzu.test.resource.exportpkg.ResourcePackageExportService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ExportTaskState(
    val running: Boolean = false,
    val message: String = "",
    val summary: String = "",
    val progress: Int = 0,
    val total: Int = 100
)

class ExportTaskViewModel(application: Application, private val savedState: SavedStateHandle) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(ExportTaskState(message =
        if (savedState.get<Boolean>("running") == true) "上次导出已中断，请重新导出；原保存位置可能留有未完成的文件" else ""))
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    fun export(uri: Uri, suggestedName: String, categories: List<Long>, scope: PackageExportScope) {
        startExport(uri) {
            val name = queryName(uri) ?: "$suggestedName.zip"
            val packageName = if (name.endsWith(".zip", true)) name.dropLast(4) else name
            val result = ResourcePackageExportService(app, DatabaseProvider.getDatabase(app)).exportToZip(
                uri, packageName, categories, scope
            ) { stage, progress, total ->
                val verb = if (stage == PackageExportStage.PACKING) "准备" else "写入"
                mutableState.update { it.copy(message = "正在$verb: $progress / $total", progress = progress, total = total.coerceAtLeast(1)) }
            }
            unfinished = null
            val warnings = result.manifest.optJSONArray("warnings")?.length() ?: 0
            mutableState.update { it.copy(message = "导出完成：$name",
                summary = "导出 ${result.exportedCount} 张，跳过 ${result.skippedCount} 张" + if (warnings > 0) "，$warnings 个图标未导出" else "") }
        }
    }

    fun exportSeparately(tree: Uri, categoryIds: List<Long>) {
        startExport {
            val database = DatabaseProvider.getDatabase(app)
            val ids = categoryIds.toSet()
            val categories = database.categoryDao().getAllCategories().filter { it.id in ids }
            require(categories.isNotEmpty() && categories.size == ids.size) { "分类夹已变化，请重新选择" }
            val directory = PackageExportDirectory(app.contentResolver, tree)
            val service = ResourcePackageExportService(app, database)
            var skipped = 0
            var warnings = 0
            categories.forEachIndexed { index, category ->
                currentCoroutineContext().ensureActive()
                mutableState.update { it.copy(message = "正在导出 ${index + 1} / ${categories.size}：${category.name}",
                    progress = index, total = categories.size) }
                val target = directory.create(category.name)
                unfinished = target
                val result = service.exportToZip(target, category.name, listOf(category.id), PackageExportScope.CATEGORIES)
                unfinished = null
                completedPackages++
                skipped += result.skippedCount
                warnings += result.manifest.optJSONArray("warnings")?.length() ?: 0
            }
            mutableState.update { it.copy(message = "导出完成：已导出 $completedPackages 个资源包", progress = completedPackages,
                summary = listOfNotNull(
                    "跳过 $skipped 张图片".takeIf { skipped > 0 },
                    "$warnings 个图标未导出".takeIf { warnings > 0 }
                ).joinToString("，")) }
        }
    }

    private class ExportWork(var unfinished: Uri?, var completedPackages: Int = 0)

    private fun startExport(uri: Uri? = null, work: suspend ExportWork.() -> Unit) {
        if (state.value.running) return
        savedState["running"] = true
        mutableState.value = ExportTaskState(running = true, message = "正在准备导出…")
        job = viewModelScope.launch {
            val task = ExportWork(uri)
            try {
                withContext(Dispatchers.IO) { task.work() }
            } catch (e: CancellationException) {
                mutableState.update { it.copy(message = "正在取消并清理未完成文件…") }
                finishInterrupted(task, "导出已取消")
                throw e
            } catch (e: Exception) {
                finishInterrupted(task, "导出失败", e.message ?: "无法写入文件")
            } finally {
                savedState["running"] = false
                mutableState.update { it.copy(running = false) }
            }
        }
    }

    private suspend fun finishInterrupted(task: ExportWork, message: String, error: String? = null) {
        val cleaned = task.unfinished?.let { cleanup(it) } ?: true
        val summary = listOfNotNull(error,
            "已保留 ${task.completedPackages} 个已导出的资源包".takeIf { task.completedPackages > 0 },
            "未能清理未完成文件，请在保存位置手动删除".takeUnless { cleaned }).joinToString("\n")
        mutableState.update { it.copy(message = message, summary = summary) }
    }

    fun cancel() { job?.cancel() }
    suspend fun cancelAndJoin() { job?.cancel(); job?.join() }

    private suspend fun cleanup(uri: Uri): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        try { DocumentsContract.deleteDocument(app.contentResolver, uri) } catch (_: Exception) { false }
    }

    private fun queryName(uri: Uri): String? = try {
        app.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0)?.takeIf(String::isNotBlank) else null
        }
    } catch (_: Exception) { null }
}
