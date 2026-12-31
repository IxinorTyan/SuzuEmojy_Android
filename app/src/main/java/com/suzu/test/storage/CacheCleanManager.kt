package com.suzu.test.storage

import android.content.Context
import android.net.Uri
import com.bumptech.glide.Glide
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.dao.ResourceDao
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.ime.diag.ImageSendDiagnostics
import com.suzu.test.log.TestLog
import com.suzu.test.resource.ImportIdentityIndex
import com.suzu.test.resource.StaticSendCache
import com.suzu.test.resource.similar.SimilarityScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.text.DecimalFormat
import java.util.UUID

object CacheCleanManager {

    private const val MODULE = "CacheCleanManager"
    private const val DEFAULT_MAX_AGE_MS = 10 * 60 * 1000L // 10 分钟

    private const val DAY_MS = 24 * 60 * 60 * 1000L
    private val legacySend = Regex("""share_[0-9a-f]{32}\.gif""")
    private val conversion = Regex("""static_v1_[0-9a-f]{32}\.gif|\.static-send-[0-9]+\.part""")

    data class CleanResult(
        val freedBytes: Long,      // 释放字节数
        val deletedCount: Int,     // send/ 删除成功数
        val failedCount: Int       // send/ 删除失败数
    )

    /**
     * 递归计算整个 cacheDir 的总占用体积
     */
    suspend fun getCacheSizeBytes(context: Context): Long = withContext(Dispatchers.IO) {
        try {
            calculateDirectorySize(context.cacheDir)
        } catch (e: Exception) {
            TestLog.e(MODULE, "计算 cacheDir 大小异常: ${e.message}", e)
            0L
        }
    }

    private fun calculateDirectorySize(dir: File?): Long {
        if (dir == null || !dir.exists() || Files.isSymbolicLink(dir.toPath())) return 0L
        if (dir.isFile) return dir.length()
        var size = 0L
        val children = dir.listFiles() ?: return 0L
        for (child in children) {
            size += if (child.isDirectory) calculateDirectorySize(child) else child.length()
        }
        return size
    }

