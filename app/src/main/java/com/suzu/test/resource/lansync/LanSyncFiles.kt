package com.suzu.test.resource.lansync

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.PackageIcons
import com.suzu.test.resource.ImportIdentityIndex
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.resource.WireOriginals
import com.suzu.test.resource.exportpkg.ResourcePackageExportService
import com.suzu.test.resource.hash.ResourceHasher
import com.suzu.test.resource.importpkg.ReceivedPackageValidation
import com.suzu.test.resource.sync.SyncAssets
import com.suzu.test.resource.sync.SyncKey
import com.suzu.test.resource.sync.SyncPlan
import com.suzu.test.resource.sync.syncIconAsset
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Owns ZIP validation, staged files and retirement of deleted resources. */
internal class LanSyncFiles(private val context: Context, private val db: SuzuDatabase) {
    private val resourceDir = File(context.filesDir, "resources")

    suspend fun skipped(rows: Collection<ResourceEntity>, originals: Map<Long, String>): Set<String> {
        return rows.toList().mapSyncFiles { resource ->
            val job = currentCoroutineContext()
            job.ensureActive()
            val asset = WireOriginals.asset(resource, originals)
            val file = resourceFile(asset.filename)
            val valid = try {
                file.isFile && file.length() > 0 && file.length() == asset.byteSize &&
                    file.inputStream().buffered().use { ResourceHasher.fileMd5(it, job::ensureActive) } == asset.fileMd5
            } catch (_: IOException) { false }
            resource.syncKey.takeUnless { valid }
        }.filterNotNullTo(linkedSetOf())
    }

    suspend fun export(file: File, send: SyncAssets, streaming: Boolean) {
        ResourcePackageExportService(context, db).exportForSync(Uri.fromFile(file), send, streaming)
        ZipFile(file).use { ReceivedPackageValidation.checkEntries(it, if (streaming) Long.MAX_VALUE else null) }
    }

    /** Prepare and validate all files before either device mutates its library. */
    suspend fun <T> withPrepared(
        localIcons: Map<String, File>, plan: SyncPlan, incoming: File?, streaming: Boolean, block: suspend (Prepared) -> T
    ): T {
        val assets = plan.receive
        val additions = linkedMapOf<String, ResourceEntity>()
        val iconPaths = mutableMapOf<String, String>()
        val created = java.util.concurrent.ConcurrentHashMap<String, File>()
        val createdIcons = mutableListOf<File>()
        val rejected = linkedSetOf<String>()
        val prepared = Prepared(additions, iconPaths, rejected)
        try {
            val staged = mutableMapOf<String, JSONObject>()
            if (incoming != null) ZipFile(incoming).use { zip ->
                ReceivedPackageValidation.checkEntries(zip, if (streaming) context.filesDir.usableSpace else null)
                val manifest = JSONObject(metadata(zip, "manifest.json"))
                require(manifest.getInt("format_version") == 1) { "收到不支持的资源包。" }
                val catalog = JSONObject(metadata(zip, "catalog.json"))
                val warnings = mutableListOf<String>()
                if (!streaming) ReceivedPackageValidation.checkAssets(zip, catalog, warnings)
                require(warnings.isEmpty()) { "同步图标无效。" }
                val images = catalog.getJSONArray("resources")
                val groups = catalog.getJSONArray("categories")
                val specs = (0 until images.length()).map(images::getJSONObject).associateBy { it.getString("sync_key") }
                require(specs.size == images.length()) { "同步资源包包含重复表情。" }
                for (i in 0 until groups.length()) {
                    val icon = groups.getJSONObject(i).optJSONObject("icon") ?: continue
                    if (icon.optString("type") == "image") {
                        val path = icon.getString("asset_path")
                        require(syncIconAsset.matches(path) && path.startsWith("icons/${icon.getString("asset_sha256")}.")) {
                            "图标哈希或路径无效。"
                        }
                        staged[path] = icon
                    }
                }
                require(specs.keys == assets.keys && staged.keys == assets.icons) { "收到的资源包与同步清单不符。" }
                val importer = ResourceImportService(context, db)
                if (streaming && specs.isNotEmpty()) {
                    check(resourceDir.isDirectory || resourceDir.mkdirs()) { "无法创建资源目录。" }
                    val entries = specs.map { (key, spec) -> key to ReceivedPackageValidation.streamSpec(zip, spec) }
                    require(entries.map { it.second.path }.toSet().size == entries.size) { "同步资源包包含重复文件。" }
                    entries.mapSyncFiles(workers = 2) { (key, spec) ->
                        // ZipFile supports independent entry streams. A staged
                        // resource is invisible until Room commits its row.
                        val isGif = spec.path.endsWith(".gif")
                        val file = File.createTempFile("sync-", if (isGif) ".gif" else ".png", resourceDir)
                        created[key] = file
                        val valid = FileOutputStream(file).use {
                            ReceivedPackageValidation.stageAsset(zip, spec, it).also { ok -> if (ok) it.fd.sync() }
                        }
                        val row = if (valid) inspectAsset(file, spec, isGif, specs.getValue(key).optLong("created_at", System.currentTimeMillis())) else null
                        if (row == null) file.delete()
                        key to row
                    }.forEach { (key, row) -> if (row == null) rejected.add(key) else additions[key] = row }
                } else for ((key, spec) in specs) {
                    currentCoroutineContext().ensureActive()
                    val path = spec.getString("asset_path")
                    val bytes = ReceivedPackageValidation.readAsset(zip, zip.getEntry(path) ?: error("同步图片缺失。"))
                    val content = importer.prepareSyncAsset(bytes, key)
                    check(resourceDir.isDirectory || resourceDir.mkdirs()) { "无法创建资源目录。" }
                    val file = File.createTempFile("sync-", if (content.isAnimated) ".gif" else ".png", resourceDir)
                    created[key] = file
                    FileOutputStream(file).use { it.write(content.bytes); it.fd.sync() }
                    additions[key] = ResourceEntity(filename = file.name, format = content.format,
                        isAnimated = content.isAnimated, syncKey = key, pixelMd5 = content.pixelMd5, fileMd5 = content.fileMd5,
                        width = content.width, height = content.height, byteSize = content.bytes.size.toLong(),
                        createdAt = spec.optLong("created_at", System.currentTimeMillis()))
                }
                for ((asset, icon) in staged) {
                    val path = checkNotNull(PackageIcons.restore(context, zip, icon, createdIcons))
                    verifyIcon(File(context.filesDir, path.removePrefix("file:")), asset)
                    iconPaths[asset] = path
                }
            } else require(!assets.any) { "缺少同步资源包。" }

            for (asset in plan.target.categories.mapNotNull { it.icon?.takeIf { i -> i.type == "image" }?.value }.distinct()) {
                if (asset in iconPaths) continue
                val source = localIcons.getValue(asset)
                val relative = "category_icons/${asset.substringAfter('/')}"
                val targetFile = File(context.filesDir, relative)
                if (!targetFile.exists()) {
                    check(targetFile.parentFile!!.isDirectory || targetFile.parentFile!!.mkdirs())
                    // Copy resource-backed icons so a later resource deletion cannot break a category.
                    createdIcons.add(targetFile)
                    source.copyTo(targetFile)
                }
                verifyIcon(targetFile, asset)
                iconPaths[asset] = "file:$relative"
            }
            return block(prepared)
        } finally {
            // A peer can reject an already staged image before final approval.
            val committed = prepared.committedPlan
            created.forEach { (key, file) -> if (committed == null || key in committed.held) file.delete() }
            if (committed == null && createdIcons.isNotEmpty()) withContext(NonCancellable) {
                PackageIcons.discardUnused(db, createdIcons)
            }
        }
    }

