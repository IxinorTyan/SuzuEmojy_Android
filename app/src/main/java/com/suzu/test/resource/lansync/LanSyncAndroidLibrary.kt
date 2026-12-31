package com.suzu.test.resource.lansync

import android.content.Context
import androidx.room.withTransaction
import com.suzu.test.db.CategoryIconResolver
import com.suzu.test.db.CategoryIconResult
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.db.entity.LanSyncStateEntity
import com.suzu.test.db.entity.ResourceCategoryEntity
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.PackageIcons
import com.suzu.test.resource.WireOriginals
import com.suzu.test.resource.sync.SyncCategory
import com.suzu.test.resource.sync.SyncIcon
import com.suzu.test.resource.sync.SyncLibrary
import com.suzu.test.resource.sync.SyncPlan
import com.suzu.test.resource.sync.SyncResource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** The wire coordinator only sees portable metadata. Room IDs and filenames stay here. */
internal class LanSyncAndroidLibrary(private val context: Context, private val db: SuzuDatabase) {
    private val state = db.lanSyncStateDao()
    private val resources = db.resourceDao()
    private val categories = db.categoryDao()
    private val relations = db.resourceCategoryDao()
    val files = LanSyncFiles(context, db)
    private val whitespace = Regex("[\\u0009-\\u000D\\u0085\\p{Z}]+")

    internal class Capture(
        val rows: Rows, val library: SyncLibrary, val icons: Map<String, File>, val skipped: Set<String>
    ) {
        val revision get() = rows.revision
        val categories get() = rows.categories
    }

    suspend fun device(): String = db.withTransaction {
        state.read("device") ?: newId().also { put("device", it) }
    }

    internal class Rows(
        val revision: String?, val categories: Map<String, CategoryEntity>,
        val resources: Map<String, ResourceEntity>,
        val links: List<ResourceCategoryEntity>, val originals: Map<Long, String>
    ) {
        // Order is determined by sortOrder and id. Only local usage may change during verification.
        fun matches(before: Rows): Boolean =
            revision == before.revision && categories == before.categories && links == before.links &&
                originals == before.originals && resources.size == before.resources.size &&
                resources.all { (key, row) ->
                    val old = before.resources[key] ?: return@all false
                    row == old || row == old.copy(useCount = row.useCount, lastUsedAt = row.lastUsedAt)
                }
    }

    // Do not hold Room's writer during the initial full-library checksum pass.
    suspend fun capture(device: String, peer: String): Capture =
        snapshot(db.withTransaction { readRows(device, peer) })

    private suspend fun readRows(device: String, peer: String): Rows {
        val revision = state.read("revision:$peer")
        val bindings = state.read("bindings:$peer")?.let(::JSONObject)
        val categoryRows = linkedMapOf<String, CategoryEntity>()
        for (category in categories.getAllCategories()) {
            val id = bindings?.optString(category.id.toString())?.takeIf(String::isNotBlank)
                ?: PackageIcons.sha256("$device:${category.id}".toByteArray()).take(32)
            categoryRows[id] = category
        }
        return Rows(revision, categoryRows, resources.getAllResourcesOrderedList().associateBy { it.syncKey },
            relations.getAllRelationsForSync(), WireOriginals.read(db))
    }

    private suspend fun portableCategories(rows: Rows, iconFiles: MutableMap<String, File>? = null): List<SyncCategory> {
        val byId by lazy { rows.resources.values.associateBy { it.id } }
        return rows.categories.map { (id, category) ->
            val icon = when (val parsed = CategoryIconResolver.resolve(category.iconPath)) {
                CategoryIconResult.Default -> null
                is CategoryIconResult.Text -> SyncIcon("text", parsed.content)
                else -> {
                    val source = PackageIcons.sourceFile(context, parsed) { byId[it]?.filename }
                        ?: throw IOException("分组图标无法读取：${category.name}")
                    val path = "icons/${files.iconDigest(source)}.${source.extension.lowercase()}"
                    iconFiles?.put(path, source)
                    SyncIcon("image", path)
                }
            }
            SyncCategory(id, category.name, icon)
        }
    }