    private fun files(dir: File): List<File> {
        if (Files.isSymbolicLink(dir.toPath())) return emptyList()
        return dir.listFiles()?.filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }.orEmpty()
    }

    suspend fun cleanExpired(context: Context, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): CleanResult = withContext(Dispatchers.IO) {
        val send = File(context.cacheDir, "send")
        if (Files.isSymbolicLink(send.toPath())) return@withContext CleanResult(0, 0, 0)
        val cutoff = System.currentTimeMillis() - maxAgeMs
        val targets = files(send).filterNot { legacySend.matches(it.name) } +
            listOf("overlay-work", "overlay-attempts", "wechat-probe").flatMap { files(File(send, it)) }
        var freed = 0L
        var deleted = 0
        var failed = 0
        for (file in targets) {
            if (file.lastModified() !in 1 until cutoff) continue
            val len = file.length()
            val removed = file.delete()
            if (removed) {
                deleted++
                freed += len
            } else if (file.exists()) failed++ else continue
            val record = ImageSendDiagnostics.recordForFile(file.absolutePath)
            ImageSendDiagnostics.recordCleanup(
                eventId = record?.eventId,
                uri = record?.uri?.takeIf { it.isNotBlank() }?.let(Uri::parse),
                file = file,
                reason = "缓存清理 cleanExpired（超过${maxAgeMs / 1000}秒）",
                beforeExists = true,
                beforeLength = len,
                result = if (removed) "SUCCESS" else "FAILED"
            )
        }
        TestLog.i(MODULE, "cleanExpired 完成: 删除 $deleted 个过期文件, 失败 $failed 个, 释放 ${formatSize(freed)}")
        CleanResult(freed, deleted, failed)
    }

    // Only prune after the normal full-library warmup completes, never from a category scan.
    internal suspend fun maintainLibrary(context: Context, index: ImportIdentityIndex, dao: ResourceDao, manual: Boolean = false) {
        val cache = context.cacheDir
        val send = File(cache, "send")
        val output = StaticSendCache.directory(context)
        val cutoff = System.currentTimeMillis() - DAY_MS
        val old = if (Files.isSymbolicLink(send.toPath())) emptyList() else
            files(output).filter { conversion.matches(it.name) } + files(send).filter { legacySend.matches(it.name) }
        val candidates = old.filter { it.lastModified() in 1 until cutoff }.toMutableSet()
        val liveIds = if (!manual && File(cache, "similarity-v1.db").isFile) HashSet<Long>() else null
        val resources = File(context.filesDir, "resources")
        fun keep(row: ResourceEntity) {
            liveIds?.add(row.id)
            if (candidates.isNotEmpty() && !row.isAnimated) {
                candidates.remove(File(send, "share_${row.fileMd5}.gif"))
                candidates.remove(StaticSendCache.path(File(resources, row.filename), row.fileMd5, output))
            }
        }
        if (!manual) index.warmGifs(dao, ::keep)
        else if (candidates.isNotEmpty()) index.forEachResource(dao) { keep(it) }
        for (file in candidates) {
            if (file.lastModified() in 1 until cutoff) file.delete()
        }
        if (liveIds != null) SimilarityScanner.pruneCache(context, liveIds)
    }

    // Startup cleanup can overlap a new transfer. Only reap ZIPs owned by a previous process.
    private val transferPrefix = "suzu-lan-${UUID.randomUUID()}-"
    private val transferZip = Regex("""suzu-lan-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}-[0-9]+\.zip""")

    internal fun temporaryTransfer(cache: File): File = File.createTempFile(transferPrefix, ".zip", cache)

    internal fun cleanAbandonedImports(context: Context) {
        val cache = context.cacheDir
        val cutoff = System.currentTimeMillis() - DAY_MS
        for (file in files(cache)) {
            if (file.extension != "zip" || file.name.startsWith(transferPrefix)) continue
            if (transferZip.matches(file.name) ||
                ((file.name.startsWith("import_tmp_") || file.name.startsWith("suzu-lan-")) &&
                    file.lastModified() in 1 until cutoff)) file.delete()
        }
        val targets = files(File(cache, "import_previews")) + files(File(cache, "picker_results"))
        for (file in targets) if (file.lastModified() in 1 until cutoff) file.delete()
    }

    /**
     * 删除资源包导入过程中遗留的临时 ZIP。
     *
     * 只匹配 cacheDir 根目录下由导入服务生成的 import_tmp_*.zip，
     * 不递归、不删除其他缓存文件。
     */
    suspend fun cleanImportTempZipFiles(context: Context): CleanResult = withContext(Dispatchers.IO) {
        val cacheDir = context.cacheDir
        val targets = cacheDir.listFiles { file, name ->
            file == cacheDir && name.startsWith("import_tmp_") && name.endsWith(".zip")
        }?.filter { it.isFile } ?: emptyList()

        var freed = 0L
        var deleted = 0
        var failed = 0
        targets.forEach { file ->
            val length = file.length()
            if (file.delete()) {
                deleted++
                freed += length
            } else if (file.exists()) {
                failed++
            }
        }

        if (deleted > 0 || failed > 0) {
            TestLog.i(MODULE, "清理 zip 导入临时文件: 删除 $deleted 个, 失败 $failed 个, 释放 ${formatSize(freed)}")
        }
        CleanResult(freed, deleted, failed)
    }

    // Clear managed caches through their owners; keep active transfers and reusable send identities.
    suspend fun cleanAll(context: Context, dao: ResourceDao = SuzuDatabase.getInstance(context).resourceDao()): CleanResult = withContext(Dispatchers.IO) {
        val beforeSize = calculateDirectorySize(context.cacheDir)

        // Glide 的磁盘缓存由 Glide 自身管理，先使用其 API 清理。
        try {
            Glide.get(context.applicationContext).clearDiskCache()
        } catch (e: Exception) {
            TestLog.e(MODULE, "Glide clearDiskCache 异常: ${e.message}", e)
        }

        SimilarityScanner.pruneCache(context, emptySet())
        ImportIdentityIndex(context, File(context.filesDir, "resources")).use { index ->
            maintainLibrary(context, index, dao, manual = true)
        }
        val result = cleanExpired(context)
        val afterSize = calculateDirectorySize(context.cacheDir)
        return@withContext result.copy(freedBytes = (beforeSize - afterSize).coerceAtLeast(0L))
    }

    /**
     * 删除指定的 zip 导入预览暂存文件。
     *
     * 只允许删除 cacheDir/import_previews 目录下的文件，避免调用方传入
     * 非暂存路径时误删正式资源。
     */
    suspend fun cleanImportPreviewFiles(
        context: Context,
        paths: Collection<String?> = emptyList()
    ): CleanResult = withContext(Dispatchers.IO) {
        val previewDir = File(context.cacheDir, "import_previews")
        val allowedPath = runCatching { previewDir.canonicalPath + File.separator }.getOrNull()
            ?: return@withContext CleanResult(0L, 0, 0)

        val targets = if (paths.isEmpty()) {
            previewDir.listFiles()?.filter { it.isFile } ?: emptyList()
        } else {
            paths.filterNotNull()
                .map { File(it) }
                .filter { file ->
                    runCatching {
                        file.isFile && file.canonicalPath.startsWith(allowedPath)
                    }.getOrDefault(false)
                }
        }.distinctBy { it.absolutePath }

        var freed = 0L
        var deleted = 0
        var failed = 0
        targets.forEach { file ->
            val length = file.length()
            if (file.delete()) {
                deleted++
                freed += length
            } else if (file.exists()) {
                failed++
            }
        }

        if (deleted > 0 || failed > 0) {
            TestLog.i(MODULE, "清理 zip 导入预览: 删除 $deleted 个, 失败 $failed 个, 释放 ${formatSize(freed)}")
        }
        CleanResult(freed, deleted, failed)
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        var digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt()
        if (digitGroups >= units.size) digitGroups = units.size - 1
        val df = DecimalFormat("#,##0.##")
        return "${df.format(bytes / Math.pow(1024.0, digitGroups.toDouble()))} ${units[digitGroups]}"
    }
}
