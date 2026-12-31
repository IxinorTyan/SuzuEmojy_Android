package com.suzu.test.resource.sync

import android.content.ContentResolver
import android.content.Context
import android.os.Build
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.LanSyncStateEntity
import com.suzu.test.log.TestLog
import com.suzu.test.resource.ImportIdentityIndex
import com.suzu.test.resource.PackageIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.io.File
import java.util.UUID

/** Only replay work recorded by this app. A filename starting with "sync-" alone proves nothing. */
internal class SyncFileRecovery(private val root: File, private val db: SuzuDatabase,
                                private val media: ContentResolver? = null) {
    constructor(context: Context, db: SuzuDatabase) : this(context.filesDir, db, context.contentResolver)
    private val state = db.lanSyncStateDao()
    private val resources = File(root, "resources")

    private companion object {
        const val STAGE = "android.sync.stage:"
        const val RETIRE = "android.sync.retire:"
        val process = UUID.randomUUID().toString()
        val replay = Mutex()
    }

    suspend fun begin(id: String) = state.write(LanSyncStateEntity(STAGE + id, process))

    suspend fun finish(id: String) = state.remove(STAGE + id)

    suspend fun committedIcons(): Map<String, File> {
        // Enumerate before reading the journal: new writers register before creating any file.
        val files = File(root, "category_icons").listFiles { file -> file.name.startsWith("sync-") }.orEmpty()
        if (files.isEmpty()) return emptyMap()
        val pending = state.readGroup("$STAGE*").map { it.key.removePrefix(STAGE) }.toSet()
        return buildMap {
            for (file in files) {
                val batch = file.name.substringBeforeLast('-').removePrefix("sync-")
                if (batch !in pending) put(file.name.substringAfterLast('-'), file)
            }
        }
    }

    suspend fun abort(id: String) {
        fun staged(dir: File): List<File> {
            if (!dir.exists()) return emptyList()
            return checkNotNull(dir.listFiles { file -> file.name.startsWith("sync-$id-") }).toList()
        }
        val images = staged(resources)
        val icons = staged(File(root, "category_icons"))
        val cleared = images.chunked(256).all { batch ->
            val live = db.resourceDao().referencedFilenames(batch.map { it.name }).toSet()
            batch.all { it.name in live || it.delete() || !it.exists() }
        }
        if ((icons.isEmpty() || PackageIcons.discardUnused(db, icons)) && cleared) finish(id)
    }

    // Called inside the transaction that deletes the rows. Bound each value for SQLite CursorWindow.
    suspend fun recordRetirements(revision: String, names: List<String>): List<LanSyncStateEntity> =
        names.chunked(256).map { batch ->
            val entry = LanSyncStateEntity("$RETIRE$revision:${UUID.randomUUID()}", JSONArray(batch).toString())
            state.write(entry)
            entry
        }

    suspend fun recover() = replay.withLock {
        for (entry in state.readGroup("$STAGE*")) {
            // Startup maintenance may overlap the first sync of the new process.
            if (entry.value == process) continue
            abort(entry.key.removePrefix(STAGE))
        }
        for (entry in state.readGroup("$RETIRE*")) retire(entry)
    }

    suspend fun afterCommit(entries: List<LanSyncStateEntity>) {
        if (entries.isNotEmpty()) replay.withLock { entries.forEach { retire(it) } }
    }

    private suspend fun retire(entry: LanSyncStateEntity) {
        try {
            val revision = entry.key.removePrefix(RETIRE).substringBefore(':')
            require(syncId.matches(revision))
            val batch = JSONArray(entry.value)
            val recorded = (0 until batch.length()).map(batch::getString)
            val names = recorded - db.resourceDao().referencedFilenames(recorded).toSet()
            val trash = File(root, "lan-sync-trash/$revision")
            check(trash.isDirectory || trash.mkdirs())
            for (name in names) {
                require(name.isNotBlank() && '/' !in name && '\\' !in name && name != "." && name != "..")
                val source = File(resources, name)
                if (!source.exists()) continue
                val destination = File(trash, name)
                check(!destination.exists() && source.renameTo(destination))
                if (Build.VERSION.SDK_INT >= 30 && media != null) {
                    SyncMediaTrash.move(media, destination)
                }
            }
            trash.delete() // Removes only an empty revision directory.
            ImportIdentityIndex.invalidate(resources, names)
            state.remove(entry.key)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The library and revision already committed. Retry this batch instead of reporting rollback.
            TestLog.e("SyncFileRecovery", "同步已提交，文件回收将在下次启动时重试", e)
        }
    }
}
