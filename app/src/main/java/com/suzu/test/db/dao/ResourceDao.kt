package com.suzu.test.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.KeywordUtils
import kotlinx.coroutines.flow.Flow

@Dao
interface ResourceDao {

    @Query("SELECT * FROM resources ORDER BY sort_order ASC, id DESC LIMIT :limit")
    suspend fun getThumbnailPreloadResources(limit: Int): List<ResourceEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(resource: ResourceEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrReplace(resource: ResourceEntity): Long

    @Update
    suspend fun update(resource: ResourceEntity)

    @Delete
    suspend fun delete(resource: ResourceEntity)

    @Query("DELETE FROM resources WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT * FROM resources WHERE id = :id")
    suspend fun getById(id: Long): ResourceEntity?

    @Query("SELECT * FROM resources WHERE filename = :filename")
    suspend fun getByFilename(filename: String): ResourceEntity?

    @Query("SELECT * FROM resources WHERE sync_key = :syncKey")
    suspend fun getBySyncKey(syncKey: String): ResourceEntity?

    @Query("SELECT * FROM resources WHERE pixel_md5 = :pixelMd5")
    suspend fun getByPixelMd5(pixelMd5: String): ResourceEntity?

    @Query("""SELECT r.* FROM resources r WHERE r.pixel_md5 = :pixelMd5
        AND EXISTS (SELECT 1 FROM lan_sync_state s WHERE s.`key` = :prefix || r.id)
        ORDER BY r.id LIMIT 1""")
    suspend fun getResizedWithWireKey(prefix: String, pixelMd5: String): ResourceEntity?

    @Query("""SELECT r.* FROM lan_sync_state s JOIN resources r
        ON r.id = CAST(substr(s.`key`, length(:prefix) + 1) AS INTEGER)
        WHERE s.`key` GLOB :prefix || '*' AND r.file_md5 = :md5 AND r.is_animated = 1
        ORDER BY r.id LIMIT 1""")
    suspend fun getResizedGifWithWireKey(prefix: String, md5: String): ResourceEntity?

    @Query("SELECT * FROM resources WHERE id > :afterId ORDER BY id LIMIT :limit")
    suspend fun getImportIndexBatch(afterId: Long, limit: Int = 64): List<ResourceEntity>

    @Query("SELECT * FROM resources WHERE file_md5 = :fileMd5")
    suspend fun getByFileMd5(fileMd5: String): ResourceEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM resources WHERE width = :width AND height = :height)")
    suspend fun hasDimensions(width: Int, height: Int): Boolean

    @Query("UPDATE resources SET last_used_at = :now, use_count = use_count + 1 WHERE id = :id")
    suspend fun recordUse(id: Long, now: Long)

    @Query("UPDATE resources SET width = :width, height = :height WHERE id = :id AND filename = :filename")
    suspend fun updateDimensions(id: Long, filename: String, width: Int, height: Int)

    @Query("SELECT * FROM resources ORDER BY sort_order ASC, id DESC")
    fun getAllResourcesOrdered(): Flow<List<ResourceEntity>>

    @Query("SELECT * FROM resources ORDER BY sort_order ASC, id DESC")
    suspend fun getAllResourcesOrderedList(): List<ResourceEntity>

    @Query("SELECT id FROM resources ORDER BY sort_order ASC, id DESC")
    suspend fun getOrderedResourceIds(): List<Long>

    @Query("SELECT * FROM resources ORDER BY created_at DESC, id DESC")
    fun getAllResourcesFlow(): Flow<List<ResourceEntity>>

    @Query("SELECT * FROM resources ORDER BY created_at DESC, id DESC")
    suspend fun getAllResources(): List<ResourceEntity>

    @Query("UPDATE resources SET keywords = :keywords WHERE id = :id")
    suspend fun updateKeywords(id: Long, keywords: String)

    @Query("SELECT * FROM resources WHERE id IN (:ids)")
    suspend fun getResourcesByIds(ids: List<Long>): List<ResourceEntity>

    @Query("""
        SELECT r.* FROM resources r
        INNER JOIN resource_categories rc ON rc.resource_id = r.id
        WHERE rc.category_id = :categoryId AND r.id IN (:ids)
          AND NOT EXISTS (SELECT 1 FROM resource_categories other
                          WHERE other.resource_id = r.id AND other.category_id != :categoryId)
    """)
    suspend fun exclusiveMembers(categoryId: Long, ids: List<Long>): List<ResourceEntity>

