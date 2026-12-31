package com.suzu.test.resource.exportpkg

import android.content.Context
import android.net.Uri
import com.suzu.test.BuildConfig
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.log.TestLog
import com.suzu.test.resource.PackageIcons
import com.suzu.test.resource.WireOriginals
import com.suzu.test.resource.sync.mapSyncFiles
import com.suzu.test.resource.sync.SyncExport
import com.suzu.test.resource.sync.SyncKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class PackageExportStage {
    PACKING,
    CATALOG,
    WRITING,
    FINALIZING
}

data class PackageExportProgress(
    val stage: PackageExportStage,
    val completed: Int = 0,
    val total: Int = 0,
    val filename: String? = null
)

enum class PackageExportScope { ALL, CATEGORIES }

data class PackageExportSummary(
    val manifest: JSONObject,
    val exportedCount: Int,
    val skippedCount: Int,
    val packageName: String
)

class ResourcePackageExportService(
    private val context: Context,
    private val database: SuzuDatabase
) {
    companion object {
        private const val MODULE = "ResourcePackageExport"
    }

    suspend fun exportToZip(
        targetUri: Uri,
        packageName: String,
        selectedCategoryIds: List<Long> = emptyList(),
        exportScope: PackageExportScope = if (selectedCategoryIds.isEmpty()) PackageExportScope.ALL else PackageExportScope.CATEGORIES,
        onProgress: ((PackageExportProgress) -> Unit)? = null
    ): PackageExportSummary = export(targetUri, packageName, selectedCategoryIds, exportScope, null, false, onProgress)

    internal suspend fun exportForSync(targetUri: Uri, snapshot: SyncExport, streaming: Boolean): PackageExportSummary =
        export(targetUri, "SuzuEmojy", emptyList(), PackageExportScope.ALL, snapshot, streaming, null)

    private suspend fun export(
        targetUri: Uri, packageName: String, selectedCategoryIds: List<Long>, exportScope: PackageExportScope,
        snapshot: SyncExport?, streaming: Boolean, onProgress: ((PackageExportProgress) -> Unit)?
    ): PackageExportSummary {
        val packageBaseName = normalizePackageName(packageName)
        val exportAll = exportScope == PackageExportScope.ALL
        require(exportAll || selectedCategoryIds.isNotEmpty()) { "请至少选择一个分组" }
        val resourcesDir = File(context.filesDir, "resources")
        val resourceDao = database.resourceDao()
        val categoryDao = database.categoryDao()
        val relationDao = database.resourceCategoryDao()

        val syncAssets = snapshot?.assets
        val allCategories = snapshot?.categories ?: categoryDao.getAllCategories()
        val exportCategories = if (exportAll) {
            allCategories
        } else {
            val selected = selectedCategoryIds.toSet()
            allCategories.filter { it.id in selected }
        }
        val categoryIdToRef = if (snapshot != null) emptyMap() else exportCategories.mapIndexed { index, category ->
            category.id to (index + 1)
        }.toMap()
        val preserveOrder = syncAssets == null
        val categoryMemberships = mutableMapOf<Long, MutableList<Int>>()
        if (exportAll && preserveOrder) {
            relationDao.getAllRelationsForSync().forEach { relation ->
                val ref = categoryIdToRef[relation.categoryId] ?: return@forEach
                categoryMemberships.getOrPut(relation.resourceId) { mutableListOf() }.add(ref)
            }
        }

        val exportedResources = mutableListOf<ExportedResource>()
        val skipped = mutableListOf<JSONObject>()
        var totalAssetBytes = 0L
        var relationsCount = 0

        val resources = if (snapshot != null) {
            snapshot.resources
        } else if (exportAll) {
            resourceDao.getAllResourcesOrderedList()
        } else {
            val dedup = linkedMapOf<Long, ResourceEntity>()
            exportCategories.forEach { category ->
                val ref = categoryIdToRef.getValue(category.id)
                relationDao.getResourcesForCategoryList(category.id).forEach { resource ->
                    dedup.putIfAbsent(resource.id, resource)
                    categoryMemberships.getOrPut(resource.id) { mutableListOf() }.add(ref)
                }
            }
            dedup.values.sortedWith(compareBy<ResourceEntity> { it.sortOrder }.thenByDescending { it.id })
        }

        val memberships = snapshot?.memberships ?: categoryMemberships
        val selectedResources = if (snapshot != null) resources else {
            val originals = WireOriginals.read(database)
            resources.map { WireOriginals.asset(it, originals) }
        }
        val totalResourcesCount = selectedResources.size
        val parallel = if (streaming) selectedResources.mapSyncFiles { resource ->
            packResource(resource, resourcesDir, memberships[resource.id].orEmpty())
        } else null
        selectedResources.forEachIndexed { index, resource ->
            currentCoroutineContext().ensureActive()
            onProgress?.invoke(PackageExportProgress(PackageExportStage.PACKING, index, totalResourcesCount, resource.filename))
            val packed = if (parallel != null) parallel[index] else packResource(
                resource, resourcesDir, memberships[resource.id].orEmpty()
            )
            if (packed == null) {
                skipped.add(
                    JSONObject()
                        .put("name", resource.filename)
                        .put("reason", "source file missing or unreadable")
                )
            } else {
                exportedResources.add(packed)
                totalAssetBytes += packed.assetSize
                relationsCount += packed.categoryRefs.size
            }
        }

        onProgress?.invoke(PackageExportProgress(PackageExportStage.CATALOG))
        val iconAssets = linkedMapOf<String, PackageIcons.Attachment>()
        val warnings = JSONArray()
        val categoriesJson = JSONArray().apply {
            exportCategories.forEachIndexed { index, category ->
                currentCoroutineContext().ensureActive()
                val icon = try {
                    if (syncAssets != null && syncAssets.icons.isEmpty()) null
                    else PackageIcons.pack(category.iconPath, iconAssets) {
                        if (snapshot != null) snapshot.images[category.id]
                        else PackageIcons.sourceFile(context, database, category.iconPath) ?: error("图标源文件不存在")
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    warnings.put(JSONObject().put("type", "icon_skipped").put("name", category.name).put("reason", e.message))
                    null
                }
                put(
                    JSONObject()
                        .put("ref", index + 1)
                        .put("name", category.name)
                        .put("icon", icon)
                )
            }
        }

        val orderedResources = if (preserveOrder) exportedResources else exportedResources
            .sortedWith(compareBy<ExportedResource> { it.createdAt }.thenBy { it.displayName }.thenBy { it.syncKey })
        val resourcesJson = JSONArray().apply {
            orderedResources.forEach { item ->
                put(
                    JSONObject()
                        .put("sync_key", item.syncKey)
                        .put("asset_path", item.assetPath)
                        .put("asset_size", item.assetSize)
                        .put("asset_sha256", item.assetSha256)
                        .put("pixel_md5", item.pixelMd5)
                        .put("file_md5", item.fileMd5)
                        .put("format", item.format)
                        .put("is_animated", item.isAnimated)
                        .put("width", item.width)
                        .put("height", item.height)
                        .put("quality_score", item.qualityScore)
                        .apply { if (exportAll) put("keywords", JSONArray(item.keywords)) }
                        .put("created_at", item.createdAt)
                        .put("display_name", item.displayName)
                        .put("category_refs", JSONArray(item.categoryRefs))
                )
            }
        }

        val manifest = JSONObject()
            .put("format_version", 1)
            .apply { if (preserveOrder) put("preserves_order", true) }
            .put("export_scope", if (exportAll) "all" else "categories")
            .put("includes_keywords", exportAll)
            .put("icon_assets", iconAssets.size)
            .put("total_icon_bytes", iconAssets.values.sumOf { it.size })
            .put("warnings", warnings)
            .put("package_id", UUID.randomUUID().toString())
            .put("exporter", "pe")
            .put("app_version", getAppVersion())
            .put("exported_at", System.currentTimeMillis())
            .put(
                "hash_rules",
                JSONObject()
                    .put("static", "p:md5(RGBA bytes)")
                    .put("animated", "f:md5(file bytes)")
            )
            .put(
                "counts",
                JSONObject()
                    .put("resources", exportedResources.size)
                    .put("categories", exportCategories.size)
                    .put("relations", relationsCount)
                    .put("assets", exportedResources.size)
            )
            .put("total_asset_bytes", totalAssetBytes)
            .put("skipped", JSONArray(skipped))

        val catalog = JSONObject()
            .put("categories", categoriesJson)
            .put("resources", resourcesJson)

        if (syncAssets != null) {
            check(exportedResources.map { it.syncKey }.toSet() == syncAssets.keys && iconAssets.keys == syncAssets.icons) {
                "图库资源或图标已变化，请重新同步。"
            }
        }

        writeZip(targetUri, manifest, catalog, exportedResources, iconAssets, streaming, onProgress)

        TestLog.i(
            MODULE,
            "导出完成: package=$packageBaseName, resources=${exportedResources.size}, skipped=${skipped.size}"
        )

        return PackageExportSummary(
            manifest = manifest,
            exportedCount = exportedResources.size,
            skippedCount = skipped.size,
            packageName = packageBaseName
        )
    }

    private suspend fun packResource(
        resource: ResourceEntity,
        resourcesDir: File,
        categoryRefs: List<Int>
    ): ExportedResource? {
        currentCoroutineContext().ensureActive()
        val sourceFile = File(resourcesDir, resource.filename)
        if (!sourceFile.exists() || !sourceFile.isFile) return null

        val fileSize = sourceFile.length()
        if (fileSize <= 0) return null

        val assetSha256 = streamDigestHex("SHA-256", sourceFile) ?: return null

        val syncKey = resource.syncKey.ifBlank {
            if (resource.isAnimated) {
                val fileMd5 = streamDigestHex("MD5", sourceFile) ?: return null
                SyncKey.gif(fileMd5)
            } else {
                SyncKey.png(resource.pixelMd5.orEmpty())
            }
        }

        return ExportedResource(
            syncKey = syncKey,
            assetPath = assetPathFor(resource),
            assetSize = fileSize,
            assetSha256 = assetSha256,
            pixelMd5 = resource.pixelMd5,
            fileMd5 = resource.fileMd5,
            format = resource.format,
            isAnimated = resource.isAnimated,
            width = resource.width,
            height = resource.height,
            qualityScore = resource.qualityScore,
            keywords = parseKeywords(resource.keywords),
            createdAt = resource.createdAt,
            displayName = resource.filename,
            categoryRefs = categoryRefs
        )
    }

    private suspend fun writeZip(
        targetUri: Uri,
        manifest: JSONObject,
        catalog: JSONObject,
        resources: List<ExportedResource>,
        iconAssets: Map<String, PackageIcons.Attachment>,
        streaming: Boolean,
        onProgress: ((PackageExportProgress) -> Unit)?
    ) {
        val output = context.contentResolver.openOutputStream(targetUri, "w")
            ?: throw IllegalStateException("无法打开导出目标文件")
        output.use { stream ->
            ZipOutputStream(stream).use { zip ->
                putEntry(zip, "manifest.json", manifest.toString(2).toByteArray(Charsets.UTF_8))
                putEntry(zip, "catalog.json", catalog.toString(2).toByteArray(Charsets.UTF_8))
                iconAssets.forEach { (path, icon) ->
                    currentCoroutineContext().ensureActive()
                    zip.putNextEntry(ZipEntry(path))
                    icon.writeTo(zip)
                    zip.closeEntry()
                }
                
                if (streaming) zip.setLevel(java.util.zip.Deflater.NO_COMPRESSION)
                val resourcesDir = File(context.filesDir, "resources")
                val total = resources.size
                resources.forEachIndexed { index, item ->
                    currentCoroutineContext().ensureActive()
                    onProgress?.invoke(PackageExportProgress(PackageExportStage.WRITING, index, total, item.displayName))
                    val file = File(resourcesDir, item.displayName)
                    if (file.exists() && file.isFile) {
                        putEntry(zip, item.assetPath, file)
                    }
                }
                onProgress?.invoke(PackageExportProgress(PackageExportStage.FINALIZING))
            }
        }
    }

    private suspend fun putEntry(zip: ZipOutputStream, name: String, file: File) {
        val entry = ZipEntry(name)
        zip.putNextEntry(entry)
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var bytesRead = input.read(buffer)
            while (bytesRead != -1) {
                currentCoroutineContext().ensureActive()
                zip.write(buffer, 0, bytesRead)
                bytesRead = input.read(buffer)
            }
        }
        zip.closeEntry()
    }

    private fun putEntry(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        val entry = ZipEntry(name)
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private suspend fun streamDigestHex(algorithm: String, file: File): String? = try {
        val job = currentCoroutineContext()
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                job.ensureActive()
                val bytesRead = input.read(buffer)
                if (bytesRead == -1) break
                digest.update(buffer, 0, bytesRead)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    } catch (_: IOException) {
        null
    }

    private fun assetPathFor(resource: ResourceEntity): String {
        return if (resource.isAnimated) {
            "assets/f-${resource.fileMd5}.gif"
        } else {
            "assets/p-${resource.pixelMd5.orEmpty()}.png"
        }
    }

    private fun getAppVersion(): String {
        return runCatching {
            if (BuildConfig.DEBUG) {
                "${BuildConfig.VERSION_NAME}-debug"
            } else {
                BuildConfig.VERSION_NAME
            }
        }.getOrDefault("unknown")
    }

    private fun normalizeName(value: String): String {
        return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC).trim()
    }

    private fun normalizePackageName(value: String): String {
        val raw = normalizeName(value)
        val safe = raw.replace(Regex("""[\\/:*?"<>|]"""), "_")
            .replace(Regex("""\s+"""), "_")
            .trim('_', '.', ' ')
        return if (safe.isBlank()) {
            "suzuemojy_${System.currentTimeMillis()}"
        } else {
            safe
        }
    }

    private fun parseKeywords(value: String): List<String> {
        if (value.isBlank()) return emptyList()
        return value.split(Regex("""\s+"""))
            .map { normalizeName(it) }
            .filter { it.isNotBlank() }
            .distinct()
    }

    private data class ExportedResource(
        val syncKey: String,
        val assetPath: String,
        val assetSize: Long,
        val assetSha256: String,
        val pixelMd5: String?,
        val fileMd5: String,
        val format: String,
        val isAnimated: Boolean,
        val width: Int,
        val height: Int,
        val qualityScore: Double,
        val keywords: List<String>,
        val createdAt: Long,
        val displayName: String,
        val categoryRefs: List<Int>
    )
}
