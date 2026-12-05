package com.suzu.test.resource

import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.ResourceEntity
import org.json.JSONObject

/** A library resize must not look like a deletion to an existing LAN peer. */
internal object WireOriginals {
    const val PREFIX = "android.library-refurbish.wire:"

    fun encode(row: ResourceEntity): String = JSONObject()
        .put("name", row.filename).put("key", row.syncKey)
        .put("format", row.format).put("animated", row.isAnimated)
        .put("pixel", row.pixelMd5 ?: JSONObject.NULL).put("md5", row.fileMd5)
        .put("width", row.width).put("height", row.height).put("size", row.byteSize)
        .toString()

    suspend fun read(database: SuzuDatabase): Map<Long, JSONObject> =
        database.lanSyncStateDao().readGroup("$PREFIX*").associate {
            it.key.removePrefix(PREFIX).toLong() to JSONObject(it.value)
        }

    fun asset(row: ResourceEntity, originals: Map<Long, JSONObject>): ResourceEntity {
        val original = originals[row.id] ?: return row
        if (original.getString("key") != row.syncKey) return row
        return row.copy(
            filename = original.getString("name"), format = original.getString("format"),
            isAnimated = original.getBoolean("animated"),
            pixelMd5 = if (original.isNull("pixel")) null else original.getString("pixel"),
            fileMd5 = original.getString("md5"), width = original.getInt("width"),
            height = original.getInt("height"), byteSize = original.getLong("size")
        )
    }
}
