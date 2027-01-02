package com.suzu.test.resource.sync

import android.content.Context
import android.graphics.Bitmap
import android.util.AtomicFile
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.resource.PackageIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

internal const val CLOUD_MANIFEST_LIMIT = 24 * 1024 * 1024
internal enum class CloudAction { SYNC, CLEAR, RECONNECT, AUTOMATIC }
internal class CloudResetException(val generation: String) : IOException("云图库已被清空，需要重新确认同步。")

/** Keep only filenames of existing local images, never image data or a second thumbnail cache. */
internal data class CloudRecent(
    val time: Long, val uploaded: Int, val downloaded: Int, val removedCloud: Int, val removedLocal: Int,
    val uploadFiles: List<String>, val downloadFiles: List<String>
) {
    fun json(): JSONObject = JSONObject().put("time", time)
        .put("uploaded", uploaded).put("downloaded", downloaded)
        .put("removedCloud", removedCloud).put("removedLocal", removedLocal)
        .put("uploadFiles", JSONArray(uploadFiles)).put("downloadFiles", JSONArray(downloadFiles))

    companion object {
        fun read(value: JSONObject): CloudRecent {
            fun names(key: String) = value.getJSONArray(key).let { list -> List(list.length(), list::getString) }
            return CloudRecent(value.getLong("time"), value.getInt("uploaded"), value.getInt("downloaded"),
                value.getInt("removedCloud"), value.getInt("removedLocal"), names("uploadFiles"), names("downloadFiles"))
        }
    }
}

internal interface CloudStore {
    suspend fun clearCloud(marker: ByteArray, progress: (String, Int, Int) -> Unit)
    fun read(): ByteArray?
    fun checkTree(paths: Set<String>) = Unit
    suspend fun download(paths: Collection<String>, write: suspend (String, InputStream) -> Unit)
    suspend fun publish(revision: String, manifest: ByteArray, paths: Set<String>, added: Map<String, File>)
}