    private fun inspectAsset(file: File, spec: ReceivedPackageValidation.StreamedSpec, gif: Boolean, createdAt: Long): ResourceEntity? {
        val header = ByteArray(if (gif) 6 else 8)
        try { file.inputStream().use { java.io.DataInputStream(it).readFully(header) } }
        catch (_: java.io.EOFException) { return null }
        if (gif && String(header, Charsets.US_ASCII) !in setOf("GIF87a", "GIF89a")) return null
        if (!gif && !header.contentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (!gif) {
            // A decoded bitmap plus the v1 RGBA checksum buffer need memory;
            // this check is based on the phone's heap, not compressed file size.
            if (bounds.outWidth.toLong() * bounds.outHeight > Runtime.getRuntime().maxMemory() / 24) return null
            val bitmap = ResourceHasher.decodeRgba(file) ?: return null
            try { if (SyncKey.png(ResourceHasher.pixelMd5(bitmap)) != spec.key) return null }
            finally { bitmap.recycle() }
        }
        return ResourceEntity(filename = file.name, format = if (gif) "GIF" else "PNG", isAnimated = gif, syncKey = spec.key,
            pixelMd5 = spec.key.substring(2).takeUnless { gif }, fileMd5 = spec.fileMd5,
            width = bounds.outWidth, height = bounds.outHeight, byteSize = spec.size, createdAt = createdAt)
    }

    internal class Prepared(val resources: Map<String, ResourceEntity>, val icons: Map<String, String>, val rejected: Set<String>) {
        var committedPlan: SyncPlan? = null
    }

    fun retire(removed: List<ResourceEntity>, revision: String) {
        ImportIdentityIndex.invalidate(resourceDir, removed.map { it.filename })
        // Room is the source of truth. A crash here cannot reintroduce deleted rows.
        if (removed.isNotEmpty()) {
            val trash = File(context.filesDir, "lan-sync-trash/$revision")
            if (trash.isDirectory || trash.mkdirs())
                removed.forEach { resourceFile(it.filename).renameTo(File(trash, it.filename)) }
        }
    }

    private fun resourceFile(filename: String): File {
        require(filename.isNotBlank() && '/' !in filename && '\\' !in filename && filename !in setOf(".", ".."))
        return File(resourceDir, filename)
    }

    private fun metadata(zip: ZipFile, entry: String): String =
        ReceivedPackageValidation.readMetadata(zip, zip.getEntry(entry) ?: error("资源包缺少 $entry")).toString(Charsets.UTF_8)

    private fun verifyIcon(file: File, asset: String) {
        require(asset.startsWith("icons/${iconDigest(file)}.")) { "分组图标校验失败。" }
    }

    fun iconDigest(file: File): String {
        if (!file.isFile || file.length() !in 1..(48L shl 20)) throw IOException("同步图标不可读取或超出大小限制。")
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65_536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                sha.update(buffer, 0, count)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }
}