    @Query("DELETE FROM resources WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>): Int

    suspend fun replaceKeywords(id: Long, raw: String): String {
        val normalized = KeywordUtils.normalize(raw)
        updateKeywords(id, normalized)
        return normalized
    }

    @androidx.room.Transaction
    suspend fun batchAppendKeywords(ids: List<Long>, appendRaw: String): Int =
        editKeywords(ids, appendRaw, KeywordUtils::mergeTags)

    @androidx.room.Transaction
    suspend fun batchRemoveKeywords(ids: List<Long>, removeRaw: String): Int =
        editKeywords(ids, removeRaw, KeywordUtils::removeTags)

    @Query("SELECT MIN(sort_order) FROM resources")
    suspend fun getMinSortOrder(): Int?

    @Query("SELECT MAX(sort_order) FROM resources")
    suspend fun getMaxSortOrder(): Int?

    @Query("UPDATE resources SET sort_order = :sortOrder WHERE id = :id")
    suspend fun updateSortOrder(id: Long, sortOrder: Int)

    @androidx.room.Transaction
    suspend fun reorderAll(orderedIds: List<Long>) {
        orderedIds.forEachIndexed { index, id ->
            updateSortOrder(id, index)
        }
    }

    @androidx.room.Transaction
    suspend fun moveResourceAtAnchor(sourceId: Long, anchorId: Long, after: Boolean) {
        val current = getOrderedResourceIds()
        val order = current.toMutableList()
        if (sourceId == anchorId || anchorId !in order || !order.remove(sourceId)) return
        order.add(order.indexOf(anchorId) + if (after) 1 else 0, sourceId)
        if (order != current) reorderAll(order)
    }

    @androidx.room.Transaction
    suspend fun moveSelectedResourcesToEdge(selectedIds: Set<Long>, front: Boolean): Int {
        val current = getOrderedResourceIds()
        val (selected, remaining) = current.partition { it in selectedIds }
        val order = if (front) selected + remaining else remaining + selected
        if (order != current) {
            if (front) moveResourcesToFront(selected) else moveResourcesToBack(selected)
        }
        return selected.size
    }

    @androidx.room.Transaction
    suspend fun moveResourcesToFront(ids: List<Long>): Int {
        if (ids.isEmpty()) return 0
        val baseSort = (getMinSortOrder() ?: 0) - ids.size
        ids.forEachIndexed { index, id ->
            updateSortOrder(id, baseSort + index)
        }
        return ids.size
    }

    @androidx.room.Transaction
    suspend fun moveResourcesToBack(ids: List<Long>): Int {
        if (ids.isEmpty()) return 0
        val maxSort = getMaxSortOrder() ?: 0
        ids.forEachIndexed { index, id ->
            updateSortOrder(id, maxSort + 1 + index)
        }
        return ids.size
    }

    @Query("""
        SELECT * FROM resources 
        WHERE lower(keywords) LIKE '%' || :kw || '%'
        ORDER BY sort_order ASC, id DESC
    """)
    fun searchResourcesSubstring(kw: String): Flow<List<ResourceEntity>>

    @Query("""
        SELECT * FROM resources 
        WHERE lower(keywords) LIKE :kw || '%' OR lower(keywords) LIKE '% ' || :kw || '%'
        ORDER BY sort_order ASC, id DESC
    """)
    fun searchResourcesPrefix(kw: String): Flow<List<ResourceEntity>>

    fun searchResources(kw: String): Flow<List<ResourceEntity>> {
        val cleanKw = kw.trim().lowercase()
        return if (com.suzu.test.resource.KeywordUtils.KEYWORD_MATCH_MODE == com.suzu.test.resource.MatchMode.SUBSTRING) {
            searchResourcesSubstring(cleanKw)
        } else {
            searchResourcesPrefix(cleanKw)
        }
    }

    @Query("""
        SELECT r.* FROM resources r
        INNER JOIN resource_categories rc ON r.id = rc.resource_id
        WHERE rc.category_id = :categoryId
        ORDER BY r.sort_order ASC, r.id DESC
    """)
    fun getResourcesByCategoryIdFlow(categoryId: Long): Flow<List<ResourceEntity>>

    @Query("""
        SELECT r.* FROM resources r
        INNER JOIN recent_history rh ON r.id = rh.resource_id
        ORDER BY rh.used_at DESC
        LIMIT :limit
    """)
    fun getRecentResourcesFlow(limit: Int): Flow<List<ResourceEntity>>

    @Query("SELECT DISTINCT byte_size FROM resources")
    suspend fun getAllByteSizes(): List<Long>

    @Query("SELECT COUNT(*) FROM resources")
    fun getResourceCountFlow(): Flow<Int>

    @Query("SELECT * FROM resources ORDER BY created_at DESC, id DESC LIMIT :limit")
    fun getRecentAddedResourcesFlow(limit: Int): Flow<List<ResourceEntity>>

    @Query("""
        SELECT r.* FROM resources r
        WHERE (:noKw = 0 OR r.keywords IS NULL OR TRIM(r.keywords) = '')
          AND (:noCat = 0 OR NOT EXISTS(
              SELECT 1 FROM resource_categories rc WHERE rc.resource_id = r.id))
          AND (:anim = 0 OR (:anim = 1 AND r.filename LIKE '%.gif')
                         OR (:anim = 2 AND r.filename NOT LIKE '%.gif'))
          AND (:catId = 0 OR EXISTS(
              SELECT 1 FROM resource_categories rc2 WHERE rc2.resource_id = r.id AND rc2.category_id = :catId))
        ORDER BY r.sort_order ASC, r.id DESC
    """)
    fun getFilteredResourcesFlow(noKw: Int, noCat: Int, anim: Int, catId: Long): Flow<List<ResourceEntity>>
}

private suspend fun ResourceDao.editKeywords(
    ids: List<Long>, input: String, edit: (String, String) -> String
): Int {
    if (input.isBlank()) return 0
    var changed = 0
    for (batch in ids.distinct().chunked(900)) {
        for (row in getResourcesByIds(batch)) {
            val keywords = edit(row.keywords, input)
            if (keywords != row.keywords) {
                updateKeywords(row.id, keywords)
                changed++
            }
        }
    }
    return changed
}
