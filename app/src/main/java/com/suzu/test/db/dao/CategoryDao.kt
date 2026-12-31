package com.suzu.test.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.suzu.test.db.entity.CategoryEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface CategoryDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCategory(category: CategoryEntity): Long

    @Update
    suspend fun updateCategory(category: CategoryEntity)

    @Query("UPDATE categories SET icon_path = :path WHERE id = :id")
    suspend fun setIcon(id: Long, path: String?)

    @Query("UPDATE categories SET name = :name WHERE id = :id")
    suspend fun rename(id: Long, name: String): Int

    @Transaction
    suspend fun append(name: String, iconPath: String? = null): Long =
        insertCategory(CategoryEntity(name = name, iconPath = iconPath, sortOrder = (getMaxSortOrder() ?: 0) + 1))

    @Transaction
    suspend fun saveName(id: Long?, name: String): NameResult {
        val existing = getCategoryByName(name)
        if (existing != null && existing.id != id) return NameResult.DUPLICATE
        if (id == null) append(name)
        else if (rename(id, name) == 0) return NameResult.MISSING
        return NameResult.SAVED
    }

    enum class NameResult { SAVED, DUPLICATE, MISSING }

    @Delete
    suspend fun deleteCategory(category: CategoryEntity)

    @Delete
    suspend fun deleteCategories(categories: List<CategoryEntity>): Int

    @Query("DELETE FROM categories WHERE id = :id")
    suspend fun deleteCategoryById(id: Long)

    @Query("SELECT * FROM categories WHERE id = :id")
    suspend fun getCategoryById(id: Long): CategoryEntity?

    @Query("SELECT * FROM categories WHERE name = :name")
    suspend fun getCategoryByName(name: String): CategoryEntity?

    @Query("SELECT * FROM categories ORDER BY sort_order ASC, id ASC")
    fun getAllCategoriesFlow(): Flow<List<CategoryEntity>>

    @Query("SELECT * FROM categories ORDER BY sort_order ASC, id ASC")
    suspend fun getAllCategories(): List<CategoryEntity>

    @Query("SELECT MAX(sort_order) FROM categories")
    suspend fun getMaxSortOrder(): Int?

    @Query("UPDATE categories SET sort_order = :sortOrder WHERE id = :id")
    suspend fun updateSortOrder(id: Long, sortOrder: Int)

    @Transaction
    suspend fun reorderCategories(orderedIds: List<Long>) {
        orderedIds.forEachIndexed { index, id ->
            updateSortOrder(id, index)
        }
    }
}
