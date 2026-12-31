package com.suzu.test.resource.sync

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.hash.ResourceHasher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException

/** Evidence belongs to one capture and its exact wire asset, never to a later sync. */
internal class SyncFileCheck private constructor(
    val asset: ResourceEntity, private val file: File, val valid: Boolean, private val verified: Stamp?
) {
    private data class Stamp(val device: Long, val inode: Long, val size: Long, val modified: Long, val changed: Long)

    suspend fun stillMatches(): Boolean {
        val now = stat(file)
        if (verified != null && verified == now) return true
        return valid == verify(file, asset, now)
    }

    companion object {
        suspend fun capture(file: File, asset: ResourceEntity): SyncFileCheck {
            // API 26 reports whole seconds. Leave a full tick between capture and the last change:
            // a same-size rewrite can restore mtime but it also advances inode ctime.
            val settledBefore = System.currentTimeMillis() / 1000 - 1
            val stamp = stat(file)
            val valid = verify(file, asset, stamp)
            val verified = stamp?.takeIf { valid && it.changed < settledBefore && it == stat(file) }
            return SyncFileCheck(asset, file, valid, verified)
        }

        private fun stat(file: File): Stamp? = try {
            val s = Os.stat(file.path)
            if (OsConstants.S_ISREG(s.st_mode)) Stamp(s.st_dev, s.st_ino, s.st_size, s.st_mtime, s.st_ctime) else null
        } catch (_: ErrnoException) { null }

        private suspend fun verify(file: File, asset: ResourceEntity, stamp: Stamp?): Boolean {
            val job = currentCoroutineContext()
            job.ensureActive()
            if (stamp == null || stamp.size <= 0 || stamp.size != asset.byteSize) return false
            return try {
                file.inputStream().buffered().use { ResourceHasher.fileMd5(it, job::ensureActive) } == asset.fileMd5
            } catch (_: IOException) { false }
        }
    }
}
