package com.suzu.test.resource.exportpkg

import android.content.Context
import android.net.Uri
import com.suzu.test.BuildConfig
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.log.TestLog
import com.suzu.test.resource.PackageIcons
import com.suzu.test.resource.WireOriginals
import com.suzu.test.resource.lansync.mapSyncFiles
import com.suzu.test.resource.sync.SyncAssets
import com.suzu.test.resource.sync.SyncKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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

    internal suspend fun exportForSync(targetUri: Uri, assets: SyncAssets, streaming: Boolean): PackageExportSummary =
        export(targetUri, "SuzuEmojy", emptyList(), PackageExportScope.ALL, assets, streaming, null)

    private suspend fun export(
        targetUri: Uri, packageName: String, selectedCategoryIds: List<Long>, exportScope: PackageExportScope,
        syncAssets: SyncAssets?, streaming: Boolean, onProgress: ((PackageExportProgress) -> Unit)?
    ): PackageExportSummary {
        val packageBaseName = normalizePackageName(packageName)
        val exportAll = exportScope == PackageExportScope.ALL
        require(exportAll || selectedCategoryIds.isNotEmpty()) { "请至少选择一个分组" }
        val resourcesDir = File(context.filesDir, "resources")
        val resourceDao = database.resourceDao()
        val categoryDao = database.categoryDao()
        val relationDao = database.resourceCategoryDao()

        val allCategories = categoryDao.getAllCategories()
        val exportCategories = if (exportAll) {
            allCategories
        } else {
            val selected = selectedCategoryIds.toSet()
            allCategories.filter { it.id in selected }
        }
        val categoryIdToRef = exportCategories.mapIndexed { index, category ->
            category.id to (index + 1)
        }.toMap()
        val preserveOrder = syncAssets == null
        val categoryMemberships = if (preserveOrder) mutableMapOf<Long, MutableList<Int>>() else null
        if (exportAll && categoryMemberships != null) {
            relationDao.getAllRelationsForSync().forEach { relation ->
                val ref = categoryIdToRef[relation.categoryId] ?: return@forEach
                categoryMemberships.getOrPut(relation.resourceId) { mutableListOf() }.add(ref)
            }
        }

        val exportedResources = mutableListOf<ExportedResource>()
        val skipped = mutableListOf<JSONObject>()
        var totalAssetBytes = 0L
        var relationsCount = 0

        val resources = if (exportAll) {
            resourceDao.getAllResourcesOrderedList()
        } else {
            val dedup = linkedMapOf<Long, ResourceEntity>()
            exportCategories.forEach { category ->
                val ref = categoryIdToRef.getValue(category.id)
                relationDao.getResourcesForCategoryList(category.id).forEach { resource ->
                    dedup.putIfAbsent(resource.id, resource)
                    categoryMemberships?.getOrPut(resource.id) { mutableListOf() }?.add(ref)
                }
            }
            dedup.values.sortedWith(compareBy<ResourceEntity> { it.sortOrder }.thenByDescending { it.id })
        }

        val originals = WireOriginals.read(database)
        val selectedResources = resources.filter { syncAssets == null || it.syncKey in syncAssets.keys }
            .map { WireOriginals.asset(it, originals) }
        val totalResourcesCount = selectedResources.size
        val parallel = if (streaming) selectedResources.mapSyncFiles { resource ->
            packResource(resource, resourcesDir, categoryIdToRef, relationDao, categoryMemberships)
        } else null
        selectedResources.forEachIndexed { index, resource ->
            currentCoroutineContext().ensureActive()
            onProgress?.invoke(PackageExportProgress(PackageExportStage.PACKING, index, totalResourcesCount, resource.filename))
            val packed = if (parallel != null) parallel[index] else packResource(
                resource = resource,
                resourcesDir = resourcesDir,
                categoryIdToRef = categoryIdToRef,
                relationDao = relationDao,
                categoryMemberships = categoryMemberships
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
        val iconAssets = linkedMapOf<String, ByteArray>()
        val warnings = JSONArray()
        val categoriesJson = JSONArray().apply {
            exportCategories.forEachIndexed { index, category ->
                currentCoroutineContext().ensureActive()
                val icon = try {
                    if (syncAssets != null && syncAssets.icons.isEmpty()) null
                    else PackageIcons.pack(context, database, category.iconPath, iconAssets, syncAssets?.icons)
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
            .put("total_icon_bytes", iconAssets.values.sumOf { it.size.toLong() })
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
        categoryIdToRef: Map<Long, Int>,
        relationDao: com.suzu.test.db.dao.ResourceCategoryDao,
        categoryMemberships: Map<Long, List<Int>>?
    ): ExportedResource? {
        val sourceFile = File(resourcesDir, resource.filename)
        if (!sourceFile.exists() || !sourceFile.isFile) return null

        val fileSize = sourceFile.length()
        if (fileSize <= 0) return null

        val assetSha256 = runCatching { streamSha256Hex(sourceFile) }.getOrNull() ?: return null

        val syncKey = resource.syncKey.ifBlank {
            if (resource.isAnimated) {
                val fileMd5 = runCatching { streamMd5Hex(sourceFile) }.getOrNull() ?: return null
                SyncKey.gif(fileMd5)
            } else {
                SyncKey.png(resource.pixelMd5.orEmpty())
            }
        }

        val categoryRefs = if (categoryMemberships != null) categoryMemberships[resource.id].orEmpty()
        else relationDao.getCategoryIdsByResourceId(resource.id)
            .mapNotNull { categoryId -> categoryIdToRef[categoryId] }
            .distinct()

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
        iconAssets: Map<String, ByteArray>,
        streaming: Boolean,
        onProgress: ((PackageExportProgress) -> Unit)?
    ) {
        val output = context.contentResolver.openOutputStream(targetUri, "w")
            ?: throw IllegalStateException("无法打开导出目标文件")
        output.use { stream ->
            ZipOutputStream(stream).use { zip ->
                putEntry(zip, "manifest.json", manifest.toString(2).toByteArray(Charsets.UTF_8))
                putEntry(zip, "catalog.json", catalog.toString(2).toByteArray(Charsets.UTF_8))
                iconAssets.forEach { (path, bytes) ->
                    currentCoroutineContext().ensureActive()
                    putEntry(zip, path, bytes)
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

    private fun streamMd5Hex(file: File): String = streamDigestHex("MD5", file)

    private fun streamSha256Hex(file: File): String = streamDigestHex("SHA-256", file)

    private fun streamDigestHex(algorithm: String, file: File): String {
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var bytesRead = input.read(buffer)
            while (bytesRead != -1) {
                digest.update(buffer, 0, bytesRead)
                bytesRead = input.read(buffer)
            }
        }
        val bytes = digest.digest()
        return bytes.joinToString("") { "%02x".format(it) }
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
