package com.suzu.test.resource.sync

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.PackageIcons
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.resource.WireOriginals
import com.suzu.test.resource.exportpkg.ResourcePackageExportService
import com.suzu.test.resource.hash.ResourceHasher
import com.suzu.test.resource.importpkg.ReceivedPackageValidation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipFile

internal class SyncExport(
    val assets: SyncAssets, val categories: List<CategoryEntity>, val resources: List<ResourceEntity>,
    val memberships: Map<Long, List<Int>>, val images: Map<Long, File>
)

/** Owns ZIP validation, staged files and retirement of deleted resources. */
internal class SyncFiles(private val context: Context, private val db: SuzuDatabase, val recovery: SyncFileRecovery) {
    private val resourceDir = File(context.filesDir, "resources")

    suspend fun checkAssets(rows: Collection<ResourceEntity>, originals: Map<Long, String>): List<SyncFileCheck> =
        rows.toList().mapSyncFiles { resource ->
            val asset = WireOriginals.asset(resource, originals)
            SyncFileCheck.capture(resourceFile(asset.filename), asset)
        }

    suspend fun export(before: AndroidSyncLibrary.Capture, file: File, send: SyncAssets, streaming: Boolean) {
        ResourcePackageExportService(context, db).exportForSync(Uri.fromFile(file), before.select(send), streaming)
        ZipFile(file).use { ReceivedPackageValidation.checkEntries(it, streaming) }
    }

    /** Prepare and validate all files before either device mutates its library. */
    suspend fun <T> withPrepared(
        localIcons: Map<String, File>, plan: SyncPlan, incoming: File?, streaming: Boolean,
        cloud: CloudIncoming? = null, block: suspend (Prepared) -> T
    ): T {
        val assets = plan.receive
        val additions = linkedMapOf<String, ResourceEntity>()
        val iconPaths = mutableMapOf<String, String>()
        val rejected = linkedSetOf<String>()
        val icons = plan.target.categories.mapNotNull { it.icon?.takeIf { i -> i.type == "image" }?.value }.distinct()
        val iconDir = File(context.filesDir, "category_icons")
        val needsStage = assets.any || icons.any { localIcons[it]?.parentFile != iconDir }
        val stage = if (needsStage) UUID.randomUUID().toString() else null
        val prefix = "sync-$stage-"
        val targets = PackageIcons.Targets(context, prefix, recovery::committedIcons)
        val prepared = Prepared(additions, iconPaths, rejected, stage)
        try {
            if (stage != null) recovery.begin(stage)
            val staged = mutableMapOf<String, JSONObject>()
            if (cloud != null) {
                cloud.stage(assets, resourceDir, prefix, targets, iconPaths) { file, spec ->
                    val row = inspectAsset(file, spec, file.extension == "gif", System.currentTimeMillis())
                    if (row == null) {
                        check(file.delete())
                        rejected.add(spec.key)
                    } else additions[spec.key] = row
                }
            } else if (incoming != null) ZipFile(incoming).use { zip ->
                ReceivedPackageValidation.checkEntries(zip, streaming, context.filesDir.usableSpace)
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
                        val file = File.createTempFile(prefix, if (isGif) ".gif" else ".png", resourceDir)
                        val valid = FileOutputStream(file).use {
                            ReceivedPackageValidation.stageAsset(zip, spec, it).also { ok -> if (ok) it.fd.sync() }
                        }
                        val row = if (valid) inspectAsset(file, spec, isGif, specs.getValue(key).optLong("created_at", System.currentTimeMillis())) else null
                        if (row == null) check(file.delete())
                        key to row
                    }.forEach { (key, row) -> if (row == null) rejected.add(key) else additions[key] = row }
                } else for ((key, spec) in specs) {
                    currentCoroutineContext().ensureActive()
                    val path = spec.getString("asset_path")
                    val bytes = ReceivedPackageValidation.readAsset(zip, zip.getEntry(path) ?: error("同步图片缺失。"))
                    val content = importer.prepareSyncAsset(bytes, key)
                    check(resourceDir.isDirectory || resourceDir.mkdirs()) { "无法创建资源目录。" }
                    val file = File.createTempFile(prefix, if (content.isAnimated) ".gif" else ".png", resourceDir)
                    FileOutputStream(file).use { it.write(content.bytes); it.fd.sync() }
                    additions[key] = ResourceEntity(filename = file.name, format = content.format,
                        isAnimated = content.isAnimated, syncKey = key, pixelMd5 = content.pixelMd5, fileMd5 = content.fileMd5,
                        width = content.width, height = content.height, byteSize = content.bytes.size.toLong(),
                        createdAt = spec.optLong("created_at", System.currentTimeMillis()))
                }
                for ((asset, icon) in staged) {
                    val path = checkNotNull(PackageIcons.restore(targets, zip, icon))
                    verifyIcon(File(context.filesDir, path.removePrefix("file:")), asset)
                    iconPaths[asset] = path
                }
            } else require(!assets.any) { "缺少同步资源包。" }

            for (asset in icons) {
                if (asset in iconPaths) continue
                val source = localIcons.getValue(asset)
                val targetFile = if (source.parentFile == iconDir) source else targets.resolve(asset.substringAfter('/'))
                if (!targetFile.exists()) {
                    check(targetFile.parentFile!!.isDirectory || targetFile.parentFile!!.mkdirs())
                    // Copy resource-backed icons so a later resource deletion cannot break a category.
                    source.copyTo(targetFile)
                }
                verifyIcon(targetFile, asset)
                iconPaths[asset] = "file:category_icons/${targetFile.name}"
            }
            return block(prepared)
        } finally {
            if (!prepared.committed && stage != null) withContext(NonCancellable) { recovery.abort(stage) }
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

    internal class Prepared(val resources: Map<String, ResourceEntity>, val icons: Map<String, String>,
        val rejected: Set<String>, val stage: String?) {
        var committed = false
    }

    fun discardRejected(prepared: Prepared, plan: SyncPlan) {
        for ((key, row) in prepared.resources) {
            if (key in plan.held) check(resourceFile(row.filename).delete())
        }
    }

    private fun resourceFile(filename: String): File {
        require(filename.isNotBlank() && '/' !in filename && '\\' !in filename && filename !in setOf(".", ".."))
        return File(resourceDir, filename)
    }

    private fun metadata(zip: ZipFile, entry: String): String =
        ReceivedPackageValidation.readMetadata(zip, zip.getEntry(entry) ?: error("资源包缺少 $entry")).toString(Charsets.UTF_8)

    private suspend fun verifyIcon(file: File, asset: String) {
        require(asset.startsWith("icons/${PackageIcons.iconDigest(file)}.")) { "分组图标校验失败。" }
    }
}
