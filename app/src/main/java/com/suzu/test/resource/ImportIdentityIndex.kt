package com.suzu.test.resource

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.system.Os
import com.suzu.test.db.dao.ResourceDao
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.clean.ResourceCleaner
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/** Derived local identities. Not exported, and never substitutes for v1 sync keys or candidate verification. */
internal class ImportIdentityIndex(context: Context, private val resources: File) : SQLiteOpenHelper(
    context, File(resources.parentFile, "import-identities-v1.db").absolutePath, null, 2
) {
    internal var parsedGifs = 0
        private set
    internal var decodedSends = 0
        private set
    internal var visitedResources = 0
        private set

    override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }

    // Startup maintenance and import use separate helpers. Serialize opening so both
    // cannot read version 0 before either helper commits the schema.
    override fun getWritableDatabase(): SQLiteDatabase = synchronized(openLock) { super.getWritableDatabase() }
    override fun getReadableDatabase(): SQLiteDatabase = synchronized(openLock) { super.getReadableDatabase() }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE gifs (filename TEXT PRIMARY KEY NOT NULL, revision TEXT NOT NULL,
            md5 TEXT, content_length INTEGER)""")
        db.execSQL("CREATE INDEX gifs_md5 ON gifs(md5)")
        db.execSQL("""CREATE TABLE sends (gif_path TEXT NOT NULL, source_path TEXT NOT NULL,
            source_md5 TEXT NOT NULL, source_revision TEXT NOT NULL, gif_revision TEXT NOT NULL, pixel_md5 TEXT,
            PRIMARY KEY (gif_path, source_path))""")
        db.execSQL("CREATE INDEX sends_pixel_md5 ON sends(pixel_md5)")
        createDiscovery(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion == 1) createDiscovery(db)
    }

    private fun createDiscovery(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE send_discovery (gif_path TEXT PRIMARY KEY NOT NULL, revision TEXT NOT NULL)")
    }

    private fun recordDiscovery(path: String, stamp: String) {
        writableDatabase.insertWithOnConflict("send_discovery", null, ContentValues().apply {
            put("gif_path", path); put("revision", stamp)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun recordGif(file: File, identity: GifContentIdentity?, stamp: String = revision(file)) {
        writableDatabase.insertWithOnConflict("gifs", null, ContentValues().apply {
            put("filename", file.name); put("revision", stamp)
            put("md5", identity?.md5); put("content_length", identity?.length)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun recordSend(source: File, sourceMd5: String, gif: File) {
        val sourceStamp = revision(source)
        val gifStamp = revision(gif)
        if (readableDatabase.query("sends", arrayOf("gif_path"),
                "gif_path=? AND source_path=? AND source_md5=? AND source_revision=? AND gif_revision=?",
                arrayOf(gif.canonicalPath, source.canonicalPath, sourceMd5, sourceStamp, gifStamp), null, null, null)
                .use { it.moveToFirst() }) return
        decodedSends++
        val bytes = gif.readBytes()
        val key = if (ResourceCleaner.isSingleFrameGif(bytes))
            ResourceCleaner.decodeStatic(bytes, normalize = true)?.use { it.md5 } else null
        if (sourceStamp != revision(source) || gifStamp != revision(gif)) return
        writableDatabase.insertWithOnConflict("sends", null, ContentValues().apply {
            put("gif_path", gif.canonicalPath); put("source_path", source.canonicalPath)
            put("source_md5", sourceMd5); put("source_revision", sourceStamp)
            put("gif_revision", gifStamp); put("pixel_md5", key)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        recordDiscovery(gif.canonicalPath, gifStamp)
    }

    data class Send(val source: File, val sourceMd5: String, val sourceRevision: String,
        val gif: File, val gifRevision: String)

    fun sends(pixelMd5: String): List<Send> = readableDatabase.query("sends",
        arrayOf("source_path", "source_md5", "source_revision", "gif_path", "gif_revision"), "pixel_md5=?",
        arrayOf(pixelMd5), null, null, "source_path, gif_path").use { cursor ->
        buildList { while (cursor.moveToNext()) add(Send(File(cursor.getString(0)), cursor.getString(1),
            cursor.getString(2), File(cursor.getString(3)), cursor.getString(4))) }
    }

    /** Only legacy or externally replaced caches need discovery; new sends record their relation at creation. */
    suspend fun discoverSends(cache: File, dao: ResourceDao, pruneMissing: Boolean = false) {
        val files = listOf(File(cache, "send/gif_output"), File(cache, "send"))
            .flatMap { it.listFiles()?.toList().orEmpty() }
            .filter { it.isFile && it.name.matches(Regex("(?:static_v1_|share_)[0-9a-f]{32}\\.gif")) }
        val known = readableDatabase.query("send_discovery", arrayOf("gif_path", "revision"), null, null, null, null, null)
            .use { cursor -> buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1)) } }
        val current = files.associate { it.canonicalPath to revision(it) }
        if (pruneMissing) {
            val missing = known.keys.filter { it !in current && !File(it).exists() }
            if (missing.isNotEmpty()) {
                val db = writableDatabase
                db.beginTransactionNonExclusive()
                try {
                    for (path in missing) {
                        db.delete("sends", "gif_path=?", arrayOf(path))
                        db.delete("send_discovery", "gif_path=?", arrayOf(path))
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
        }
        val unknown = current.filter { (path, stamp) -> known[path] != stamp }
        if (unknown.isEmpty()) return
        forEachResource(dao) { row ->
            if (!row.isAnimated) {
                val source = File(resources, row.filename)
                if (source.isFile) for (gif in listOf(StaticSendCache.path(source, row.fileMd5, File(cache, "send/gif_output")),
                        File(cache, "send/share_${row.fileMd5}.gif"))) {
                    if (gif.canonicalPath in unknown) recordSend(source, row.fileMd5, gif)
                }
            }
        }
        // Orphaned caches must not trigger another whole-library association scan on every image.
        for ((path, stamp) in unknown) if (revision(File(path)) == stamp) recordDiscovery(path, stamp)
    }

    suspend fun warmGifs(dao: ResourceDao, visit: (ResourceEntity) -> Unit = {}) {
        val known = readableDatabase.query("gifs", arrayOf("filename", "revision"), null, null, null, null, null)
            .use { cursor -> buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1)) } }
        forEachResource(dao) { row ->
            visit(row)
            if (row.format.equals("gif", true)) {
                val file = File(resources, row.filename)
                val stamp = revision(file)
                if (file.isFile && known[row.filename] != stamp) {
                    parsedGifs++
                    val coroutine = currentCoroutineContext()
                    val identity = file.inputStream().use { GifContentIdentity.read(it) { coroutine.ensureActive() } }
                    if (revision(file) == stamp) recordGif(file, identity, stamp)
                }
            }
        }
    }

    suspend fun findGif(bytes: ByteArray, dao: ResourceDao, identity: GifContentIdentity? = null): ResourceEntity? {
        val coroutine = currentCoroutineContext()
        val incoming = identity ?: GifContentIdentity.read(bytes.inputStream()) { coroutine.ensureActive() } ?: return null
        val names = readableDatabase.query("gifs", arrayOf("filename"), "md5=? AND content_length=?",
            arrayOf(incoming.md5, incoming.length.toString()), null, null, "filename")
            .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        for (name in names) {
            coroutine.ensureActive()
            val row = dao.getByFilename(name) ?: continue
            val file = File(resources, name)
            if (!file.isFile) continue
            val stamp = revision(file)
            val actual = file.inputStream().use { GifContentIdentity.read(it) { coroutine.ensureActive() } }
            if (actual != incoming || !samePrefix(file, bytes, incoming.length) || revision(file) != stamp) continue
            return row
        }
        return null
    }

    internal suspend fun forEachResource(dao: ResourceDao, action: suspend (ResourceEntity) -> Unit) {
        var last = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val batch = dao.getImportIndexBatch(last)
            if (batch.isEmpty()) return
            for (row in batch) { currentCoroutineContext().ensureActive(); visitedResources++; action(row) }
            last = batch.last().id
        }
    }

    companion object {
        private val openLock = Any()

        fun rememberResource(context: Context, source: File, md5: String) {
            val existing = listOf(StaticSendCache.path(source, md5, StaticSendCache.directory(context)),
                File(context.cacheDir, "send/share_$md5.gif")).filter { it.isFile }
            if (existing.isEmpty()) return
            ImportIdentityIndex(context, source.parentFile!!).use { index ->
                for (gif in existing) index.recordSend(source, md5, gif)
            }
        }

        fun invalidate(resources: File, names: Collection<String>) {
            if (names.isEmpty()) return
            val file = File(resources.parentFile, "import-identities-v1.db")
            if (!file.isFile) return
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.beginTransactionNonExclusive()
                try {
                    for (name in names) {
                        db.delete("gifs", "filename=?", arrayOf(name))
                        db.delete("sends", "source_path=?", arrayOf(File(resources, name).canonicalPath))
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
        }

        fun revision(file: File): String {
            if (!file.isFile) return "missing"
            val stat = Os.stat(file.path)
            return "${stat.st_dev}:${stat.st_ino}:${stat.st_size}:${file.lastModified()}:${stat.st_mtime}:${stat.st_ctime}"
        }

        private fun samePrefix(file: File, bytes: ByteArray, length: Long): Boolean = file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var offset = 0
            while (offset < length) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), length - offset).toInt())
                if (count <= 0) return false
                for (i in 0 until count) if (buffer[i] != bytes[offset + i]) return false
                offset += count
            }
            true
        }
    }
}
