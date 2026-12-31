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

    internal data class Capture(
        val revision: String?, val library: SyncLibrary, val categories: Map<String, CategoryEntity>,
        val resources: Map<String, ResourceEntity>, val relations: List<ResourceCategoryEntity>, val icons: Map<String, File>,
        val skipped: Set<String>
    )

    suspend fun device(): String = db.withTransaction {
        state.read("device") ?: newId().also { put("device", it) }
    }

    private data class Rows(
        val revision: String?, val categories: Map<String, CategoryEntity>,
        val iconSources: Map<String, File>, val resources: Map<String, ResourceEntity>,
        val links: List<ResourceCategoryEntity>, val originals: Map<Long, JSONObject>
    )

    // Do not hold Room's writer during the initial full-library checksum pass.
    suspend fun capture(device: String, peer: String): Capture =
        snapshot(db.withTransaction { readRows(device, peer) })

    private suspend fun readRows(device: String, peer: String): Rows {
        val revision = state.read("revision:$peer")
        val bindings = state.read("bindings:$peer")?.let(::JSONObject)
        val categoryRows = linkedMapOf<String, CategoryEntity>()
        val sources = mutableMapOf<String, File>()
        for (category in categories.getAllCategories()) {
            val id = bindings?.optString(category.id.toString())?.takeIf(String::isNotBlank)
                ?: PackageIcons.sha256("$device:${category.id}".toByteArray()).take(32)
            categoryRows[id] = category
            PackageIcons.sourceFile(context, db, category.iconPath)?.let { sources[id] = it }
        }
        return Rows(revision, categoryRows, sources, resources.getAllResourcesOrderedList().associateBy { it.syncKey },
            relations.getAllRelationsForSync(), WireOriginals.read(db))
    }

    private suspend fun snapshot(rows: Rows): Capture {
        val (revision, categoryRows, sources, resourceRows, links, originals) = rows
        val iconFiles = mutableMapOf<String, File>()
        val portableCategories = categoryRows.map { (id, category) ->
            val icon = when (val parsed = CategoryIconResolver.resolve(category.iconPath)) {
                CategoryIconResult.Default -> null
                is CategoryIconResult.Text -> SyncIcon("text", parsed.content)
                else -> {
                    val source = sources[id]
                        ?: throw IOException("分组图标无法读取：${category.name}")
                    val path = "icons/${files.iconDigest(source)}.${source.extension.lowercase()}"
                    iconFiles[path] = source
                    SyncIcon("image", path)
                }
            }
            SyncCategory(id, category.name, icon)
        }
        val ids = categoryRows.entries.associate { it.value.id to it.key }
        val byResource = links.groupBy { it.resourceId }
        val checked = files.verify(resourceRows.values.toList(), originals)
        val skipped = linkedSetOf<String>()
        val portableResources = resourceRows.values.mapIndexedNotNull { i, resource ->
            if (!checked[i]) { skipped.add(resource.syncKey); return@mapIndexedNotNull null }
            val tags = whitespace.split(resource.keywords).filter(String::isNotEmpty).distinct().sorted()
            SyncResource(resource.syncKey, tags, byResource[resource.id].orEmpty().map { ids.getValue(it.categoryId) }.sorted())
        }
        return Capture(revision, SyncLibrary(portableCategories, portableResources).validate(), categoryRows, resourceRows, links, iconFiles, skipped)
    }

    suspend fun apply(device: String, peer: String, before: Capture, plan: SyncPlan, prepared: LanSyncFiles.Prepared) = withContext(NonCancellable) {
        val removed = db.withTransaction {
            val current = snapshot(readRows(device, peer))
            // Usage changes are local; do not undo them or treat them as a reconciliation conflict.
            if (current.revision != before.revision || current.library != before.library || current.skipped != before.skipped ||
                current.resources.mapValues { it.value.filename } != before.resources.mapValues { it.value.filename } ||
                current.categories.mapValues { it.value.id } != before.categories.mapValues { it.value.id } ||
                current.relations != before.relations)
                throw IOException("同步期间手机图库已修改，请重试。")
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

    private suspend fun applyCategories(
        current: Capture, plan: SyncPlan, icons: Map<String, String>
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
        current: Capture, plan: SyncPlan, additions: Map<String, ResourceEntity>, ids: Map<String, Long>
    ): List<ResourceEntity> {
        val changes = plan.resourceChanges(current.resources.keys)
        val deleting = changes.removed.map(current.resources::getValue)
        deleting.forEach { resources.deleteById(it.id) }

        val currentLinks = current.relations.groupBy { it.resourceId }
        val nextSort = current.relations.groupBy { it.categoryId }.mapValues { (_, rows) -> rows.maxOf { it.sortOrder } }.toMutableMap()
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
