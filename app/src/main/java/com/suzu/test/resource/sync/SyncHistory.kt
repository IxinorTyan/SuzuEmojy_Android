package com.suzu.test.resource.sync

import android.util.Base64
import com.suzu.test.db.dao.LanSyncStateDao
import com.suzu.test.db.entity.LanSyncStateEntity
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** The current and previous common manifests, scoped to one peer. No resource bytes or Room IDs. */
internal data class SyncHistory(val peer: String, val revision: String?, private val index: String?) {
    private val key = prefix(peer)
    private val known = revision != null && index?.substringBefore(':') == revision
    private val previous = if (known) index!!.substringAfter(':').ifEmpty { null } else null

    class Checkpoint(
        val history: SyncHistory, val revision: String?, val library: SyncLibrary?, val held: Set<String>
    )

    /** Null denotes first contact, including a first commit the other side never acknowledged. */
    suspend fun match(state: LanSyncStateDao, requested: String?): Checkpoint {
        if (requested == null && (revision == null || (known && previous == null)))
            return Checkpoint(this, null, null, emptySet())
        if (!known || requested == null || (requested != revision && requested != previous)) mismatch()
        val chunks = state.readGroup("$key:$requested:*").sortedBy { it.key.substringAfterLast(':').toInt() }
        if (chunks.isEmpty()) mismatch()
        val bytes = Base64.decode(chunks.joinToString("") { it.value }, Base64.NO_WRAP)
        return DataInputStream(GZIPInputStream(bytes.inputStream()).buffered()).use { input ->
            val held = input.strings().toSet()
            val categories = List(input.readInt()) {
                SyncCategory(input.readUTF(), input.readUTF(),
                    if (input.readBoolean()) SyncIcon(input.readUTF(), input.readUTF()) else null)
            }
            val resources = List(input.readInt()) {
                SyncResource(input.readUTF(), input.strings(), input.strings())
            }
            if (input.read() != -1) mismatch() // Read through the gzip trailer before using the checkpoint.
            Checkpoint(this, requested, SyncLibrary(categories, resources).validateHistory(held), held)
        }
    }

    /** Encode before taking Room's writer. Normal complete rounds don't need to load the old library. */
    suspend fun prepare(state: LanSyncStateDao, plan: SyncPlan, common: Checkpoint?): Update {
        // A repaired file can now receive an edit from the current cloud revision.
        val retryHeld = plan.revision == revision && common?.revision == revision &&
            (common.held.isNotEmpty() || plan.held.isNotEmpty())
        if (!syncId.matches(peer) || !syncId.matches(plan.revision) ||
            (plan.revision == revision && !retryHeld) || plan.revision == previous) mismatch()
        if (common != null && common.history != this) mismatch()
        val parent = if (retryHeld) previous else if (common == null) revision else common.revision
        // A legacy install has a revision but cannot reconstruct its skipped rows from local edits.
        if (plan.held.isNotEmpty() && revision != null && !known) return Update(null, emptyList())
        val prior = if (plan.held.isEmpty()) null else (common ?: match(state, parent)).library
        val library = plan.nextBaseline(prior)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(GZIPOutputStream(bytes).buffered()).use { out ->
            out.strings(plan.held)
            out.writeInt(library.categories.size)
            for (category in library.categories) {
                out.writeUTF(category.id)
                out.writeUTF(category.name)
                out.writeBoolean(category.icon != null)
                category.icon?.let { out.writeUTF(it.type); out.writeUTF(it.value) }
            }
            out.writeInt(library.resources.size)
            for (resource in library.resources) {
                out.writeUTF(resource.key)
                out.strings(resource.keywords)
                out.strings(resource.categories)
            }
        }
        val encoded = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        // Bound individual TEXT values below CursorWindow's row limit.
        val parts = encoded.chunked(128 * 1024).mapIndexed { i, part ->
            LanSyncStateEntity("$key:${plan.revision}:$i", part)
        }
        return Update(parent, parts)
    }

    inner class Update(private val parent: String?, private val parts: List<LanSyncStateEntity>) {
        suspend fun commit(state: LanSyncStateDao, next: String) {
            state.removeHistoryExcept("$key:*", "$key:$parent:*")
            if (parts.isEmpty()) state.remove(key)
            else {
                for (part in parts) state.write(part)
                state.write(LanSyncStateEntity(key, "$next:${parent.orEmpty()}"))
            }
        }
    }

    companion object {
        fun prefix(peer: String) = "android.history.v1:$peer"
        private fun mismatch(): Nothing = throw IOException("两端的同步记录不一致，已停止以避免覆盖或误删。")
        private fun DataInputStream.strings() = List(readInt()) { readUTF() }
        private fun DataOutputStream.strings(values: Collection<String>) {
            writeInt(values.size)
            for (value in values) writeUTF(value)
        }
    }
}
