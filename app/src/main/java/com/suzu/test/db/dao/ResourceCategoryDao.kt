package com.suzu.test.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.db.entity.ResourceCategoryEntity
import com.suzu.test.db.entity.ResourceEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ResourceCategoryDao {

    @Query("SELECT * FROM resource_categories ORDER BY category_id, sort_order, added_at DESC, resource_id")
    suspend fun getAllRelationsForSync(): List<ResourceCategoryEntity>

    @Query("""
        SELECT r.* FROM resources r
        INNER JOIN resource_categories rc ON r.id = rc.resource_id
        WHERE rc.category_id = :categoryId
        ORDER BY r.sort_order ASC, r.id DESC LIMIT :limit
    """)
    suspend fun getThumbnailPreloadResources(categoryId: Long, limit: Int): List<ResourceEntity>

    @Query("""
        SELECT r.* FROM resources r
        INNER JOIN resource_categories rc ON r.id = rc.resource_id
        WHERE rc.category_id = :categoryId
        ORDER BY r.sort_order ASC, r.id DESC
    """)
    fun getResourcesForCategory(categoryId: Long): Flow<List<ResourceEntity>>

    @Query("""
        SELECT r.* FROM resources r
        INNER JOIN resource_categories rc ON r.id = rc.resource_id
        WHERE rc.category_id = :categoryId
        ORDER BY r.sort_order ASC, r.id DESC
    """)
    suspend fun getResourcesForCategoryList(categoryId: Long): List<ResourceEntity>

    @Query("""
        SELECT c.* FROM categories c
        INNER JOIN resource_categories rc ON c.id = rc.category_id
        WHERE rc.resource_id = :resourceId
        ORDER BY c.sort_order ASC, c.id ASC
    """)
    suspend fun getCategoriesForResource(resourceId: Long): List<CategoryEntity>

    @Query("""
        SELECT rc.resource_id AS resource_id, c.name AS category_name
        FROM resource_categories rc
        INNER JOIN categories c ON rc.category_id = c.id
    """)
    suspend fun getAllResourceCategoryNames(): List<ResourceCategoryName>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addResourceToCategory(relation: ResourceCategoryEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRelations(relations: List<ResourceCategoryEntity>): List<Long>

    @Query("DELETE FROM resource_categories WHERE resource_id = :resourceId AND category_id = :categoryId")
    suspend fun removeResourceFromCategory(resourceId: Long, categoryId: Long)

    @Query("DELETE FROM resource_categories WHERE category_id = :categoryId AND resource_id IN (:resourceIds)")
    suspend fun removeResourcesFromCategoryBatch(categoryId: Long, resourceIds: List<Long>): Int

    @Query("DELETE FROM resource_categories WHERE category_id = :categoryId")
    suspend fun clearCategoryResources(categoryId: Long)

    @Query("SELECT category_id FROM resource_categories WHERE resource_id = :resourceId")
    suspend fun getCategoryIdsByResourceId(resourceId: Long): List<Long>

    @Query("SELECT MIN(sort_order) FROM resource_categories WHERE category_id = :categoryId")
    suspend fun getMinSortOrderForCategory(categoryId: Long): Int?

    @Query("SELECT MAX(sort_order) FROM resource_categories WHERE category_id = :categoryId")
    suspend fun getMaxSortOrderForCategory(categoryId: Long): Int?

    @Transaction
    suspend fun saveAssignments(resourceId: Long, displayed: List<CategoryEntity>, chosen: Set<Long>) {
        val current = getCategoryIdsByResourceId(resourceId).toSet()
        // Only edit groups offered by this picker. An import can add others while it is open.
        for (category in displayed) {
            val id = category.id
            if (id in chosen && id !in current) addResourcesToCategoryBatch(listOf(resourceId), id)
            else if (id !in chosen && id in current) removeResourceFromCategory(resourceId, id)
        }
    }

    @Transaction
    suspend fun addResourcesToCategoryBatch(resourceIds: List<Long>, categoryId: Long): Int {
        if (resourceIds.isEmpty()) return 0
        val minSort = getMinSortOrderForCategory(categoryId) ?: 0
        val now = System.currentTimeMillis()
        // Display follows resources.sort_order. Keep existing links (including added_at) intact.
        val links = resourceIds.mapIndexed { index, id ->
            ResourceCategoryEntity(id, categoryId, minSort - index - 1, now)
        }
        return insertRelations(links).count { it != -1L }
    }
}

data class ResourceCategoryName(
    @androidx.room.ColumnInfo(name = "resource_id") val resourceId: Long,
    @androidx.room.ColumnInfo(name = "category_name") val categoryName: String
)
