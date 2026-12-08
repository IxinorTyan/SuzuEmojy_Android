package com.suzu.test

import com.suzu.test.resource.exportpkg.PackageExportProgress
import com.suzu.test.resource.exportpkg.PackageExportStage
import com.suzu.test.ui.export.ExportPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportProgressTest {
    @Test fun currentFolderAndImagesAdvanceWithoutResettingAcrossPacks() {
        val first = ExportPosition(0, 2, "猫猫")
        val empty = ExportPosition(1, 2, "空分类夹")
        val checked = first.display(PackageExportProgress(PackageExportStage.PACKING, 1, 2, "a.png"))
        val written = first.display(PackageExportProgress(PackageExportStage.WRITING, 1, 2, "a.png"))
        val reports = listOf(
            first.reading(), checked, first.display(PackageExportProgress(PackageExportStage.CATALOG)),
            written, first.display(PackageExportProgress(PackageExportStage.FINALIZING)),
            empty.reading(), empty.display(PackageExportProgress(PackageExportStage.CATALOG)),
            empty.display(PackageExportProgress(PackageExportStage.FINALIZING))
        )
        assertEquals("资源包 1/2：猫猫\n已检查 1/2 张表情\na.png", checked.message)
        assertEquals("资源包 1/2：猫猫\n已写入 1/2 张表情\na.png", written.message)
        assertEquals("资源包 2/2：空分类夹\n正在完成并保存资源包…", reports.last().message)
        assertTrue(reports.all { it.total == 2_000 && it.current < it.total })
        assertTrue(reports.zipWithNext().all { (before, after) -> before.current < after.current })
    }
}
