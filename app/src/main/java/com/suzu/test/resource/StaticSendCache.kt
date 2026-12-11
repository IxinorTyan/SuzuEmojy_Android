package com.suzu.test.resource

import android.content.Context
import com.suzu.test.ime.sender.PngToGifConverter
import com.suzu.test.resource.hash.ResourceHasher
import java.io.File

/** Shared by library sharing and IME sends. The name binds source path and actual bytes. */
internal object StaticSendCache {
    // Unlike one-shot send files, reusable conversions survive the ten-minute
    // send/ cleanup. The existing manual cache cleaner still removes this folder.
    fun directory(context: Context): File = File(context.cacheDir, "send/gif_output")

    fun path(source: File, sourceMd5: String, directory: File): File {
        val key = "static-send-v1:${source.canonicalPath}:$sourceMd5"
        return File(directory, "static_v1_${ResourceHasher.fileMd5(key.toByteArray(Charsets.UTF_8))}.gif")
    }

    @Synchronized
    fun prepare(source: File, directory: File, maxPixelCount: Int = 1_000_000,
        onPrepared: (File, String) -> Unit = { _, _ -> }): File? {
        val sourceMd5 = source.inputStream().use { ResourceHasher.fileMd5(it) }
        val target = path(source, sourceMd5, directory)
        if (PngToGifConverter.isValidGif(target, maxPixelCount)) {
            onPrepared(target, sourceMd5)
            return target
        }
        directory.mkdirs()
        val pending = File.createTempFile(".static-send-", ".part", directory)
        try {
            if (!PngToGifConverter.convertPngToGif({ source.inputStream() }, pending, maxPixelCount)) return null
            check(source.inputStream().use { ResourceHasher.fileMd5(it) } == sourceMd5) {
                "发送转换期间原图已变化"
            }
            check(pending.renameTo(target)) { "无法保存发送缓存" }
            onPrepared(target, sourceMd5)
            return target
        } finally { pending.delete() }
    }

    fun recordIdentity(context: Context, source: File, gif: File, sourceMd5: String) {
        if (source.parentFile?.canonicalFile != File(context.filesDir, "resources").canonicalFile) return
        ImportIdentityIndex(context, source.parentFile!!).use { it.recordSend(source, sourceMd5, gif) }
    }
}
