package com.suzu.test.resource.importpkg

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.db.entity.ResourceCategoryEntity
import com.suzu.test.log.TestLog
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.resource.PackageIcons
import com.suzu.test.resource.ImportCategoryIcons
import com.suzu.test.resource.KeywordUtils
import com.suzu.test.storage.CacheCleanManager
import com.suzu.test.ui.import.ImportFailReason
import com.suzu.test.ui.import.ImportItemRecord
import com.suzu.test.ui.import.ImportItemType
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

enum class PackageImportStage {
    COPYING,
    PARSING,
    IMPORTING
}

data class PackageImportSummary(
    val successCount: Int,
    val duplicateCount: Int,
    val failCount: Int,
    val attachedCategoryNames: List<String>,
    val warnings: List<String> = emptyList()
)

data class PackageImportExecutionResult(
    val records: List<ImportItemRecord>,
    val summary: PackageImportSummary
)

class ResourcePackageImportService(
    private val context: Context,
    private val database: SuzuDatabase,
    private val resourceImportService: ResourceImportService
) {

    companion object {
        private const val MODULE = "ResourcePackageImport"
        private val packageImports = Mutex()
    }

    suspend fun importFromZip(
        packageUri: Uri,
        onProgress: (stage: PackageImportStage, progress: Long, total: Long) -> Unit
    ): PackageImportExecutionResult = packageImports.withLock { importZip(packageUri, null, onProgress) }

    /** The caller owns this private, already downloaded file; do not make a second copy or generate previews. */
    internal suspend fun importReceivedZip(
        file: File,
        onProgress: (stage: PackageImportStage, progress: Long, total: Long) -> Unit
    ): PackageImportExecutionResult = packageImports.withLock { importZip(Uri.fromFile(file), file, onProgress) }

    private suspend fun importZip(
        packageUri: Uri,
        receivedFile: File?,
        onProgress: (stage: PackageImportStage, progress: Long, total: Long) -> Unit
    ): PackageImportExecutionResult = withContext(Dispatchers.IO) {
        val cacheDir = context.cacheDir
        val previewTempPaths = mutableListOf<String>()
        val createdIcons = mutableListOf<File>()
        val warnings = mutableListOf<String>()
        var importCompleted = false

        // 每次导入开始前，清理上一次残留的临时文件和预览文件
        if (receivedFile == null) CacheCleanManager.cleanImportPreviewFiles(context)
        val oldTempFiles = if (receivedFile == null) cacheDir.listFiles { _, name -> name.startsWith("import_tmp_") } else null
        oldTempFiles?.forEach {
            try {
                it.delete()
            } catch (e: Exception) {
                TestLog.w(MODULE, "清理残留临时文件失败: ${it.name}, ${e.message}")
            }
        }

        // 检查包大小与可用空间
        var packageSize: Long = -1L
        if (receivedFile == null) context.contentResolver.query(packageUri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex != -1) {
                    packageSize = cursor.getLong(sizeIndex)
                }
            }
        }

        if (packageSize > 0) {
            val usableSpace = cacheDir.usableSpace
            if (usableSpace < packageSize) {
                throw IllegalStateException("存储空间不足，无法导入该资源包")
            }
        }

        val tempZipFile = receivedFile ?: File(cacheDir, "import_tmp_${System.currentTimeMillis()}.zip")
        try {
            // 阶段一：拷贝临时文件
            if (receivedFile == null) context.contentResolver.openInputStream(packageUri)?.use { input ->
                tempZipFile.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var bytesCopied = 0L
                    var bytes = input.read(buffer)
                    while (bytes >= 0) {
                        ensureActive()
                        output.write(buffer, 0, bytes)
                        bytesCopied += bytes
                        onProgress(PackageImportStage.COPYING, bytesCopied, packageSize)
                        bytes = input.read(buffer)
                    }
                }
            } ?: throw IllegalArgumentException("无法读取 zip 文件")

            // 阶段二：解析 manifest 与 catalog
            onProgress(PackageImportStage.PARSING, 0L, 0L)

            ZipFile(tempZipFile).use { zipFile ->
                if (receivedFile != null) ReceivedPackageValidation.checkEntries(zipFile)
                val manifestEntry = zipFile.getEntry("manifest.json")
                    ?: throw IllegalArgumentException("资源包缺少 manifest.json")
                val catalogEntry = zipFile.getEntry("catalog.json")
                    ?: throw IllegalArgumentException("资源包缺少 catalog.json")

                val manifestJson = if (receivedFile == null) zipFile.getInputStream(manifestEntry).use { it.readBytes() }
                    else ReceivedPackageValidation.readMetadata(zipFile, manifestEntry)
                val catalogJson = if (receivedFile == null) zipFile.getInputStream(catalogEntry).use { it.readBytes() }
                    else ReceivedPackageValidation.readMetadata(zipFile, catalogEntry)

                val manifest = JSONObject(manifestJson.decodeToString())
                val formatVersion = manifest.optInt("format_version", -1)
                if (formatVersion != 1) {
                    throw IllegalArgumentException("不支持的资源包版本: $formatVersion")
                }

                val catalog = JSONObject(catalogJson.decodeToString())
                if (receivedFile != null) ReceivedPackageValidation.checkAssets(zipFile, catalog, warnings)
                val categories = parseCategories(catalog.optJSONArray("categories"))
                val categoryRefToName = categories.associate { it.ref to it.name }
                val includeKeywords = manifest.optString("export_scope") != "categories" && manifest.optBoolean("includes_keywords", true)
                val preserveOrder = receivedFile == null && manifest.optBoolean("preserves_order")
                val resources = parseResources(catalog.optJSONArray("resources"), includeKeywords, preserveOrder)

                if (resources.isEmpty() && categories.isEmpty()) {
                    throw IllegalArgumentException("资源包中没有可导入的资源")
                }

                val records = mutableListOf<ImportItemRecord>()
                val categoryNameToResourceIds = linkedMapOf<String, MutableMap<Long, Int>>()
                if (receivedFile == null) categories.forEach { categoryNameToResourceIds.getOrPut(it.name) { linkedMapOf() } }
                val importedIds = mutableListOf<Long>()

                var successCount = 0
                var duplicateCount = 0
                var failCount = 0

                val totalCount = resources.size.toLong()

                for ((index, resource) in resources.withIndex()) {
                    ensureActive()
                    // 阶段三：逐项导入资源
                    onProgress(PackageImportStage.IMPORTING, index.toLong(), totalCount)

                    val assetEntry = zipFile.getEntry(resource.assetPath)
                    if (assetEntry == null) {
                        failCount++
                        records.add(
                            ImportItemRecord(
                                sourceUri = packageUri,
                                type = ImportItemType.FAILED,
                                syncKey = resource.syncKey,
                                resourceId = null,
                                filename = resource.displayName,
                                existingResourceId = null,
                                existingFilename = null,
                                failReason = ImportFailReason.READ_FAILED,
                                previewFilePath = null
                            )
                        )
                        continue
                    }

                    val assetBytes = if (receivedFile == null) zipFile.getInputStream(assetEntry).use { it.readBytes() }
                        else ReceivedPackageValidation.readAsset(zipFile, assetEntry)
                    if (assetBytes.isEmpty()) {
                        failCount++
                        records.add(
                            ImportItemRecord(
                                sourceUri = packageUri,
                                type = ImportItemType.FAILED,
                                syncKey = resource.syncKey,
                                resourceId = null,
                                filename = resource.displayName,
                                existingResourceId = null,
                                existingFilename = null,
                                failReason = ImportFailReason.READ_FAILED,
                                previewFilePath = null
                            )
                        )
                        continue
                    }

                    val previewFilePath = if (receivedFile == null) createPreviewTempFile(resource, assetBytes) else null
                    if (previewFilePath != null) {
                        previewTempPaths.add(previewFilePath)
                    }

                    try {
                        val result = when {
                            receivedFile != null -> resourceImportService.importSynced(assetBytes, resource.syncKey)
                            preserveOrder -> resourceImportService.importFromOrderedPackage(assetBytes)
                            else -> resourceImportService.importFromPackage(assetBytes)
                        }
                        val resourceId = result.resourceId
                        if (resource.keywords.isNotBlank()) {
                            database.withTransaction {
                                val dao = database.resourceDao()
                                val existing = dao.getById(resourceId)
                                if (existing != null) dao.updateKeywords(resourceId, KeywordUtils.mergeTags(existing.keywords, resource.keywords))
                            }
                        }
                        if (result.isDuplicate) {
                            duplicateCount++
                            records.add(
                                ImportItemRecord(
                                    sourceUri = packageUri,
                                    type = ImportItemType.DUPLICATE,
                                    syncKey = result.syncKey,
                                    resourceId = result.resourceId,
                                    filename = result.filename,
                                    existingResourceId = result.existingResourceId,
                                    existingFilename = result.existingFilename,
                                    failReason = null,
                                    previewFilePath = previewFilePath
                                )
                            )
                        } else {
                            successCount++
                            if (preserveOrder) importedIds.add(resourceId)
                            records.add(
                                ImportItemRecord(
                                    sourceUri = packageUri,
                                    type = ImportItemType.NEW_ADDED,
                                    syncKey = result.syncKey,
                                    resourceId = result.resourceId,
                                    filename = result.filename,
                                    existingResourceId = null,
                                    existingFilename = null,
                                    failReason = null,
                                    previewFilePath = previewFilePath
                                )
                            )
                        }

                        for (ref in resource.categoryRefs) {
                            val name = categoryRefToName[ref] ?: continue
                            val members = categoryNameToResourceIds.getOrPut(name) { linkedMapOf() }
                            val position = resource.categoryOrders[ref] ?: index
                            members[resourceId] = minOf(members[resourceId] ?: position, position)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        TestLog.e(MODULE, "导入资源失败: asset=${resource.assetPath}, error=${e.message}", e)
                        failCount++
                        val reason = when {
                            e.message?.contains("Unsupported format", ignoreCase = true) == true -> ImportFailReason.UNSUPPORTED_OTHER
                            e.message?.contains("decode", ignoreCase = true) == true -> ImportFailReason.DECODE_FAILED
                            else -> ImportFailReason.UNKNOWN
                        }
                        records.add(
                            ImportItemRecord(
                                sourceUri = packageUri,
                                type = ImportItemType.FAILED,
                                syncKey = resource.syncKey,
                                resourceId = null,
                                filename = resource.displayName,
                                existingResourceId = null,
                                existingFilename = null,
                                failReason = reason,
                                previewFilePath = previewFilePath
                            )
                        )
                    }
                }

                // 导入彻底完成时，报告最后的进度 100%
                onProgress(PackageImportStage.IMPORTING, totalCount, totalCount)

                val categoryIcons = linkedMapOf<String, String>()
                for (category in categories) {
                    ensureActive()
                    categoryNameToResourceIds.getOrPut(category.name) { linkedMapOf() }
                    val existing = database.categoryDao().getCategoryByName(category.name)
                    if (PackageIcons.isValid(context, database, existing?.iconPath)) continue
                    try {
                        PackageIcons.restore(context, zipFile, category.icon, createdIcons)?.let { categoryIcons[category.name] = it }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        warnings.add("${category.name}: 图标已跳过 (${e.message})")
                    }
                }
                database.withTransaction {
                    if (preserveOrder) database.resourceDao().moveResourcesToBack(importedIds)
                    attachCategories(categoryNameToResourceIds, categoryIcons, preserveOrder)
                }

                importCompleted = true
                PackageImportExecutionResult(
                    records = records,
                    summary = PackageImportSummary(
                        successCount = successCount,
                        duplicateCount = duplicateCount,
                        failCount = failCount,
                        attachedCategoryNames = categoryNameToResourceIds.keys.toList(),
                        warnings = warnings
                    )
                )
            }
        } finally {
            // 导入任务被页面返回取消后，仍必须完成暂存清理。
            withContext(NonCancellable) {
                try {
                    if (receivedFile == null && tempZipFile.exists()) {
                        tempZipFile.delete()
                    }
                } catch (e: Exception) {
                    TestLog.w(MODULE, "删除临时 zip 文件失败: ${e.message}")
                }
                if (!importCompleted) {
                    // A transaction may have committed just as cancellation arrived.
                    val referencedIcons = database.categoryDao().getAllCategories().mapNotNull { it.iconPath }.toSet()
                    createdIcons.filter { "file:category_icons/${it.name}" !in referencedIcons }.forEach { it.delete() }
                    // 中断可能发生在文件写入完成但路径尚未登记的瞬间，
                    // 因此不能只按 previewTempPaths 清理，必须清理整个导入预览目录。
                    if (receivedFile == null) CacheCleanManager.cleanImportPreviewFiles(context)
                }
            }
        }
    }

    private fun createPreviewTempFile(resource: CatalogResource, assetBytes: ByteArray): String? {
        return try {
            val previewDir = File(context.cacheDir, "import_previews").apply { mkdirs() }
            val suffix = resource.assetPath.substringAfterLast('.', "").takeIf { it.isNotBlank() }?.let { ".$it" } ?: ""
            val safeBase = (resource.syncKey.ifBlank { resource.displayName.ifBlank { resource.assetPath.substringAfterLast('/') } })
                .replace(Regex("""[^\w\-.]+"""), "_")
                .ifBlank { "preview" }
            val previewFile = File(previewDir, "${safeBase}_${System.currentTimeMillis()}$suffix")
            previewFile.writeBytes(assetBytes)
            previewFile.absolutePath
        } catch (e: Exception) {
            TestLog.w(MODULE, "创建预览临时文件失败: ${resource.assetPath}, ${e.message}")
            null
        }
    }

    private suspend fun attachCategories(categoryNameToResourceIds: Map<String, Map<Long, Int>>, icons: Map<String, String>, preserveOrder: Boolean) {
        val categoryDao = database.categoryDao()
        val resourceCategoryDao = database.resourceCategoryDao()

        for ((categoryName, resourceIds) in categoryNameToResourceIds) {
            val existing = categoryDao.getCategoryByName(categoryName)
            val categoryId = if (existing != null) {
                val icon = icons[categoryName]
                if (icon != null && !PackageIcons.isValid(context, database, existing.iconPath)) {
                    categoryDao.updateCategory(existing.copy(iconPath = icon))
                }
                existing.id
            } else {
                val maxSort = categoryDao.getMaxSortOrder() ?: 0
                categoryDao.insertCategory(CategoryEntity(name = categoryName, iconPath = icons[categoryName], sortOrder = maxSort + 1))
            }

            val now = System.currentTimeMillis()
            var sort = if (preserveOrder) resourceCategoryDao.getMaxSortOrderForCategory(categoryId) ?: 0
                else resourceCategoryDao.getMinSortOrderForCategory(categoryId) ?: 0
            val members = if (preserveOrder) resourceIds.entries.sortedBy { it.value }.map { it.key } else resourceIds.keys
            for (resourceId in members) {
                sort += if (preserveOrder) 1 else -1
                resourceCategoryDao.addResourceToCategory(ResourceCategoryEntity(resourceId, categoryId, sort, now))
            }
            // Use the final display order when a category needs a default icon.
            ImportCategoryIcons.assignMissing(context, database, listOf(categoryId))
        }
    }

    private fun readZipEntries(zipBytes: ByteArray): Map<String, ByteArray> {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(zipBytes.inputStream()).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    entries[entry.name] = zis.readAllBytesCompat()
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return entries
    }

    private fun InputStream.readAllBytesCompat(): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = read(buffer)
            if (read <= 0) break
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun parseCategories(array: JSONArray?): List<CatalogCategory> {
        if (array == null) return emptyList()
        val result = mutableListOf<CatalogCategory>()
        val seenRefs = HashSet<Int>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val ref = obj.optInt("ref", -1)
            val name = obj.optString("name").trim()
            if (ref > 0 && name.isNotEmpty()) {
                require(seenRefs.add(ref)) { "分类夹引用重复" }
                result.add(CatalogCategory(ref = ref, name = name, icon = obj.optJSONObject("icon")))
            }
        }
        return result
    }

    private fun parseResources(array: JSONArray?, includeKeywords: Boolean, preserveOrder: Boolean): List<CatalogResource> {
        if (array == null) return emptyList()
        val result = mutableListOf<CatalogResource>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val syncKey = obj.optString("sync_key").trim()
            val assetPath = obj.optString("asset_path").trim()
            val displayName = obj.optString("display_name").trim().ifEmpty { assetPath.substringAfterLast('/') }
            val categoryRefsArray = obj.optJSONArray("category_refs")
            val refs = mutableListOf<Int>()
            if (categoryRefsArray != null) {
                for (j in 0 until categoryRefsArray.length()) {
                    val ref = categoryRefsArray.optInt(j, -1)
                    if (ref > 0) refs.add(ref)
                }
            }
            if (assetPath.isNotEmpty()) {
                result.add(
                    CatalogResource(
                        syncKey = syncKey,
                        assetPath = assetPath,
                        displayName = displayName,
                        keywords = if (includeKeywords) parseKeywords(obj) else "",
                        categoryRefs = refs,
                        categoryOrders = if (preserveOrder) obj.optJSONObject("category_orders")?.let { orders ->
                            refs.mapNotNull { ref -> orders.optInt(ref.toString(), -1).takeIf { it >= 0 }?.let { ref to it } }.toMap()
                        }.orEmpty() else emptyMap()
                    )
                )
            }
        }
        return result
    }

    private data class CatalogCategory(
        val ref: Int,
        val name: String,
        val icon: JSONObject?
    )

    private data class CatalogResource(
        val syncKey: String,
        val assetPath: String,
        val displayName: String,
        val keywords: String,
        val categoryRefs: List<Int>,
        val categoryOrders: Map<Int, Int>
    )

    private fun parseKeywords(obj: JSONObject): String {
        if (!obj.has("keywords")) return ""
        val array = obj.getJSONArray("keywords")
        return KeywordUtils.normalize((0 until array.length()).joinToString(" ") {
            val value = array.get(it)
            require(value is String) { "keywords 必须是字符串列表" }
            value
        })
    }
}
