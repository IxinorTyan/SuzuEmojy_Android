package com.suzu.test.resource.sync

import android.graphics.BitmapFactory
import com.suzu.test.resource.PackageIcons
import com.suzu.test.resource.importpkg.ReceivedPackageValidation.StreamedSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Hand objects straight to the existing sync transaction; never expand a second library. */
internal class CloudIncoming(private val store: CloudStore, private val names: Map<String, String>,
                             private val progress: (String, Int, Int) -> Unit) {
    suspend fun stage(
        assets: SyncAssets, directory: File, prefix: String, targets: PackageIcons.Targets,
        icons: MutableMap<String, String>, accept: (File, StreamedSpec) -> Unit
    ) {
        val images = assets.keys.associateBy { imagePath(names.getValue(it)) }
        val attachments = assets.icons.associateBy(::iconPath)
        var done = 0
        val total = images.size + attachments.size
        progress("正在下载", 0, total)
        store.download(images.keys + attachments.keys) { path, stream ->
            val name = path.substringAfterLast('/')
            val hash = name.substringBefore('.')
            val suffix = "." + name.substringAfter('.')
            val key = images[path]
            val file = if (key != null) {
                directory.mkdirs()
                File.createTempFile(prefix, suffix, directory)
            } else targets.resolve(name)
            if (key != null || !file.exists()) {
                file.parentFile!!.mkdirs()
                val sha = MessageDigest.getInstance("SHA-256")
                val md5 = MessageDigest.getInstance("MD5")
                file.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = stream.read(buffer)
                        if (count < 0) break
                        sha.update(buffer, 0, count)
                        md5.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
                if (sha.digest().cloudHex() != hash) throw IOException("云图库文件校验失败。")
                if (key != null) {
                    val digest = md5.digest().cloudHex()
                    if (suffix == ".gif" && key != SyncKey.gif(digest)) throw IOException("云图库动图校验失败。")
                    accept(file, StreamedSpec(path, key, file.length(), hash, digest))
                }
            } else if (PackageIcons.iconDigest(file) != hash) {
                throw IOException("分组图标校验失败。")
            }
            if (key == null) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("分组图标无法读取。")
                icons[attachments.getValue(path)] = "file:category_icons/${file.name}"
            }
            progress("正在下载", ++done, total)
        }
    }
}

internal fun imagePath(name: String) = "data/images/${name.take(2)}/$name"

internal fun iconPath(asset: String): String {
    val name = asset.substringAfter('/')
    return "data/category_icons/${name.take(2)}/$name"
}
