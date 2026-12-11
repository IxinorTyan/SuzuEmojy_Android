package com.suzu.test.resource

import android.content.Context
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
    private val context: Context,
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

    private val mutex = Mutex()

    suspend fun find(incoming: ResourceCleaner.DecodedStaticImage): Match? = mutex.withLock {
        ImportIdentityIndex(context, resources).use { index ->
            index.discoverSends(cache, dao)
            var matched: Match? = null
            for (candidate in index.sends(incoming.md5)) {
                currentCoroutineContext().ensureActive()
                if (candidate.source.parentFile?.canonicalFile != resources.canonicalFile) continue
                val resource = dao.getByFilename(candidate.source.name) ?: continue
                if (resource.fileMd5 != candidate.sourceMd5 || resource.isAnimated) continue
                val original = File(resources, resource.filename)
                val gif = candidate.gif
                if (!original.isFile || revision(original) != candidate.sourceRevision || revision(gif) != candidate.gifRevision) continue
                val sourceStamp = revision(original)
                if (original.inputStream().use { ResourceHasher.fileMd5(it) } != resource.fileMd5) continue
                val equal = decode(gif)?.use { incoming.matches(it) } == true
                if (!equal || revision(original) != sourceStamp || revision(gif) != candidate.gifRevision) continue
                if (matched != null && matched.resource.id != resource.id) return@withLock null
                matched = Match(resource, original, sourceStamp, gif, candidate.gifRevision)
            }
            matched
        }
    }

    private fun decode(file: File): ResourceCleaner.DecodedStaticImage? {
        val bytes = file.readBytes()
        if (!ResourceCleaner.isSingleFrameGif(bytes)) return null
        return ResourceCleaner.decodeStatic(bytes, normalize = true)
    }

    private companion object {
        fun revision(file: File): String = ImportIdentityIndex.revision(file)
    }
}
