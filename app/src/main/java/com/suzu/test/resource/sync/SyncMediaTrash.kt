package com.suzu.test.resource.sync

import android.content.ContentResolver
import android.content.ContentValues
import android.os.Bundle
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import androidx.annotation.RequiresApi
import com.suzu.test.log.TestLog
import java.io.File

/** A private file has no MediaStore URI. Hand it over without publishing a live gallery image. */
@RequiresApi(30)
internal object SyncMediaTrash {
    fun move(resolver: ContentResolver, file: File) {
        val mime = when (file.extension.lowercase()) {
            "gif" -> "image/gif"
            "png" -> "image/png"
            else -> return
        }
        try {
            val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = checkNotNull(resolver.insert(images, ContentValues().apply {
                put(MediaColumns.DISPLAY_NAME, file.name)
                put(MediaColumns.MIME_TYPE, mime)
                put(MediaColumns.RELATIVE_PATH, "Pictures/SuzuEmojy")
                put(MediaColumns.IS_PENDING, 1)
            }))
            val size = file.length()
            try {
                file.inputStream().use { input ->
                    checkNotNull(resolver.openOutputStream(uri)).use { check(input.copyTo(it, 65_536) == size) }
                }
                check(resolver.update(uri, ContentValues().apply {
                    put(MediaColumns.IS_TRASHED, 1)
                    put(MediaColumns.IS_PENDING, 0)
                }, null, null) == 1)
            } catch (e: Exception) {
                // Only the unfinished insert belongs to us. A trashed or restored item belongs to the user.
                resolver.delete(uri, "${MediaColumns.IS_PENDING}=1 AND ${MediaColumns.IS_TRASHED}=0", null)
                throw e
            }
            val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY) }
            resolver.query(uri, arrayOf(MediaColumns.IS_TRASHED, MediaColumns.IS_PENDING, MediaColumns.SIZE), args, null).use {
                check(it != null && it.moveToFirst() && it.getInt(0) == 1 && it.getInt(1) == 0 && it.getLong(2) == size)
            }
            check(file.delete())
        } catch (e: Exception) {
            TestLog.e("SyncMediaTrash", "未完成系统回收，原图仍在应用回收目录", e)
        }
    }
}
