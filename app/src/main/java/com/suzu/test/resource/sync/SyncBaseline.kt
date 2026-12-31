package com.suzu.test.resource.sync

import com.suzu.test.db.dao.LanSyncStateDao
import com.suzu.test.db.entity.LanSyncStateEntity
import com.suzu.test.resource.PackageIcons
import org.json.JSONObject

/** The small history index participates in the same stale-capture check as the ID mapping. */
internal data class SyncBaseline private constructor(
    val device: String, val peer: String, val revision: String?, private val bindings: String?,
    private val historyIndex: String?
) {
    val history = SyncHistory(peer, revision, historyIndex)
    private val ids = bindings?.let(::JSONObject)

    fun categoryId(local: Long): String =
        ids?.optString(local.toString())?.takeIf(String::isNotBlank)
            ?: PackageIcons.sha256("$device:$local".toByteArray()).take(32)

    suspend fun commit(state: LanSyncStateDao, next: String, categories: Map<String, Long>, update: SyncHistory.Update) {
        val mapping = JSONObject()
        categories.forEach { (id, local) -> mapping.put(local.toString(), id) }
        val encoded = mapping.toString()
        if (encoded != bindings) state.write(LanSyncStateEntity("bindings:$peer", encoded))
        update.commit(state, next)
        if (next != revision) state.write(LanSyncStateEntity("$REVISION_PREFIX$peer", next))
    }

    companion object {
        const val REVISION_PREFIX = "revision:"

        suspend fun read(state: LanSyncStateDao, device: String, peer: String) =
            SyncBaseline(device, peer, state.read("$REVISION_PREFIX$peer"), state.read("bindings:$peer"),
                state.read(SyncHistory.prefix(peer)))
    }
}
