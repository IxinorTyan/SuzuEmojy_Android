package com.suzu.test.resource.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.suzu.test.db.SuzuDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
    private val files: Map<String, String>, private val batched: Boolean = false, private val download: GalleryDownload
) {
    private val dao = db.resourceDao()
    private val slots = Semaphore(4)

    fun isGif(key: String) = files[key]?.endsWith(".gif") == true

    /** The existing gallery loader handles local decoding, memory caching and GIF labels. */
    suspend fun local(keys: List<String>): Map<String, File> = withContext(Dispatchers.IO) {
        val matches = mutableMapOf<String, File>()
        for (batch in keys.filter(files::containsKey).chunked(500)) {
            for (row in dao.getBySyncKeys(batch)) {
                val file = File(context.filesDir, "resources/${row.filename}")
                if (row.byteSize > 0 && file.length() == row.byteSize && file.canRead())
                    matches[row.syncKey] = file
            }
        }
        matches
    }

    suspend fun load(keys: List<String>, size: Int): Map<String, Bitmap> = withContext(Dispatchers.IO) {
        val bitmaps = mutableMapOf<String, Bitmap>()
        for ((key, file) in local(keys)) localThumbnail(file, size)?.let { bitmaps[key] = it }
        loadVisible(keys - bitmaps.keys, size) { key, bitmap -> bitmaps[key] = bitmap }
        bitmaps
    }

    /** Publish each completed tile independently. Only the Git fallback needs a pack per batch. */
    suspend fun loadVisible(keys: List<String>, size: Int, show: suspend (String, Bitmap) -> Unit) =
        withContext(Dispatchers.IO) {
            val missing = keys.distinct().filter(files::containsKey).associateBy { imagePath(files.getValue(it)) }
            suspend fun fetch(paths: Collection<String>) {
                try {
                    download(paths) { path, input ->
                        val key = missing.getValue(path)
                        val hash = files.getValue(key).substringBefore('.')
                        readThumbnail(input, hash, size)?.let { bitmap ->
                            withContext(Dispatchers.Main.immediate) { show(key, bitmap) }
                        }
                    }
                } catch (_: IOException) {
                    // The UI offers retry for the keys not delivered.
                    currentCoroutineContext().ensureActive()
                }
            }
            if (batched) {
                for (paths in missing.keys.chunked(12)) fetch(paths)
            } else coroutineScope {
                for (path in missing.keys) launch { slots.withPermit { fetch(listOf(path)) } }
            }
        }

    suspend fun gif(key: String): ByteArray = withContext(Dispatchers.IO) {
        val file = local(listOf(key))[key]
        if (file != null) return@withContext file.readBytes()
        val name = files.getValue(key)
        var data: ByteArray? = null
        download(listOf(imagePath(name))) { _, input ->
            data = readVerified(input, name.substringBefore('.')) { source ->
                ByteArray(source.length().toInt()).also(source::readFully)
            }
        }
        data ?: throw IOException("云端图片校验失败。")
    }

    private suspend fun readThumbnail(input: InputStream, hash: String, size: Int): Bitmap? =
        readVerified(input, hash) { thumbnail(it.fd, size) }

    private suspend fun <T> readVerified(input: InputStream, hash: String, read: (RandomAccessFile) -> T): T? {
        // Unlink immediately: the seekable descriptor survives both decode passes, never the process.
        val tmp = File.createTempFile("gallery-", null, context.cacheDir)
        return RandomAccessFile(tmp, "rw").use { file ->
            check(tmp.delete())
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                file.write(buffer, 0, n)
                digest.update(buffer, 0, n)
            }
            if (digest.digest().cloudHex() != hash) return null
            file.seek(0)
            read(file)
        }
    }
}

internal fun localThumbnail(file: File, size: Int): Bitmap? = try {
    file.inputStream().use { thumbnail(it.fd, size) }
} catch (_: IOException) { null }

private fun thumbnail(fd: FileDescriptor, size: Int): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
    BitmapFactory.decodeFileDescriptor(fd, null, options)
    val edge = maxOf(options.outWidth, options.outHeight)
    while (edge / options.inSampleSize > size) options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    return BitmapFactory.decodeFileDescriptor(fd, null, options)
}
