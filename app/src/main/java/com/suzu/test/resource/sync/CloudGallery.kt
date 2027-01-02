package com.suzu.test.resource.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.suzu.test.db.SuzuDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

internal typealias GalleryDownload = suspend (Collection<String>, suspend (String, InputStream) -> Unit) -> Unit

/** One read-only cloud snapshot. Only visible keys touch local rows or image bytes. */
internal class CloudGallery(
    private val context: Context, db: SuzuDatabase, val library: SyncLibrary,
    private val files: Map<String, String>, private val download: GalleryDownload
) {
    private val dao = db.resourceDao()
    private val loading = Mutex()

    suspend fun load(keys: List<String>, size: Int): Map<String, Bitmap> = withContext(Dispatchers.IO) {
        loading.withLock {
            val bitmaps = mutableMapOf<String, Bitmap>()
            val missing = linkedMapOf<String, String>()
            for (key in keys.distinct()) {
                currentCoroutineContext().ensureActive()
                val name = files[key] ?: continue
                val local = dao.getBySyncKey(key)?.let { row ->
                    val file = File(context.filesDir, "resources/${row.filename}")
                    localThumbnail(file, size, name.substringBefore('.'))
                }
                if (local != null) bitmaps[key] = local else missing[imagePath(name)] = key
            }
            for (paths in missing.keys.chunked(12)) {
                currentCoroutineContext().ensureActive()
                download(paths) { path, input ->
                    val key = missing.getValue(path)
                    val hash = files.getValue(key).substringBefore('.')
                    readThumbnail(input, hash, size)?.let { bitmaps[key] = it }
                }
            }
            bitmaps
        }
    }

    private suspend fun readThumbnail(input: InputStream, hash: String, size: Int): Bitmap? {
        // Unlink immediately: the seekable descriptor survives both decode passes, never the process.
        val tmp = File.createTempFile("gallery-", null, context.cacheDir)
        return RandomAccessFile(tmp, "rw").use { file ->
            check(tmp.delete())
            if (input.sha256(file) != hash) return null
            file.seek(0)
            thumbnail(file.fd, size)
        }
    }
}

private suspend fun InputStream.sha256(copy: RandomAccessFile? = null): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    while (true) {
        currentCoroutineContext().ensureActive()
        val n = read(buffer)
        if (n < 0) break
        copy?.write(buffer, 0, n)
        digest.update(buffer, 0, n)
    }
    return digest.digest().cloudHex()
}

internal suspend fun localThumbnail(file: File, size: Int, expected: String? = null): Bitmap? = try {
    file.inputStream().use { input ->
        if (expected != null) {
            if (input.sha256() != expected) return@use null
            input.channel.position(0)
        }
        thumbnail(input.fd, size)
    }
} catch (_: IOException) { null }

private fun thumbnail(fd: FileDescriptor, size: Int): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
    BitmapFactory.decodeFileDescriptor(fd, null, options)
    val edge = maxOf(options.outWidth, options.outHeight)
    while (edge / options.inSampleSize > size) options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    return BitmapFactory.decodeFileDescriptor(fd, null, options)
}
