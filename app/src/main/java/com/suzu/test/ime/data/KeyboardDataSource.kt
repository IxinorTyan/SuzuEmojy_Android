package com.suzu.test.ime.data

import android.content.Context
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.ime.ImageItem
import com.suzu.test.log.TestLog
import com.suzu.test.resource.LibraryTabs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class KeyboardDataSource(private val context: Context) {

    companion object {
        private const val MODULE = "KeyboardDataSource"
    }

    private val resourcesDir = File(context.filesDir, "resources").apply {
        if (!exists()) mkdirs()
    }

    suspend fun loadResources(tabKey: String, limit: Int = -1): List<ImageItem> = withContext(Dispatchers.IO) {
        val list = mutableListOf<ImageItem>()
        try {
            val db = DatabaseProvider.getDatabase(context)
            val entities: List<ResourceEntity> = when {
                tabKey == "SEARCH" -> {
                    val query = com.suzu.test.floating.ImeSearchStateHolder.searchQuery.value
                    if (!query.isNullOrBlank()) {
                        val all = LibraryTabs.load(context, db, "ALL")
                        val scope = com.suzu.test.floating.FloatingBallConfig.getSearchBarScope(context)
                        val categoryMap = if (scope != com.suzu.test.floating.FloatingBallConfig.SEARCH_SCOPE_TAG_ONLY) {
                            db.resourceCategoryDao().getAllResourceCategoryNames()
                                .groupBy({ it.resourceId }, { it.categoryName })
                        } else {
                            emptyMap()
                        }
                        com.suzu.test.resource.KeywordUtils.filterAndSort(
                            resources = all,
                            query = query,
                            categoryMap = categoryMap,
                            searchScope = scope
                        )
                    } else {
                        emptyList()
                    }
                }
                else -> LibraryTabs.load(context, db, tabKey, limit)
            }

            for (entity in entities) {
                val file = File(resourcesDir, entity.filename)
                if (file.exists()) {
                    val mime = if (entity.isAnimated) "image/gif" else "image/png"
                    list.add(
                        ImageItem.SuzuResource(
                            id = entity.id,
                            file = file,
                            format = entity.format,
                            isAnimated = entity.isAnimated,
                            displayName = entity.filename,
                            mimeType = mime
                        )
                    )
                }
            }
            TestLog.i(MODULE, "loadResources: tabKey=$tabKey, 加载到 ${list.size} 张表情")
        } catch (e: Exception) {
            TestLog.e(MODULE, "loadResources 异常: ${e.message}", e)
        }
        list
    }
}
