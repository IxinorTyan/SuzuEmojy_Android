package com.suzu.test.resource

import com.suzu.test.db.dao.ResourceDao
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.clean.ResourceCleaner
import com.suzu.test.resource.hash.ResourceHasher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Additional local lookup, not a new sync identity or a fuzzy similarity rule. */
internal class SentImageMatch(
    private val cache: File,
    private val resources: File,
    private val dao: ResourceDao
) {
    internal class Match(
        val resource: ResourceEntity,
        private val original: File,
        private val sourceRevision: String,
        private val gif: File,
        private val gifRevision: String
    ) {
        fun isCurrent(): Boolean = revision(original) == sourceRevision && revision(gif) == gifRevision &&
            original.inputStream().use { ResourceHasher.fileMd5(it) } == resource.fileMd5
    }

    private data class Cached(val revision: String, val key: String?)
    private data class Candidate(val resource: ResourceEntity, val gif: File, val revision: String)
    private val indexed = HashMap<String, Cached>()
    private val mutex = Mutex()
    private val directory = File(cache, "send/gif_output")
    private var stamps: Map<String, String>? = null
    private var candidates = HashMap<String, MutableList<Candidate>>()

    // Batch preparation runs in parallel. New committed rows join the same
    // index without reading or decoding the entire library for each new image.
    suspend fun remember(resourceId: Long) = mutex.withLock {
        if (stamps != null) dao.getById(resourceId)?.let { add(it) }
    }

    suspend fun find(incoming: ResourceCleaner.DecodedStaticImage): Match? = mutex.withLock {
        val files = listOf(directory, File(cache, "send")).flatMap { it.listFiles()?.toList().orEmpty() }
            .filter { it.isFile && it.extension == "gif" }.associateBy { it.name }
        if (files.isEmpty()) return@withLock null
        val current = files.values.associate { it.path to revision(it) }
        if (current != stamps) {
            indexed.keys.retainAll(current.keys)
            candidates.clear()
            for (resource in dao.getAllResources()) {
                currentCoroutineContext().ensureActive()
                add(resource)
            }
            stamps = current
        }
        var matched: Match? = null
        for (candidate in candidates[incoming.md5].orEmpty()) {
            currentCoroutineContext().ensureActive()
            val resource = dao.getById(candidate.resource.id) ?: continue
            if (resource.filename != candidate.resource.filename || resource.fileMd5 != candidate.resource.fileMd5 || resource.isAnimated) continue
            val original = File(resources, resource.filename)
            val gif = candidate.gif
            if (!original.isFile || revision(gif) != candidate.revision) continue
            val sourceStamp = revision(original)
            if (original.inputStream().use { ResourceHasher.fileMd5(it) } != resource.fileMd5) continue
            val equal = decode(gif)?.use { incoming.matches(it) } == true
            if (!equal || revision(original) != sourceStamp || revision(gif) != candidate.revision) continue
            if (matched != null && matched.resource.id != resource.id) return@withLock null
            matched = Match(resource, original, sourceStamp, gif, candidate.revision)
        }
        matched
    }

    private fun add(resource: ResourceEntity) {
        if (resource.isAnimated) return
        val original = File(resources, resource.filename)
        // Old share caches bound the file digest; old IME names did not bind a revision.
        val paths = listOf(StaticSendCache.path(original, resource.fileMd5, directory),
            File(cache, "send/share_${resource.fileMd5}.gif"))
        for (gif in paths) {
            if (!gif.isFile) continue
            val stamp = revision(gif)
            val cached = indexed[gif.path]?.takeIf { it.revision == stamp } ?: run {
                Cached(stamp, decode(gif)?.use { it.md5 }).also { indexed[gif.path] = it }
            }
            val key = cached.key ?: continue
            val list = candidates.getOrPut(key) { mutableListOf() }
            list.removeAll { it.resource.id == resource.id && it.gif == gif }
            list.add(Candidate(resource, gif, stamp))
        }
    }

    private fun decode(file: File): ResourceCleaner.DecodedStaticImage? {
        val bytes = file.readBytes()
        if (!ResourceCleaner.isSingleFrameGif(bytes)) return null
        return ResourceCleaner.decodeStatic(bytes, normalize = true)
    }

    private companion object {
        fun revision(file: File): String = "${file.isFile}:${file.length()}:${file.lastModified()}"
    }
}
