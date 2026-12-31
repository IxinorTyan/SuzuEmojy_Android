package com.suzu.test.resource.delete

import androidx.room.withTransaction
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.log.TestLog
import com.suzu.test.resource.ImportIdentityIndex
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

internal class ResourceDeletion(private val db: SuzuDatabase, private val directory: File) {
    data class Result(val deletedCount: Int, val failedCount: Int)

    // Once a batch begins, finish file cleanup even if the progress dialog goes away.
    suspend fun deleteBatch(ids: List<Long>, deletingCategoryId: Long?): Result = withContext(NonCancellable) {
        val removed = db.withTransaction {
            val dao = db.resourceDao()
            // The group picker may be stale. Check membership in the same transaction as removal.
            val rows = if (deletingCategoryId == null) dao.getResourcesByIds(ids)
                else dao.exclusiveMembers(deletingCategoryId, ids)
            if (rows.isNotEmpty()) dao.deleteByIds(rows.map { it.id })
            rows
        }

        ImportIdentityIndex.invalidate(directory, removed.map { it.filename })
        val failed = removed.count { row ->
            val file = File(directory, row.filename)
            val failure = file.exists() && !file.delete()
            if (failure) TestLog.w("ResourceDeletion", "删除物理文件失败: ${file.absolutePath}")
            failure
        }
        val missing = if (deletingCategoryId == null) ids.size - removed.size else 0
        Result(removed.size, missing + failed)
    }
}