internal class CloudSync(private val context: Context, private val db: SuzuDatabase,
                         private val action: CloudAction = CloudAction.SYNC,
                         private val confirmedGeneration: String? = null,
                         private val resolve: CloudPending? = null,
                         private val keep: Boolean = false,
                         private val approval: String? = null,
                         private val progress: (String, Int, Int) -> Unit = { _, _, _ -> }) {
    private val gallery = AndroidSyncLibrary(context, db)
    var skipped = 0
        private set
    var recent: CloudRecent? = null
        private set
    var pending: List<CloudPending> = emptyList()
        private set

    suspend fun sync(owner: String, repoId: Long, token: String): Int =
        run("https://github.com/$owner/SuzuEmojy-Library.git", repoId, token)

    suspend fun syncS3(endpoint: String, region: String, bucket: String, accessKey: String, secretKey: String): Int =
        attempt {
            val store = CloudS3(endpoint, region, bucket, accessKey, secretKey, progress)
            round(store, store.identity)
        }

    internal suspend fun run(remote: String, repoId: Long, token: String): Int = attempt {
        withGit(remote, token) { round(it, "github:$repoId") }
    }

    private suspend fun attempt(block: suspend () -> Int): Int = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                block()
            } catch (e: CloudStaleException) {
                if (action != CloudAction.SYNC && action != CloudAction.AUTOMATIC) throw e
                progress("其他设备已更新，正在重新同步…", 0, 0)
                delay(kotlin.random.Random.nextLong(150, 500))
                block()
            }
        }
    }

    private suspend fun <T> withGit(remote: String, token: String, block: suspend (CloudGit) -> T): T {
        val scratch = File(context.cacheDir, "cloud-transfer")
        val previousHome = System.getProperty("user.home")
        if (scratch.exists()) check(scratch.deleteRecursively())
        try {
            System.setProperty("user.home", scratch.path)
            return CloudGit(scratch, remote, token, progress).use { block(it) }
        } finally {
            if (previousHome != null) System.setProperty("user.home", previousHome) else System.clearProperty("user.home")
            if (scratch.exists()) check(scratch.deleteRecursively())
        }
    }

    suspend fun browse(session: JSONObject): CloudGallery {
        if (session.optString("provider") == "s3") return withContext(Dispatchers.IO) {
            val store = CloudS3(session.getString("endpoint"), session.getString("region"), session.getString("bucket"),
                session.getString("accessKey"), session.getString("secretKey"))
            openGallery(readGallery(store), download = store::download)
        }
        val token = session.getString("access")
        val github = GitHubGallery(session.getLong("repo"), token)
        return withContext(Dispatchers.IO) {
            val bytes = github.manifest()
            if (bytes != null) openGallery(CloudManifest.read(bytes), download = github::download)
            else browseGit(github.verifiedRemote(session.getString("owner")), token)
        }
    }

    internal suspend fun browseGit(remote: String, token: String): CloudGallery = withContext(Dispatchers.IO) {
        lock.withLock {
            withGit(remote, token) { git ->
                val doc = readGallery(git)
                val objects = git.snapshot()
                openGallery(doc, batched = true) { paths, write ->
                    lock.withLock {
                        withGit(remote, token) { batch -> batch.download(objects, paths, write) }
                    }
                }
            }
        }
    }

    private fun readGallery(store: CloudStore): CloudManifest? =
        store.read()?.let(CloudManifest::read)?.also { store.checkTree(it.paths()) }

    private fun openGallery(doc: CloudManifest?, batched: Boolean = false, download: GalleryDownload) =
        CloudGallery(context, db, doc?.library ?: SyncLibrary(emptyList(), emptyList()), doc?.files.orEmpty(),
            batched, download)

    suspend fun preview(session: JSONObject, item: CloudPending): Bitmap? = withContext(Dispatchers.IO) {
        item.localFile?.let { return@withContext localThumbnail(File(context.filesDir, "resources/$it"), 384) }
        browse(session).load(listOf(item.key), 384)[item.key]
    }

    private suspend fun round(store: CloudStore, identity: String): Int {
        recent = null
        pending = emptyList()
        val empty = SyncLibrary(emptyList(), emptyList())
        if (action == CloudAction.CLEAR) {
            progress("正在清空云端图库…", 0, 0)
            val id = newId()
            store.clearCloud(CloudManifest(id, empty, emptyMap(), JSONObject(), id).encode(null), progress)
            return 0
        }
        progress("正在读取云端图库…", 0, 0)
        val old = readGallery(store)
        val original = PackageIcons.sha256(identity.toByteArray()).take(32)
        val peer = old?.generation?.let { PackageIcons.sha256("$original:$it".toByteArray()).take(32) } ?: original
        val journal = AtomicFile(File(context.noBackupFilesDir, "cloud-pending-$peer"))
        gallery.files.recovery.recover()
        val device = gallery.device()
        progress("正在检查图库…", 0, 0)
        val before = gallery.capture(device, peer)
        if (action == CloudAction.RECONNECT && (confirmedGeneration == null || confirmedGeneration != old?.generation))
            throw IOException("云图库已变更，请重新同步。")
        if (old?.generation != null && before.revision == null && action != CloudAction.RECONNECT)
            throw CloudResetException(old.generation)
        if (action == CloudAction.AUTOMATIC && before.revision == null)
            throw IOException("请先手动同步一次。")
        skipped = before.skipped.size
        val common = gallery.common(before)
        if (old == null && before.revision != null) throw IOException("原云图库已不可用，已暂停同步。")
        val remote = old?.library ?: empty
        val outstanding = if (journal.baseFile.exists() || File(journal.baseFile.path + ".bak").exists())
            JSONObject(journal.readFully().decodeToString()) else null
        // A previous publication may have succeeded even if we never received the response.
        val recovered = outstanding?.takeIf { it.getString("base") == before.revision.orEmpty() }?.let {
            if (old?.receipts?.optString(device) == it.getString("revision")) it else it.optJSONObject("confirmed")
        }
        var baseline = common.library
        var local = before.library
        var restored: SyncPlan? = null
        if (recovered != null) {
            val prior = SyncLibrary.read(recovered.getJSONObject("before"))
            val accepted = SyncLibrary.read(recovered.getJSONObject("target"))
            // A deferred row is evidence of the previous edit, not content to download on restart.
            val deferred = before.skipped.toMutableSet()
            recovered.optJSONArray("held")?.let { list -> repeat(list.length()) { deferred.add(list.getString(it)) } }
            val interrupted = conflicts(peer, prior, accepted, local, before, deferred).mapTo(hashSetOf()) { it.key }
            deferred.addAll(interrupted)
            restored = SyncMerge.reconcile(prior, accepted, local, newId(), deferred).other
            local = restored.nextBaseline(local)
            baseline = restored.copy(target = accepted.without(interrupted), held = interrupted).nextBaseline(prior)
        }
        val conflicts = conflicts(peer, baseline, remote, local, before)
        var mergeBase = baseline
        var mergeRemote = remote
        if (resolve != null) {
            if (resolve !in conflicts || action != CloudAction.SYNC) throw CloudSelectionException()
            val key = setOf(resolve.key)
            if (keep) mergeBase = baseline?.without(key)
            else {
                mergeRemote = remote.without(key)
                local = local.without(key)
            }
        }
        val waiting = conflicts.filterNot { it == resolve }
        val held = waiting.mapTo(before.skipped.toMutableSet()) { it.key }
        val localHeld = waiting.count { it.localFile != null }
        val merged = SyncMerge.reconcile(mergeBase, mergeRemote, local, newId(), held, common.held,
            incomplete = keep && resolve != null).other
        val target = merged.target
        // Keep the remote versions of unreadable local images out of the local apply plan.
        val published = merged.nextBaseline(remote)
        val removals = CloudRemovals(remote, published, before, merged, old?.revision,
            approval.takeIf { action == CloudAction.SYNC })
        val changed = old == null || published != remote
        if (!changed && old!!.revision == before.revision && target == before.library.without(held) &&
            common.held == held) {
            journal.delete()
            pending = waiting
            return target.resources.size + localHeld
        }
        val uploads = mutableMapOf<String, File>()
        val files = published.resources.withIndex().associate { (index, item) ->
            if (index % 16 == 0) progress("正在准备图片", index, published.resources.size)
            item.key to (old?.files?.get(item.key) ?: run {
                val asset = before.checks.getValue(item.key).asset
                val source = File(context.filesDir, "resources/${asset.filename}")
                val hash = MessageDigest.getInstance("SHA-256")
                val md5 = MessageDigest.getInstance("MD5")
                source.inputStream().use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        hash.update(buffer, 0, count)
                        md5.update(buffer, 0, count)
                    }
                }
                if (md5.digest().cloudHex() != asset.fileMd5) throw IOException("图库图片已修改，请重试。")
                val name = hash.digest().cloudHex() + if (item.key.startsWith("p:")) ".png" else ".gif"
                uploads[imagePath(name)] = source
                name
            })
        }
        for (asset in SyncAssets.needed(remote, target).icons)
            uploads[iconPath(asset)] = before.icons.getValue(asset)
        val next = if (changed) {
            val revision = newId()
            val receipts = old?.receipts ?: JSONObject()
            CloudManifest(revision, published, files, receipts.put(device, revision), old?.generation)
        } else old!!
        val bindings = merged.bindings.mapNotNull { (id, prior) ->
            if (restored == null) id to prior else restored.bindings[prior]?.let { id to it }
        }.toMap()
        val plan = SyncPlan.create(before.library, held, next.revision, target, bindings,
            held, SyncAssets(emptySet(), emptySet()))
        val incoming = if (plan.receive.any) CloudIncoming(store, files, progress) else null
        return gallery.files.withPrepared(before.icons, plan, null, true, cloud = incoming) { prepared ->
            currentCoroutineContext().ensureActive()
            val approved = plan.afterValidation(prepared.rejected, prepared.rejected)
            skipped += prepared.rejected.size
            if (changed) {
                val manifest = next.encode(old?.revision)
                val entry = JSONObject().put("base", before.revision.orEmpty()).put("revision", next.revision)
                    .put("held", JSONArray(approved.held))
                    .put("before", before.library.json()).put("target", approved.nextBaseline(baseline).json())
                // Preserve the last confirmed checkpoint if this follow-up push fails.
                if (recovered != null) {
                    recovered.remove("confirmed")
                    entry.put("confirmed", recovered)
                }
                val out = journal.startWrite()
                try {
                    out.write(entry.toString().toByteArray())
                    journal.finishWrite(out)
                } catch (error: Exception) {
                    journal.failWrite(out)
                    throw error
                }
                store.publish(next.revision, manifest, next.paths(), uploads)
            }
            progress("正在更新本机图库…", 0, 0)
            val checkpoint = if (recovered == null) common else
                SyncHistory.Checkpoint(common.history, common.revision, baseline, common.held)
            gallery.apply(before, approved, prepared, checkpoint)
            journal.delete()
            pending = waiting
            val added = files.keys.filterNot { old?.files?.containsKey(it) == true }
            val received = prepared.resources.values
            val removedCloud = removals.cloudCount
            val removedLocal = removals.localCount
            if (added.isNotEmpty() || received.isNotEmpty() || removedCloud != 0 || removedLocal != 0) {
                recent = CloudRecent(System.currentTimeMillis(), added.size, received.size, removedCloud, removedLocal,
                    added.take(4).map { before.rows.resources.getValue(it).filename },
                    received.take(4).map { it.filename })
            }
            approved.target.resources.size + localHeld
        }
    }

    private companion object {
        val lock = Mutex()
        fun newId() = UUID.randomUUID().toString().replace("-", "")
    }
}

