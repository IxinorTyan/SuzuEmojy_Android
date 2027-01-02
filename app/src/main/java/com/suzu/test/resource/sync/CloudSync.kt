package com.suzu.test.resource.sync

import android.content.Context
import android.util.AtomicFile
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.resource.PackageIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

internal interface CloudStore {
    fun read(): ByteArray?
    fun checkTree(paths: Set<String>) = Unit
    suspend fun download(paths: Collection<String>, write: suspend (String, InputStream) -> Unit)
    suspend fun publish(revision: String, manifest: ByteArray, paths: Set<String>, added: Map<String, File>)
}

internal class CloudSync(private val context: Context, db: SuzuDatabase) {
    private val gallery = AndroidSyncLibrary(context, db)

    suspend fun sync(owner: String, repoId: Long, token: String): Int =
        run("https://github.com/$owner/SuzuEmojy-Library.git", repoId, token)

    suspend fun syncS3(endpoint: String, region: String, bucket: String, accessKey: String, secretKey: String): Int =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val store = CloudS3(endpoint, region, bucket, accessKey, secretKey)
                round(store, store.identity)
            }
        }

    internal suspend fun run(remote: String, repoId: Long, token: String): Int = withContext(Dispatchers.IO) {
        lock.withLock {
            val scratch = File(context.cacheDir, "cloud-transfer")
            val previousHome = System.getProperty("user.home")
            if (scratch.exists()) check(scratch.deleteRecursively())
            try {
                System.setProperty("user.home", scratch.path)
                CloudGit(scratch, remote, token).use { round(it, "github:$repoId") }
            } finally {
                if (previousHome != null) System.setProperty("user.home", previousHome) else System.clearProperty("user.home")
                if (scratch.exists()) check(scratch.deleteRecursively())
            }
        }
    }

    private suspend fun round(store: CloudStore, identity: String): Int {
        val peer = PackageIcons.sha256(identity.toByteArray()).take(32)
        val journal = AtomicFile(File(context.noBackupFilesDir, "cloud-pending-$peer"))
        gallery.files.recovery.recover()
        val device = gallery.device()
        val before = gallery.capture(device, peer)
        if (before.skipped.isNotEmpty()) throw IOException("部分图片无法校验，已暂停同步。")
        val common = gallery.common(before)
        val old = store.read()?.let { CloudManifest.read(it) }
        if (old == null && before.revision != null) throw IOException("原云图库已不可用，已暂停同步。")
        if (old != null) store.checkTree(old.paths())
        val remote = old?.library ?: SyncLibrary(emptyList(), emptyList())
        val pending = if (journal.baseFile.exists() || File(journal.baseFile.path + ".bak").exists())
            JSONObject(journal.readFully().decodeToString()) else null
        // A previous publication may have succeeded even if we never received the response.
        val recovered = pending?.takeIf { it.getString("base") == before.revision.orEmpty() }?.let {
            if (old?.receipts?.optString(device) == it.getString("revision")) it else it.optJSONObject("confirmed")
        }
        val baseline = recovered?.let { SyncLibrary.read(it.getJSONObject("target")) } ?: common.library
        val restored = recovered?.let {
            merge(SyncLibrary.read(it.getJSONObject("before")), baseline!!, before.library)
        }
        val merged = merge(baseline, remote, restored?.target ?: before.library)
        val target = merged.target
        val changed = old == null || target != remote
        if (!changed && old!!.revision == before.revision && target == before.library) {
            journal.delete()
            return target.resources.size
        }
        val uploads = mutableMapOf<String, File>()
        val files = target.resources.associate { item ->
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
            CloudManifest(revision, target, files, receipts.put(device, revision))
        } else old!!
        val bindings = merged.bindings.mapNotNull { (id, prior) ->
            if (restored == null) id to prior else restored.bindings[prior]?.let { id to it }
        }.toMap()
        val plan = SyncPlan.create(before.library, emptySet(), next.revision, target, bindings,
            emptySet(), SyncAssets(emptySet(), emptySet()))
        val incoming = if (plan.receive.any) CloudIncoming(store, files) else null
        gallery.files.withPrepared(before.icons, plan, null, true, cloud = incoming) { prepared ->
            currentCoroutineContext().ensureActive()
            if (changed) {
                val entry = JSONObject().put("base", before.revision.orEmpty()).put("revision", next.revision)
                    .put("before", before.library.json()).put("target", target.json())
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
                store.publish(next.revision, next.encode(old?.revision), next.paths(), uploads)
            }
            gallery.apply(before, plan, prepared, common)
            journal.delete()
        }
        return target.resources.size
    }

    private fun merge(base: SyncLibrary?, remote: SyncLibrary, local: SyncLibrary): SyncPlan {
        val result = SyncMerge.reconcile(base, remote, local, newId())
        if (result.conflicts.any { it.kind == SyncMerge.Kind.RESOURCE_DELETE_EDIT })
            throw IOException("同一张图片在一端被删除、另一端被修改，已暂停同步。")
        return result.other
    }

    private companion object {
        val lock = Mutex()
        fun newId() = UUID.randomUUID().toString().replace("-", "")
    }
}

private class CloudManifest(
    val revision: String, val library: SyncLibrary, val files: Map<String, String>, val receipts: JSONObject
) {
    fun paths(): Set<String> = files.values.mapTo(mutableSetOf(), ::imagePath).apply {
        for (group in library.categories) group.icon?.takeIf { it.type == "image" }?.let { add(iconPath(it.value)) }
    }

    fun encode(parent: String?): ByteArray = JSONObject().put("version", 1).put("revision", revision)
        .put("parent", parent ?: JSONObject.NULL).put("library", library.json())
        .put("files", JSONObject(files)).put("receipts", receipts).toString().toByteArray()

    companion object {
        private val asset = Regex("[a-f0-9]{64}\\.(png|gif)")
        fun read(bytes: ByteArray): CloudManifest {
            val doc = JSONObject(bytes.decodeToString())
            val revision = doc.getString("revision")
            require(doc.getInt("version") == 1 && syncId.matches(revision)) { "云图库清单格式不正确。" }
            val library = SyncLibrary.read(doc.getJSONObject("library"))
            val mapping = doc.getJSONObject("files")
            require(mapping.length() == library.resources.size)
            val files = library.resources.associate { item ->
                val name = mapping.getString(item.key)
                require(asset.matches(name) && (name.endsWith(".png") == item.key.startsWith("p:")))
                item.key to name
            }
            require(files.values.toSet().size == files.size) { "云图库图片重复。" }
            return CloudManifest(revision, library, files, doc.getJSONObject("receipts"))
        }
    }
}
