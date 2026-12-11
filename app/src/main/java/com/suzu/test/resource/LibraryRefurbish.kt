package com.suzu.test.resource

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.clean.ResourceCleaner
import com.suzu.test.resource.hash.ResourceHasher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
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

        val initial = transaction { db ->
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
        } ?: return@withContext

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
                val oldFile = File(resources, row.name)
                val clean = try { ResourceCleaner.normalizeOversized(oldFile) }
                    catch (_: FileNotFoundException) { null }
                val key = clean?.let { "p:${it.md5}" }
                val newName = "$PREFIX${row.id}.png"
                val temp = File(staging, newName)
                val replaced = try {
                    val md5 = if (clean != null && transaction { matchingRow(database, row) } != null) {
                        if (availableBytes() < clean.pngBytes.size.toLong() + SPACE_RESERVE)
                            throw IOException("空间不足，保留原图并暂停清洗")
                        check(staging.isDirectory || staging.mkdirs())
                        FileOutputStream(temp).use { it.write(clean.pngBytes); it.fd.sync() }
                        ResourceHasher.fileMd5(clean.pngBytes)
                    } else null
                    transaction { db ->
                        val current = if (md5 != null) matchingRow(database, row) else null
                        val replace = if (current != null && md5 != null && key != null) {
                            // Android's v1 history stores only a revision token, not the synced keys.
                            // Keep the old asset for the wire while using the resized file locally.
                            val keepKey = key != row.key && (
                                db.exists("SELECT 1 FROM lan_sync_state WHERE `key` LIKE 'revision:%'") ||
                                    db.exists("SELECT 1 FROM resources WHERE sync_key = ?", arrayOf(key)))
                            Files.move(temp.toPath(), File(resources, newName).toPath(), StandardCopyOption.ATOMIC_MOVE)
                            db.execSQL("""UPDATE resources SET filename = ?, format = 'PNG', is_animated = 0, sync_key = ?,
                                pixel_md5 = ?, file_md5 = ?, width = ?, height = ?, byte_size = ? WHERE id = ?""", arrayOf(
                                newName, if (keepKey) row.key else key, clean.md5, md5, clean.width, clean.height, clean.pngBytes.size.toLong(), row.id))
                            if (keepKey) writeState(db, WireOriginals.PREFIX + row.id, WireOriginals.encode(current))
                            else writeState(db, ORIGINAL + row.id, row.name)
                            true
                        } else false
                        writeState(db, RECEIPT, next.state())
                        replace
                    }
                } finally { temp.delete() }
                scan = next
                if (replaced) {
                    ImportIdentityIndex.invalidate(resources, listOf(row.name))
                    afterCommit(row.id)
                }
            }
        }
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
        const val PREFIX = "refurbish-v2-"
        const val RECEIPT = "android.library-refurbish.v2"
        const val OLD_RECEIPT = "android.library-refurbish.v1"
        const val ORIGINAL = "$OLD_RECEIPT.original:"
        const val DONE = "done"
        const val SPACE_RESERVE = 16L * 1024 * 1024
        val STAGED_NAME = Regex("""refurbish-v[12]-[0-9]+\.png""")
    }
}
