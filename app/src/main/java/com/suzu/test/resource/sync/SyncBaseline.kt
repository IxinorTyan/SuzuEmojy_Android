package com.suzu.test.resource.sync

import com.suzu.test.db.dao.LanSyncStateDao
import com.suzu.test.db.entity.LanSyncStateEntity
import com.suzu.test.resource.PackageIcons
import org.json.JSONObject

/** Windows owns the merge history. Android commits the peer's revision and local ID mapping together. */
internal data class SyncBaseline private constructor(
    val device: String, val peer: String, val revision: String?, private val bindings: String?
) {
    private val ids = bindings?.let(::JSONObject)

    fun categoryId(local: Long): String =
        ids?.optString(local.toString())?.takeIf(String::isNotBlank)
            ?: PackageIcons.sha256("$device:$local".toByteArray()).take(32)

    suspend fun commit(state: LanSyncStateDao, next: String, categories: Map<String, Long>) {
        val mapping = JSONObject()
        categories.forEach { (id, local) -> mapping.put(local.toString(), id) }
        val encoded = mapping.toString()
        if (encoded != bindings) state.write(LanSyncStateEntity("bindings:$peer", encoded))
        if (next != revision) state.write(LanSyncStateEntity("$REVISION_PREFIX$peer", next))
    }

    companion object {
        const val REVISION_PREFIX = "revision:"

        suspend fun read(state: LanSyncStateDao, device: String, peer: String) =
            SyncBaseline(device, peer, state.read("$REVISION_PREFIX$peer"), state.read("bindings:$peer"))
    }
}