    private suspend fun snapshot(rows: Rows): Capture {
        val iconFiles = mutableMapOf<String, File>()
        val portableCategories = portableCategories(rows, iconFiles)
        val ids = rows.categories.entries.associate { it.value.id to it.key }
        val byResource = rows.links.groupBy { it.resourceId }
        val skipped = files.skipped(rows.resources.values, rows.originals)
        val portableResources = rows.resources.values.mapNotNull { resource ->
            if (resource.syncKey in skipped) return@mapNotNull null
            val tags = whitespace.split(resource.keywords).filter(String::isNotEmpty).distinct().sorted()
            SyncResource(resource.syncKey, tags, byResource[resource.id].orEmpty().map { ids.getValue(it.categoryId) }.sorted())
        }
        return Capture(rows, SyncLibrary(portableCategories, portableResources).validate(), iconFiles, skipped)
    }

    suspend fun apply(device: String, peer: String, before: Capture, plan: SyncPlan, prepared: LanSyncFiles.Prepared) = withContext(NonCancellable) {
        // Hash the captured files without blocking the writer. Re-read all backing rows
        // under the write lock before using the plan, including retained wire originals.
        if (portableCategories(before.rows) != before.library.categories ||
            files.skipped(before.rows.resources.values, before.rows.originals) != before.skipped) conflict()
        val removed = db.withTransaction {
            val current = readRows(device, peer)
            if (!current.matches(before.rows)) conflict()
            val ids = applyCategories(current, plan, prepared.icons)
            val deleting = applyResources(current, plan, prepared.resources, ids)
            val localBindings = JSONObject()
            ids.forEach { (id, localId) -> localBindings.put(localId.toString(), id) }
            put("bindings:$peer", localBindings.toString())
            put("revision:$peer", plan.revision)
            deleting
        }
        prepared.committedPlan = plan
        files.retire(removed, plan.revision)
    }

    private fun conflict(): Nothing = throw IOException("同步期间手机图库已修改，请重试。")

    private suspend fun applyCategories(
        current: Rows, plan: SyncPlan, icons: Map<String, String>
    ): Map<String, Long> {
        val target = plan.target
        val bindings = plan.bindings
        val targetsByLocal = target.categories.mapNotNull { c -> bindings[c.id]?.let { it to c } }.toMap()
        for ((id, row) in current.categories) {
            val next = targetsByLocal[id]
            if (next == null) categories.deleteCategoryById(row.id)
            else if (next.name != row.name)
                categories.rename(row.id, "__suzu_sync_${newId()}")
        }
        return target.categories.mapIndexed { index, category ->
            val previous = bindings[category.id]?.let(current.categories::getValue)
            val icon = when (val i = category.icon) {
                null -> null
                else -> if (i.type == "text") "text:${i.value}" else icons.getValue(i.value)
            }
            val row = (previous ?: CategoryEntity(name = category.name)).copy(name = category.name, sortOrder = index, iconPath = icon)
            val localId = if (previous == null) categories.insertCategory(row)
                else row.id.also { if (row != previous) categories.updateCategory(row) }
            category.id to localId
        }.toMap()
    }

    private suspend fun applyResources(
        current: Rows, plan: SyncPlan, additions: Map<String, ResourceEntity>, ids: Map<String, Long>
    ): List<ResourceEntity> {
        val changes = plan.resourceChanges(current.resources.keys)
        val deleting = changes.removed.map(current.resources::getValue)
        deleting.forEach { resources.deleteById(it.id) }

        val currentLinks = current.links.groupBy { it.resourceId }
        val nextSort = current.links.groupBy { it.categoryId }.mapValues { (_, rows) -> rows.maxOf { it.sortOrder } }.toMutableMap()
        for ((index, key) in changes.order.withIndex()) {
            val item = changes.updates[key]
            if (item == null) {
                val old = current.resources.getValue(key)
                if (old.sortOrder != index) resources.updateSortOrder(old.id, index)
                continue
            }
            val old = current.resources[item.key]
            val row = (old ?: additions.getValue(item.key)).copy(sortOrder = index, keywords = item.keywords.joinToString(" "))
            val id = if (old == null) resources.insert(row) else old.id.also { if (row != old) resources.update(row) }
            val wanted = item.categories.map(ids::getValue).toSet()
            val existing = currentLinks[id].orEmpty().map { it.categoryId }.toSet()
            for (category in existing - wanted) relations.removeResourceFromCategory(id, category)
            for (category in wanted - existing) {
                val sort = (nextSort[category] ?: -1) + 1
                nextSort[category] = sort
                relations.addResourceToCategory(ResourceCategoryEntity(id, category, sortOrder = sort))
            }
        }
        return deleting
    }

    private suspend fun put(key: String, value: String) = state.write(LanSyncStateEntity(key, value))

    private fun newId() = UUID.randomUUID().toString().replace("-", "")
}
