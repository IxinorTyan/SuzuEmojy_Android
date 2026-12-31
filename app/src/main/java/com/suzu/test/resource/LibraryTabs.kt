package com.suzu.test.resource

import android.content.Context
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.ResourceEntity

/** One-shot page reads shared by the keyboard, overlay and neighbouring thumbnails. */
internal object LibraryTabs {
    const val RECENT_LIMIT_KEY = "recent_history_limit"

    fun recentLimit(context: Context) = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        .getInt(RECENT_LIMIT_KEY, 40).coerceIn(1, 100)

    suspend fun load(context: Context, db: SuzuDatabase, key: String, limit: Int = -1): List<ResourceEntity> = when (key) {
        "ALL" -> db.resourceDao().getAllResourcesOrderedList(limit)
        "RECENT" -> {
            val max = recentLimit(context)
            db.resourceDao().getRecentResources(if (limit < 0) max else minOf(max, limit))
        }
        else -> key.removePrefix("cat:").toLongOrNull()?.let {
            db.resourceCategoryDao().getResourcesForCategoryList(it, limit)
        }.orEmpty()
    }
}
