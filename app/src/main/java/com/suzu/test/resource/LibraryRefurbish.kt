package com.suzu.test.resource

import android.graphics.BitmapFactory
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.clean.ResourceCleaner
import com.suzu.test.resource.hash.ResourceHasher
import com.suzu.test.resource.sync.SyncKey
import com.suzu.test.resource.sync.SyncBaseline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal class LibraryRefurbish(
    files: File,
    private val availableBytes: () -> Long = { files.usableSpace }
) {
    private val resources = File(files, "resources")
    private val backup = File(files, "library-refurbish-v1")
    private val staging = File(backup, "next")

    private data class Row(val id: Long, val name: String, val key: String)
    private data class Scan(val end: Long, val last: Long) {
        fun state() = "scan:$end:$last"
    }

    // One runner per app process. Decode outside Room; each row and its progress commit together.
    suspend fun run(database: SuzuDatabase, afterCommit: suspend (Long) -> Unit = {}) = withContext(Dispatchers.IO) {
        suspend fun <T> transaction(block: suspend (SupportSQLiteDatabase) -> T): T =
            database.withTransaction { block(database.openHelper.writableDatabase) }

        val initial = editing.withLock { transaction { db ->
            val previous = readState(db, RECEIPT)
            archivePreviousRun(db)
            if (previous == DONE) return@transaction null
            // A stopped process can leave an output file before its SQLite commit.
            resources.listFiles { file -> file.isFile && file.name.matches(STAGED_NAME) }?.forEach { file ->
                if (!db.exists("SELECT 1 FROM resources WHERE filename = ?", arrayOf(file.name)))
                    Files.delete(file.toPath())
            }
            staging.listFiles()?.forEach { Files.delete(it.toPath()) }
            if (previous != null) {
                val (_, end, last) = previous.split(':')
                Scan(end.toLong(), last.toLong())
            } else {
                val end = db.query("SELECT COALESCE(MAX(id), 0) FROM resources").use { it.moveToFirst(); it.getLong(0) }
                if (end == 0L) {
                    writeState(db, RECEIPT, DONE)
                    null
                } else Scan(end, 0).also { writeState(db, RECEIPT, it.state()) }
            }
        } } ?: return@withContext

        var scan = initial
        while (true) {
            val batch = transaction { db ->
                db.query("SELECT id, filename, sync_key FROM resources WHERE id > ? AND id <= ? ORDER BY id LIMIT 64",
                    arrayOf<Any>(scan.last, scan.end)).use { cursor ->
                    buildList { while (cursor.moveToNext()) add(Row(cursor.getLong(0), cursor.getString(1), cursor.getString(2))) }
                }
            }
            if (batch.isEmpty()) {
                transaction { writeState(it, RECEIPT, DONE) }
                return@withContext
            }
            for (row in batch) {
                ensureActive()
                val next = scan.copy(last = row.id)
                val replaced = editing.withLock { resizeRow(database, row, ResourceCleaner.MAX_SIDE, next) }
                scan = next
                if (replaced) afterCommit(row.id)
            }
        }
    }

    suspend fun resize(database: SuzuDatabase, ids: Collection<Long>, limit: Int,
        progress: (Int) -> Unit = {}): Int = withContext(Dispatchers.IO) {
        require(limit in 1..ResourceCleaner.MAX_SIDE)
        var changed = 0
        for ((index, id) in ids.withIndex()) {
            ensureActive()
            editing.withLock {
                val item = database.resourceDao().getById(id)
                if (item != null && resizeRow(database, Row(id, item.filename, item.syncKey), limit, null)) changed++
            }
            progress(index + 1)
        }
        changed
    }

    // A new filename leaves previews and already shared URIs readable. Commit the
    // same resource ID, its new local identity and optional scan cursor together.
    private suspend fun resizeRow(database: SuzuDatabase, row: Row, limit: Int, next: Scan?): Boolean {
        val bytes = try { ResourceCleaner.normalizeOversized(File(resources, row.name), limit) }
            catch (_: FileNotFoundException) { null }
        if (bytes == null) {
            if (next != null) database.withTransaction {
                writeState(database.openHelper.writableDatabase, RECEIPT, next.state())
            }
            return false
        }
        if (availableBytes() < bytes.size.toLong() + SPACE_RESERVE)
            throw IOException("空间不足，保留原图并暂停清洗")
        val animated = ResourceHasher.isGif(bytes)
        val format = if (animated) "GIF" else "PNG"
        val name = "$PREFIX${row.id}-$limit.${format.lowercase()}"
        val md5 = ResourceHasher.fileMd5(bytes)
        val pixel = if (animated) null else requireNotNull(ResourceCleaner.decodeStatic(bytes)).use { it.md5 }
        val key = if (pixel == null) SyncKey.gif(md5) else SyncKey.png(pixel)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        check(staging.isDirectory || staging.mkdirs())
        val temp = File.createTempFile("resize-", ".part", staging)
        val replaced = try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            database.withTransaction {
                val db = database.openHelper.writableDatabase
                val current = matchingRow(database, row)
                if (current != null) {
                    val wire = WireOriginals.PREFIX + row.id
                    val original = readState(db, wire)
                    val keepKey = key != row.key && (
                        (next != null && db.exists("SELECT 1 FROM lan_sync_state WHERE `key` LIKE '${SyncBaseline.REVISION_PREFIX}%'")) ||
                        db.exists("SELECT 1 FROM resources WHERE sync_key = ?", arrayOf(key)))
                    Files.move(temp.toPath(), File(resources, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
                    db.execSQL("""UPDATE resources SET filename = ?, format = ?, is_animated = ?, sync_key = ?,
                        pixel_md5 = ?, file_md5 = ?, width = ?, height = ?, byte_size = ? WHERE id = ?""", arrayOf(
                        name, format, if (animated) 1 else 0, if (keepKey) row.key else key,
                        pixel, md5, bounds.outWidth, bounds.outHeight, bytes.size.toLong(), row.id))
                    if (keepKey && original == null) writeState(db, wire, WireOriginals.encode(current))
                    else writeState(db, ORIGINAL + row.name, row.name)
                    if (!keepKey && original != null) {
                        val oldName = JSONObject(original).getString("name")
                        writeState(db, ORIGINAL + oldName, oldName)
                        db.execSQL("DELETE FROM lan_sync_state WHERE `key` = ?", arrayOf(wire))
                    }
                }
                if (next != null) writeState(db, RECEIPT, next.state())
                current != null
            }
        } finally { temp.delete() }
        if (replaced) ImportIdentityIndex.invalidate(resources, listOf(row.name))
        return replaced
    }

    private suspend fun matchingRow(database: SuzuDatabase, row: Row): ResourceEntity? =
        database.resourceDao().getById(row.id)?.takeIf { it.filename == row.name && it.syncKey == row.key }

    private fun archivePreviousRun(db: SupportSQLiteDatabase) {
        val originals = File(backup, "original")
        fun archive(name: String) {
            if (db.exists("SELECT 1 FROM resources WHERE filename = ?", arrayOf(name))) return
            val source = File(resources, name)
            if (!source.isFile) return
            check(originals.isDirectory || originals.mkdirs())
            Files.move(source.toPath(), File(originals, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
        }

        // Readers in the previous process can still hold old filenames after a row switch.
        // Archive on the next process start, when no reader can hold those old snapshots.
        val names = db.query("SELECT `key`, value FROM lan_sync_state WHERE `key` LIKE ?", arrayOf(ORIGINAL + "%")).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getString(1)) }
        }
        for ((key, name) in names) {
            archive(name)
            db.execSQL("DELETE FROM lan_sync_state WHERE `key` = ?", arrayOf(key))
        }
        val retiredWire = db.query("""SELECT `key`, value FROM lan_sync_state WHERE `key` GLOB ?
            AND NOT EXISTS (SELECT 1 FROM resources WHERE `key` = ? || resources.id)""",
            arrayOf(WireOriginals.PREFIX + "*", WireOriginals.PREFIX)).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0) to JSONObject(cursor.getString(1)).getString("name")) }
        }
        for ((key, name) in retiredWire) {
            archive(name)
            db.execSQL("DELETE FROM lan_sync_state WHERE `key` = ?", arrayOf(key))
        }
        val previousV1 = readState(db, OLD_RECEIPT)
        if (previousV1?.startsWith("[") == true) {
            val legacy = JSONArray(previousV1)
            for (i in 0 until legacy.length()) archive(legacy.getString(i))
            writeState(db, OLD_RECEIPT, DONE)
        }
    }

    private fun readState(db: SupportSQLiteDatabase, key: String): String? =
        db.query("SELECT value FROM lan_sync_state WHERE `key` = ?", arrayOf<Any>(key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun writeState(db: SupportSQLiteDatabase, key: String, state: String) {
        db.execSQL("INSERT OR REPLACE INTO lan_sync_state (`key`, value) VALUES (?, ?)", arrayOf(key, state))
    }

    private fun SupportSQLiteDatabase.exists(sql: String, args: Array<out Any?> = emptyArray()): Boolean =
        query(sql, args).use { it.moveToFirst() }

    private companion object {
        val editing = Mutex()
        const val PREFIX = "refurbish-v3-"
        const val RECEIPT = "android.library-refurbish.v3"
        const val OLD_RECEIPT = "android.library-refurbish.v1"
        const val ORIGINAL = "$OLD_RECEIPT.original:"
        const val DONE = "done"
        const val SPACE_RESERVE = 16L * 1024 * 1024
        val STAGED_NAME = Regex("""refurbish-v[123]-[0-9]+(-[0-9]+)?\.(png|gif)""")
    }
}
