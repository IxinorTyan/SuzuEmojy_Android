package com.suzu.test.ui.export

import com.suzu.test.resource.exportpkg.PackageExportProgress
import com.suzu.test.resource.exportpkg.PackageExportStage

internal const val PACKAGE_PROGRESS_UNITS = 1_000
private const val WRITING_START = 500
private const val SAVING_START = 950

internal data class ExportProgress(val message: String, val current: Int, val total: Int)

internal data class ExportPosition(val index: Int = 0, val count: Int = 1, val categoryName: String? = null) {
    fun reading() = display("正在读取分类夹和表情列表…", 0)

    fun display(update: PackageExportProgress): ExportProgress = when (update.stage) {
        PackageExportStage.PACKING -> display("已检查 ${update.completed}/${update.total} 张表情\n${update.filename}",
            (update.completed.toLong() * WRITING_START / update.total).toInt())
        PackageExportStage.CATALOG -> display("正在整理清单和图标…", WRITING_START)
        PackageExportStage.WRITING -> display("已写入 ${update.completed}/${update.total} 张表情\n${update.filename}",
            WRITING_START + (update.completed.toLong() * (SAVING_START - WRITING_START) / update.total).toInt())
        PackageExportStage.FINALIZING -> display("正在完成并保存资源包…", SAVING_START)
    }

    private fun display(detail: String, units: Int) = ExportProgress(
        message = if (categoryName == null) detail else "资源包 ${index + 1}/$count：$categoryName\n$detail",
        current = index * PACKAGE_PROGRESS_UNITS + units,
        total = count * PACKAGE_PROGRESS_UNITS
    )
}
