package com.suzu.test.resource.sync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.NullProgressMonitor
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectIdRef
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.lib.Ref
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.storage.pack.PackConfig
import org.eclipse.jgit.transport.FilterSpec
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.Transport
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.eclipse.jgit.treewalk.TreeWalk
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest

/** One shallow tree, no checkout. Each requested batch owns its own temporary object store. */
internal class CloudGit(private val scratch: File, private val remote: String, token: String,
                        private val progress: (String, Int, Int) -> Unit) : CloudStore, AutoCloseable {
    private val auth = UsernamePasswordCredentialsProvider("x-access-token", token)
    private val git = Git.init().setBare(true).setDirectory(File(scratch, "meta")).call()
    private val repo get() = git.repository
    private var head: ObjectId? = null
    private val tree = mutableMapOf<String, ObjectId>()

    private fun transport(repository: Repository) = Transport.open(repository, remote).apply {
        credentialsProvider = auth
        timeout = 150
    }

    private fun fetch(repository: Repository, ids: Collection<ObjectId>) {
        val wants = ids.distinct().map { ObjectIdRef.Unpeeled(Ref.Storage.NETWORK, it.name, it) }
        transport(repository).use { tx ->
            tx.openFetch().use { it.fetch(NullProgressMonitor.INSTANCE, wants, emptySet()) }
        }
    }

    override fun read(): ByteArray? {
        val tip = transport(repo).use { tx ->
            tx.setDepth(1)
            tx.setFilterSpec(FilterSpec.fromFilterLine("blob:none"))
            tx.openFetch().use { connection ->
                val ref = connection.getRef(BRANCH)
                if (ref == null) {
                    require(connection.refs.none { it.name.startsWith(Constants.R_HEADS) }) {
                        "该仓库已有其他内容，不能作为空图库使用。"
                    }
                    return null
                }
                connection.fetch(NullProgressMonitor.INSTANCE, listOf(ref), emptySet())
                ref.objectId
            }
        }
        head = tip
        TreeWalk(repo).use { walk ->
            walk.addTree(repo.resolve("${tip.name}^{tree}"))
            walk.isRecursive = true
            while (walk.next()) {
                require(walk.getFileMode(0) == FileMode.REGULAR_FILE)
                tree[walk.pathString] = walk.getObjectId(0)
            }
        }
        val manifest = tree.remove(MANIFEST) ?: throw IOException("云图库缺少清单。")
        fetch(repo, listOf(manifest))
        return repo.open(manifest, Constants.OBJ_BLOB).getBytes(CLOUD_MANIFEST_LIMIT)
    }

    override fun checkTree(paths: Set<String>) {
        require(tree.keys == paths) { "云图库文件与清单不一致。" }
    }

    // A gallery view needs only the blob IDs, never an open repository between batches.
    fun snapshot(): Map<String, ObjectId> = tree

    override suspend fun download(paths: Collection<String>, write: suspend (String, InputStream) -> Unit) =
        download(tree, paths, write)

    suspend fun download(objects: Map<String, ObjectId>, paths: Collection<String>,
                         write: suspend (String, InputStream) -> Unit) {
        val batch = File(scratch, "batch")
        for (group in paths.chunked(64)) {
            currentCoroutineContext().ensureActive()
            Git.init().setBare(true).setDirectory(batch).call().use { temp ->
                val store = temp.repository
                fetch(store, group.map(objects::getValue))
                for (path in group) {
                    currentCoroutineContext().ensureActive()
                    store.open(objects.getValue(path), Constants.OBJ_BLOB).openStream().use { write(path, it) }
                }
            }
            check(batch.deleteRecursively())
        }
    }

    override suspend fun publish(revision: String, manifest: ByteArray, paths: Set<String>, added: Map<String, File>) {
        commit(revision, manifest, paths, added, false)
    }

    override suspend fun clearCloud(marker: ByteArray, progress: (String, Int, Int) -> Unit) {
        if (read() == null) return
        val owned = Regex("data/(images|category_icons)/[a-f0-9]{2}/[a-f0-9]{64}\\.(png|gif|jpg|jpeg|webp|bmp)")
        require(tree.keys.all(owned::matches)) { "图库分支中存在其他文件，未清空。" }
        commit(org.json.JSONObject(marker.decodeToString()).getString("revision"), marker, emptySet(), emptyMap(), true)
    }

    private suspend fun commit(revision: String, manifest: ByteArray, paths: Set<String>, added: Map<String, File>, reset: Boolean) {
        var packed = 0
        val next = repo.newObjectInserter().use { inserter ->
            val index = DirCache.newInCore()
            val builder = index.builder()
            for (path in (paths + MANIFEST).sorted()) {
                currentCoroutineContext().ensureActive()
                val id = if (path == MANIFEST) inserter.insert(Constants.OBJ_BLOB, manifest)
                else tree[path] ?: run {
                    val source = added.getValue(path)
                    val sha = MessageDigest.getInstance("SHA-256")
                    val inserted = DigestInputStream(source.inputStream(), sha).use {
                        inserter.insert(Constants.OBJ_BLOB, source.length(), it)
                    }
                    check(sha.digest().cloudHex() == path.substringAfterLast('/').substringBefore('.')) {
                        "图库文件已修改，请重新同步。"
                    }
                    progress("正在打包图片", ++packed, added.size)
                    inserted
                }
                builder.add(DirCacheEntry(path).apply {
                    fileMode = FileMode.REGULAR_FILE
                    setObjectId(id)
                })
            }
            builder.finish()
            val actor = PersonIdent("SuzuEmojy Sync", "sync@users.noreply.github.com")
            val commit = CommitBuilder().apply {
                setTreeId(index.writeTree(inserter))
                if (!reset) head?.let { setParentId(it) }
                author = actor
                committer = actor
                message = revision
            }
            inserter.insert(commit).also { inserter.flush() }
        }
        currentCoroutineContext().ensureActive()
        val update = RemoteRefUpdate(repo, next.name, next, BRANCH, reset, null, head ?: ObjectId.zeroId())
        val context = currentCoroutineContext()
        val label = if (reset) "正在清空云端图库" else "正在上传到 GitHub"
        progress(label, 0, 0)
        transport(repo).use { tx ->
            // PNGs and GIFs are already compressed; avoid keeping the delta window in memory.
            tx.setPackConfig(PackConfig(repo).apply { setDeltaCompress(false); setThreads(1) })
            tx.push(object : ProgressMonitor {
                private var total = 0
                private var done = 0
                override fun start(totalTasks: Int) = Unit
                override fun beginTask(title: String, totalWork: Int) {
                    done = 0
                    total = totalWork.coerceAtLeast(0)
                    progress(label, 0, total)
                }
                override fun update(completed: Int) {
                    done += completed
                    if (total > 0 && (done % 8 == 0 || done >= total)) progress(label, done, total)
                }
                override fun endTask() = progress(label, 0, 0)
                override fun isCancelled() = !context.isActive
                override fun showDuration(enabled: Boolean) = Unit
            }, listOf(update))
        }
        when (update.status) {
            RemoteRefUpdate.Status.OK, RemoteRefUpdate.Status.UP_TO_DATE -> Unit
            RemoteRefUpdate.Status.REJECTED_REMOTE_CHANGED, RemoteRefUpdate.Status.REJECTED_NONFASTFORWARD ->
                throw CloudStaleException()
            else -> throw IOException("云图库未接受更新，请检查仓库权限。")
        }
    }

    override fun close() {
        auth.clear()
        git.close()
    }

    private companion object {
        const val BRANCH = "refs/heads/suzu-sync-v1"
        const val MANIFEST = "data/manifest.json"
    }
}

internal fun ByteArray.cloudHex() = joinToString("") { "%02x".format(it) }
