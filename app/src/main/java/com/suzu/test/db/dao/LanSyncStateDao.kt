package com.suzu.test.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.suzu.test.db.entity.LanSyncStateEntity

@Dao
interface LanSyncStateDao {
    @Query("SELECT value FROM lan_sync_state WHERE `key` = :key")
    suspend fun read(key: String): String?

    @Query("SELECT * FROM lan_sync_state WHERE `key` GLOB :pattern")
    suspend fun readGroup(pattern: String): List<LanSyncStateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun write(value: LanSyncStateEntity)

    @Query("DELETE FROM lan_sync_state WHERE `key` = :key")
    suspend fun remove(key: String)

    @Query("DELETE FROM lan_sync_state WHERE `key` GLOB :history AND `key` NOT GLOB :keep")
    suspend fun removeHistoryExcept(history: String, keep: String)
}
