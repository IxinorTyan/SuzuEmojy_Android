package com.suzu.test.resource.sync

import com.suzu.test.resource.PackageIcons
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal class CloudStaleException : IOException("其他设备已更新云图库，请重新同步。")
internal class CloudSelectionException : IOException("图片状态已变化，请重新同步。")
internal class CloudDeleteException(val cloudCount: Int, val localCount: Int, val stamp: String) :
    IOException("同步将移除较多图片，请确认。") {
    val localFiles get() = localCount
}

internal data class CloudPending(val key: String, val stamp: String, val localFile: String?,
                                 val keywords: List<String>, val categories: List<String>) {
    fun json(): JSONObject = JSONObject().put("key", key).put("stamp", stamp).put("localFile", localFile)
        .put("keywords", JSONArray(keywords)).put("categories", JSONArray(categories))

    companion object {
        fun read(value: JSONObject): CloudPending {
            fun list(key: String) = value.getJSONArray(key).let { a -> List(a.length(), a::getString) }
            return CloudPending(value.getString("key"), value.getString("stamp"),
                if (value.isNull("localFile")) null else value.getString("localFile"),
                list("keywords"), list("categories"))
        }
    }
}

/** A decision belongs to one image and its surviving edit, not to unrelated changes elsewhere. */
internal fun conflicts(peer: String, base: SyncLibrary?, remote: SyncLibrary, local: SyncLibrary,
                       before: AndroidSyncLibrary.Capture, ignored: Set<String> = before.skipped): List<CloudPending> {
    if (base == null) return emptyList()
    val left = remote.resources.associateBy { it.key }
    val right = local.resources.associateBy { it.key }
    val cloudGroups = remote.categories.associateBy { it.id }
    val localGroups = local.categories.associateBy { it.id }
    return base.resources.mapNotNull { prior ->
        if (prior.key in ignored) return@mapNotNull null
        val a = left[prior.key]
        val b = right[prior.key]
        if ((a == null) == (b == null)) return@mapNotNull null
        val edited = a ?: checkNotNull(b)
        val groups = if (a == null) localGroups else cloudGroups
        if (prior.keywords.toSet() == edited.keywords.toSet() &&
            prior.categories.filter(groups::containsKey).toSet() == edited.categories.toSet()) return@mapNotNull null
        val names = edited.categories.map { groups.getValue(it).name }
        val filename = if (a == null) before.rows.resources[prior.key]?.filename else null
        val fingerprint = JSONArray().put(peer).put(prior.json()).put(edited.json()).put(a == null)
            .put(filename).put(JSONArray(names))
        CloudPending(prior.key, PackageIcons.sha256(fingerprint.toString().toByteArray()), filename, edited.keywords, names)
    }
}

internal fun massDeletion(count: Int, total: Int) =
    count > 0 && (count == total || count >= 100 || count >= 10 && count * 10 >= total * 3)

internal class CloudRemovals(remote: SyncLibrary, published: SyncLibrary, before: AndroidSyncLibrary.Capture,
                             plan: SyncPlan, revision: String?, approval: String?) {
    private val cloud = SyncAssets.needed(published, remote).keys
    private val local = SyncAssets.needed(plan.target, before.library).keys - plan.held
    val cloudCount get() = cloud.size
    val localCount get() = local.size

    init {
        if (massDeletion(cloudCount, remote.resources.size) || massDeletion(localCount, before.library.resources.size)) {
            val files = JSONArray()
            for ((key, row) in before.rows.resources) files.put(JSONArray().put(key).put(row.filename).put(row.fileMd5))
            val data = JSONArray().put(before.rows.baseline.peer).put(revision).put(before.revision)
                .put(before.library.json()).put(files).put(JSONArray(cloud.sorted())).put(JSONArray(local.sorted()))
            val stamp = PackageIcons.sha256(data.toString().toByteArray())
            if (stamp != approval) throw CloudDeleteException(cloudCount, localCount, stamp)
        }
    }
}