private class CloudManifest(
    val revision: String, val library: SyncLibrary, val files: Map<String, String>, val receipts: JSONObject,
    val generation: String?
) {
    fun paths(): Set<String> = files.values.mapTo(mutableSetOf(), ::imagePath).apply {
        for (group in library.categories) group.icon?.takeIf { it.type == "image" }?.let { add(iconPath(it.value)) }
    }

    fun encode(parent: String?): ByteArray {
        // Held cloud rows are restored after validating the merge target.
        if (library.resources.size > 35_000) throw IOException("云图库清单过大。")
        val bytes = JSONObject().put("version", if (generation == null) 1 else 2)
            .put("generation", generation).put("revision", revision)
            .put("parent", parent ?: JSONObject.NULL).put("library", library.json())
            .put("files", JSONObject(files)).put("receipts", receipts).toString().toByteArray()
        if (bytes.size > CLOUD_MANIFEST_LIMIT) throw IOException("云图库清单过大。")
        return bytes
    }

    companion object {
        private val asset = Regex("[a-f0-9]{64}\\.(png|gif)")
        fun read(bytes: ByteArray): CloudManifest {
            val doc = JSONObject(bytes.decodeToString())
            val revision = doc.getString("revision")
            val generation = if (doc.isNull("generation")) null else doc.getString("generation")
            require(syncId.matches(revision) && (if (generation == null) doc.getInt("version") == 1
                else doc.getInt("version") == 2 && syncId.matches(generation))) { "云图库清单格式不正确。" }
            if (doc.optBoolean("clearing")) throw IOException("云端清空尚未完成，请稍后重试或重新清空。")
            val library = SyncLibrary.read(doc.getJSONObject("library"))
            val mapping = doc.getJSONObject("files")
            require(mapping.length() == library.resources.size)
            val files = library.resources.associate { item ->
                val name = mapping.getString(item.key)
                require(asset.matches(name) && (name.endsWith(".png") == item.key.startsWith("p:")))
                item.key to name
            }
            require(files.values.toSet().size == files.size) { "云图库图片重复。" }
            return CloudManifest(revision, library, files, doc.getJSONObject("receipts"), generation)
        }
    }
}
