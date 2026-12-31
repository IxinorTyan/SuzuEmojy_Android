package com.suzu.test

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.FileObserver
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.dao.CategoryDao.NameResult
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.db.entity.ResourceCategoryEntity
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.resource.LibraryTabs
import com.suzu.test.resource.exportpkg.PackageExportProgress
import com.suzu.test.resource.exportpkg.PackageExportStage
import com.suzu.test.resource.exportpkg.ResourcePackageExportService
import com.suzu.test.resource.importpkg.ResourcePackageImportService
import com.suzu.test.resource.sync.AndroidSyncLibrary
import com.suzu.test.resource.sync.SyncAssets
import com.suzu.test.resource.sync.SyncPlan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import org.json.JSONObject

@RunWith(AndroidJUnit4::class)
class PackageOrderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun incrementalZipUsesCapturedMembershipsAndIconsWithoutQueries() = runBlocking {
        val queries = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val db = Room.inMemoryDatabaseBuilder(context, SuzuDatabase::class.java)
            .setQueryCallback({ sql, _ ->
                // Room checks invalidations asynchronously after the preceding edits.
                if (sql.startsWith("SELECT", true) && "room_table_modification_log" !in sql) queries.add(sql)
            }, { it.run() })
            .build()
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath()).toFile()
        val local = object : ContextWrapper(context) { override fun getFilesDir() = root }
        try {
            val importer = ResourceImportService(local, db)
            val red = importer.import(png(Color.RED))
            val blue = importer.import(png(Color.BLUE))
            val groups = db.categoryDao()
            groups.append("red", "res:${red.resourceId}")
            val second = groups.append("blue", "res:${blue.resourceId}")
            db.resourceCategoryDao().addResourcesToCategoryBatch(listOf(red.resourceId), second)
            val library = AndroidSyncLibrary(local, db)
            val before = library.capture(library.device(), "2".repeat(32))
            val icon = before.library.categories.last().icon!!.value
            db.resourceCategoryDao().removeResourceFromCategory(red.resourceId, second)
            groups.rename(second, "renamed")
            queries.clear()
            val file = File(root, "delta.zip")
            library.files.export(before, file, SyncAssets(setOf(red.syncKey), setOf(icon)), true)
            assertEquals(emptyList<String>(), queries.toList())
            ZipFile(file).use { zip ->
                val catalog = zip.getInputStream(zip.getEntry("catalog.json")).bufferedReader().use { JSONObject(it.readText()) }
                val images = catalog.getJSONArray("resources")
                assertEquals(1, images.length())
                assertEquals(red.syncKey, images.getJSONObject(0).getString("sync_key"))
                assertEquals("[2]", images.getJSONObject(0).getJSONArray("category_refs").toString())
                val categories = catalog.getJSONArray("categories")
                assertEquals(true, categories.getJSONObject(0).isNull("icon"))
                assertEquals("blue", categories.getJSONObject(1).getString("name"))
                assertEquals(icon, categories.getJSONObject(1).getJSONObject("icon").getString("asset_path"))
            }
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test fun staleCaptureCannotOverwritePeerRevisionOrBindings() = runBlocking {
        val db = newLibrary()
        try {
            val library = AndroidSyncLibrary(context, db)
            val device = library.device()
            val peer = "2".repeat(32)
            val other = "3".repeat(32)
            db.categoryDao().insertCategory(CategoryEntity(name = "group", sortOrder = 0))
            val first = library.capture(device, peer)
            val second = library.capture(device, other)
            suspend fun commit(before: AndroidSyncLibrary.Capture, revision: String) {
                val plan = SyncPlan.create(before.library, emptySet(), revision, before.library,
                    before.categories.keys.associateWith { it }, emptySet(), SyncAssets(emptySet(), emptySet()))
                library.files.withPrepared(before.icons, plan, null, true) { library.apply(before, plan, it) }
            }
            commit(first, "4".repeat(32))
            commit(second, "5".repeat(32))
            val stale = runCatching { commit(first, "6".repeat(32)) }.exceptionOrNull()
            assertEquals(IOException::class.java, stale?.javaClass)
            val latest = library.capture(device, peer)
            assertEquals("4".repeat(32), latest.revision)
            assertEquals("5".repeat(32), library.capture(device, other).revision)
            db.lanSyncStateDao().remove("bindings:$peer")
            val changed = runCatching { commit(latest, "7".repeat(32)) }.exceptionOrNull()
            assertEquals(IOException::class.java, changed?.javaClass)
            assertEquals("4".repeat(32), library.capture(device, peer).revision)
        } finally {
            db.close()
        }
    }

    private suspend fun observeReads(
        dir: File, onFirstOpen: () -> Unit = {}, block: suspend () -> Unit
    ): List<String> {
        val done = File(dir, "done")
        done.createNewFile()
        val flushed = CountDownLatch(1)
        val opened = mutableListOf<String>()
        val observer = object : FileObserver(dir.path, OPEN or CLOSE_NOWRITE) {
            override fun onEvent(event: Int, path: String?) {
                if (event != OPEN || path == null) return
                if (path == done.name) flushed.countDown() else {
                    opened.add(path)
                    if (opened.size == 1) onFirstOpen()
                }
            }
        }
        observer.startWatching()
        try {
            block()
            done.readBytes() // Drain queued events through a known final open.
            check(flushed.await(5, TimeUnit.SECONDS))
            return opened
        } finally {
            observer.stopWatching()
        }
    }

    @Test fun cancellingStreamingExportStopsOpeningRemainingFiles() = runBlocking {
        val db = newLibrary()
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath()).toFile()
        val local = object : ContextWrapper(context) { override fun getFilesDir() = root }
        val dir = File(root, "resources")
        try {
            val importer = ResourceImportService(local, db)
            val images = (1..16).map { importer.import(png(Color.rgb(it * 12, 0, 0))) }
            val library = AndroidSyncLibrary(local, db)
            val before = library.capture(library.device(), "3".repeat(32))
            val send = SyncAssets(images.map { it.syncKey }.toSet(), emptySet())
            // Sparse files keep the first workers busy until the observer sees an open.
            for (image in images) java.io.RandomAccessFile(File(dir, image.filename), "rw").use {
                it.setLength(8L shl 20)
            }
            val upload = async(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                library.files.export(before, File(root, "delta.zip"), send, true)
            }
            val opened = observeReads(dir, { upload.cancel() }) { upload.start(); upload.join() }
            assertEquals(true, upload.isCancelled)
            assertEquals(true, opened.size in 1 until images.size)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test fun unchangedFilesAreReadOncePerRound() = runBlocking {
        val db = newLibrary()
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath()).toFile()
        val local = object : ContextWrapper(context) { override fun getFilesDir() = root }
        try {
            val importer = ResourceImportService(local, db)
            val names = (1..16).map { importer.import(png(Color.rgb(it * 12, 0, 0))).filename }
            val library = AndroidSyncLibrary(local, db)
            val device = library.device()
            val peer = "3".repeat(32)
            kotlinx.coroutines.delay(2100) // Use settled files, outside the filesystem timestamp tick.
            val opened = observeReads(File(root, "resources")) {
                val before = library.capture(device, peer)
                assertEquals(names.size, before.library.resources.size)
                val plan = SyncPlan.create(before.library, emptySet(), "1".repeat(32), before.library,
                    emptyMap(), emptySet(), SyncAssets(emptySet(), emptySet()))
                library.files.withPrepared(before.icons, plan, null, true) {
                    library.apply(before, plan, it)
                }
            }
            assertEquals(names.size, opened.size)
            assertEquals(names.toSet(), opened.toSet())
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test fun fileConflictCanBeDetectedWhileAnotherTransactionOwnsTheWriter() = runBlocking {
        val db = newLibrary()
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath()).toFile()
        val local = object : ContextWrapper(context) { override fun getFilesDir() = root }
        try {
            val image = ResourceImportService(local, db).import(png(Color.RED))
            val library = AndroidSyncLibrary(local, db)
            val device = library.device()
            val peer = "3".repeat(32)
            kotlinx.coroutines.delay(2100)
            val before = library.capture(device, peer)
            val plan = SyncPlan.create(before.library, emptySet(), "1".repeat(32), before.library,
                emptyMap(), emptySet(), SyncAssets(emptySet(), emptySet()))
            val file = File(root, "resources/${image.filename}")
            val bytes = file.readBytes()
            val modified = file.lastModified()
            file.writeBytes(bytes.reversedArray())
            check(file.setLastModified(modified))
            val locked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val writer = async(Dispatchers.IO) {
                db.withTransaction {
                    locked.complete(Unit)
                    release.await()
                }
            }
            locked.await()
            val attempt = async(Dispatchers.IO) {
                runCatching {
                    library.files.withPrepared(before.icons, plan, null, true) {
                        library.apply(before, plan, it)
                    }
                }.exceptionOrNull()
            }
            val error = try { withTimeout(5000) { attempt.await() } }
                finally { release.complete(Unit); writer.await() }
            assertEquals(IOException::class.java, error?.javaClass)
            assertEquals(null, db.lanSyncStateDao().read("revision:$peer"))
            file.writeBytes(bytes)
            db.recentDao().recordUsageAndTrim(image.resourceId, 123L, 1)
            library.files.withPrepared(before.icons, plan, null, true) {
                library.apply(before, plan, it)
            }
            assertEquals(plan.revision, db.lanSyncStateDao().read("revision:$peer"))
            assertEquals(1, db.resourceDao().getById(image.resourceId)!!.useCount)
            assertEquals(123L, db.resourceDao().getById(image.resourceId)!!.lastUsedAt)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test fun limitedTabReadsKeepGalleryOrderAndLatestUseOnTies() = runBlocking {
        val db = newLibrary()
        try {
            val ids = db.withTransaction {
                (1..205).map { n ->
                    db.resourceDao().insert(ResourceEntity(filename = "$n.png", format = "PNG", isAnimated = false,
                        syncKey = "p:$n", pixelMd5 = null, fileMd5 = "$n", width = 1, height = 1, byteSize = 1))
                }
            }
            val category = db.categoryDao().append("test")
            db.resourceCategoryDao().addResourcesToCategoryBatch(ids, category)
            assertEquals(ids.reversed().take(200), LibraryTabs.load(context, db, "ALL", 200).map { it.id })
            assertEquals(ids.reversed().take(24), LibraryTabs.load(context, db, "cat:$category", 24).map { it.id })
            assertEquals(ids.reversed(), LibraryTabs.load(context, db, category.toString()).map { it.id })
            for (id in ids.take(3) + ids.first()) db.recentDao().recordUsageAndTrim(id, 100, 2)
            assertEquals(listOf(ids[0], ids[2]), db.resourceDao().getRecentResources(10).map { it.id })
            assertEquals(ids.first(), LibraryTabs.load(context, db, "RECENT", 1).single().id)
            assertEquals(2, db.resourceDao().getById(ids.first())!!.useCount)
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_history BEFORE INSERT ON recent_history BEGIN SELECT RAISE(ABORT, 'fail'); END")
            val failure = runCatching { db.recentDao().recordUsageAndTrim(ids[1], 200, 2) }
            assertEquals(true, failure.isFailure)
            assertEquals(1, db.resourceDao().getById(ids[1])!!.useCount)
            assertEquals(100L, db.resourceDao().getById(ids[1])!!.lastUsedAt)
        } finally {
            db.close()
        }
    }

    @Test fun committedSyncKeepsOnlyAcceptedFiles() = runBlocking {
        val source = newLibrary()
        val target = newLibrary()
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath()).toFile()
        val local = object : ContextWrapper(context) {
            override fun getFilesDir() = root
        }
        try {
            val importer = ResourceImportService(local, source)
            val accepted = importer.import(png(Color.GREEN)).syncKey
            val rejected = importer.import(png(Color.RED)).syncKey
            val remote = AndroidSyncLibrary(local, source)
            val library = AndroidSyncLibrary(local, target)
            val device = library.device()
            val peer = remote.device()
            val before = library.capture(device, peer)
            val outgoing = remote.capture(peer, device)
            val plan = SyncPlan.create(before.library, emptySet(), "1".repeat(32),
                outgoing.library, emptyMap(), emptySet(), SyncAssets(emptySet(), emptySet()))
            val zip = File(root, "sync.zip")
            remote.files.export(outgoing, zip, plan.receive, true)
            library.files.withPrepared(before.icons, plan, zip, true) { staged ->
                assertEquals(setOf(accepted, rejected), staged.resources.keys)
                library.apply(before, plan.afterValidation(setOf(rejected), staged.rejected), staged)
            }
            val row = target.resourceDao().getAllResourcesOrderedList().single()
            assertEquals(accepted, row.syncKey)
            assertEquals(listOf(row.filename), File(root, "resources").list()!!.filter { it.startsWith("sync-") })
        } finally {
            source.close()
            target.close()
            root.deleteRecursively()
        }
    }

    @Test fun abortedSyncPreservesIconAdoptedByConcurrentEdit() = runBlocking {
        val db = newLibrary()
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath()).toFile()
        val local = object : ContextWrapper(context) {
            override fun getFilesDir() = root
        }
        try {
            val id = ResourceImportService(local, db).import(png(Color.RED)).resourceId
            val groups = db.categoryDao()
            groups.append("first", "res:$id")
            val library = AndroidSyncLibrary(local, db)
            val device = library.device()
            val peer = "2".repeat(32)
            val before = library.capture(device, peer)
            val plan = SyncPlan.create(before.library, emptySet(), "1".repeat(32), before.library,
                before.categories.keys.associateWith { it }, emptySet(), SyncAssets(emptySet(), emptySet()))
            val failure = runCatching {
                library.files.withPrepared(before.icons, plan, null, true) { staged ->
                    groups.append("second", staged.icons.values.single())
                    library.apply(before, plan, staged)
                }
            }.exceptionOrNull()
            assertEquals(IOException::class.java, failure?.javaClass)
            assertEquals(null, db.lanSyncStateDao().read("revision:$peer"))
            val path = groups.getCategoryByName("second")!!.iconPath!!
            assertEquals(true, File(root, path.removePrefix("file:")).isFile)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test fun editingGroupsPreservesOrderAndDoesNotReuseAnExistingName() = runBlocking {
        val db = newLibrary()
        try {
            val groups = db.categoryDao()
            val first = groups.append("first", "text:⭐")
            assertEquals(NameResult.SAVED, groups.saveName(null, "second"))
            assertEquals(NameResult.DUPLICATE, groups.saveName(first, "second"))
            assertEquals(NameResult.DUPLICATE, groups.saveName(null, "first"))
            assertEquals(NameResult.SAVED, groups.saveName(first, "updated"))
            groups.setIcon(first, null)
            assertEquals(listOf("updated", "second"), groups.getAllCategories().map { it.name })
            assertEquals(null, groups.getCategoryById(first)?.iconPath)
            groups.deleteCategoryById(first)
            assertEquals(NameResult.MISSING, groups.saveName(first, "deleted"))
        } finally {
            db.close()
        }
    }

    @Test fun bulkKeywordsCountChangedRowsOnceAcrossSqliteBatches() = runBlocking {
        val db = newLibrary()
        try {
            val dao = db.resourceDao()
            val ids = db.withTransaction {
                (1..1001).map { n ->
                    dao.insert(ResourceEntity(filename = "$n.png", format = "PNG", isAnimated = false,
                        syncKey = "p:$n", pixelMd5 = null, fileMd5 = "$n", width = 1, height = 1, byteSize = 1))
                }
            }
            dao.replaceKeywords(ids.first(), "  Cat   猫 猫 ")
            assertEquals(1000, dao.batchAppendKeywords(ids + ids.first(), "猫"))
            assertEquals("Cat 猫", dao.getById(ids.first())!!.keywords)
            assertEquals("猫", dao.getById(ids.last())!!.keywords)
            assertEquals(1, dao.batchRemoveKeywords(ids, "cat"))
            assertEquals("猫", dao.getById(ids.first())!!.keywords)
        } finally {
            db.close()
        }
    }

    @Test fun pickerAndBatchKeepGalleryOrderAndDoNotRewriteExistingLinks() = runBlocking<Unit> {
        val db = newLibrary()
        try {
            val importer = ResourceImportService(context, db)
            val rows = listOf(Color.RED, Color.BLUE, Color.GREEN).map { importer.import(png(it)) }
            val ids = rows.map { it.resourceId }
            db.resourceDao().reorderAll(ids)
            val group = db.categoryDao().insertCategory(CategoryEntity(name = "A"))
            val displayed = db.categoryDao().getAllCategories()
            val other = db.categoryDao().insertCategory(CategoryEntity(name = "B"))
            val links = db.resourceCategoryDao()
            links.addResourceToCategory(ResourceCategoryEntity(ids.first(), group, 10))
            links.addResourceToCategory(ResourceCategoryEntity(ids.last(), group, 20))
            val middle = ids[1]
            links.addResourcesToCategoryBatch(listOf(middle), other)
            val library = AndroidSyncLibrary(context, db)
            val device = library.device()
            val peer = "1".repeat(32)
            val before = library.capture(device, peer).library
            links.saveAssignments(middle, displayed, setOf(group))
            val picker = library.capture(device, peer).library
            assertEquals(rows.map { it.syncKey }, members(db, group))
            assertEquals(rows.map { it.syncKey }, picker.resources.map { it.key })
            assertEquals(2, picker.resources[1].categories.size)
            assertEquals(false, SyncAssets.needed(before, picker).any)
            val saved = links.getAllRelationsForSync()
            assertEquals(0, links.addResourcesToCategoryBatch(ids, group))
            assertEquals(saved, links.getAllRelationsForSync())
            links.saveAssignments(middle, displayed, emptySet())
            assertEquals(before, library.capture(device, peer).library)
            assertEquals(1, links.addResourcesToCategoryBatch(ids, group))
            assertEquals(picker, library.capture(device, peer).library)
        } finally {
            db.resourceDao().getAllResourcesOrderedList().forEach { File(context.filesDir, "resources/${it.filename}").delete() }
            db.close()
        }
    }

    @Test fun restoresSidebarAndSharedGalleryOrderFromAllAndSingleFolderPacks() = runBlocking<Unit> {
        val source = newLibrary()
        val restored = newLibrary()
        val single = newLibrary()
        val allZip = File.createTempFile("package-order-all-", ".zip", context.cacheDir)
        val singleZip = File.createTempFile("package-order-one-", ".zip", context.cacheDir)
        try {
            val sourceImport = ResourceImportService(context, source)
            val red = sourceImport.import(png(Color.RED))
            val green = sourceImport.import(png(Color.GREEN))
            val blue = sourceImport.import(png(Color.BLUE))
            val galleryOrder = listOf(blue, red, green)
            val zLegacyOrder = listOf(green, red)
            val aLegacyOrder = listOf(red, blue, green)
            val expectedZ = listOf(red, green).map { it.syncKey }
            source.resourceDao().reorderAll(galleryOrder.map { it.resourceId })
            val a = source.categoryDao().insertCategory(CategoryEntity(name = "A 分类", sortOrder = 2))
            val z = source.categoryDao().insertCategory(CategoryEntity(name = "Z 分类", sortOrder = 1))
            source.categoryDao().insertCategory(CategoryEntity(name = "空分类", sortOrder = 0))
            zLegacyOrder.forEachIndexed { i, item -> source.resourceCategoryDao().addResourceToCategory(ResourceCategoryEntity(item.resourceId, z, i)) }
            aLegacyOrder.forEachIndexed { i, item -> source.resourceCategoryDao().addResourceToCategory(ResourceCategoryEntity(item.resourceId, a, i)) }
            assertEquals(expectedZ, members(source, z))
            assertEquals(expectedZ, source.resourceDao().getFilteredResourcesFlow(0, 0, 0, z).first().map { it.syncKey })
            assertEquals(expectedZ, source.resourceCategoryDao().getResourcesForCategory(z).first().map { it.syncKey })

            // Old libraries can have several rows with the same sort value. The
            // previous All gallery displayed later IDs first in that case.
            source.resourceDao().updateSortOrder(blue.resourceId, 0)
            source.resourceDao().updateSortOrder(red.resourceId, 0)
            assertEquals(galleryOrder.map { it.resourceId }, source.resourceDao().getOrderedResourceIds())

            val progress = mutableListOf<PackageExportProgress>()
            ResourcePackageExportService(context, source).apply {
                exportToZip(Uri.fromFile(allZip), "all")
                exportToZip(Uri.fromFile(singleZip), "one", listOf(z)) { progress.add(it) }
            }
            val filenames = source.resourceCategoryDao().getResourcesForCategoryList(z).map { it.filename }
            assertEquals(
                listOf(
                    PackageExportProgress(PackageExportStage.PACKING, 0, 2, filenames[0]),
                    PackageExportProgress(PackageExportStage.PACKING, 1, 2, filenames[1]),
                    PackageExportProgress(PackageExportStage.CATALOG),
                    PackageExportProgress(PackageExportStage.WRITING, 0, 2, filenames[0]),
                    PackageExportProgress(PackageExportStage.WRITING, 1, 2, filenames[1]),
                    PackageExportProgress(PackageExportStage.FINALIZING)
                ), progress
            )
            val local = ResourceImportService(context, restored).import(png(Color.YELLOW))
            val restoredImport = ResourcePackageImportService(context, restored, ResourceImportService(context, restored))
            restoredImport.importFromZip(Uri.fromFile(allZip)) { _, _, _ -> }
            // Re-importing a package must not promote duplicates or change the library's order.
            restoredImport.importFromZip(Uri.fromFile(allZip)) { _, _, _ -> }
            val categories = restored.categoryDao().getAllCategories()
            assertEquals(listOf("空分类", "Z 分类", "A 分类"), categories.map { it.name })
            assertEquals(listOf(local.syncKey) + galleryOrder.map { it.syncKey }, restored.resourceDao().getAllResourcesOrderedList().map { it.syncKey })
            assertEquals(emptyList<String>(), members(restored, categories[0].id))
            assertEquals(expectedZ, members(restored, categories[1].id))
            assertEquals(galleryOrder.map { it.syncKey }, members(restored, categories[2].id))

            val singleImport = ResourcePackageImportService(context, single, ResourceImportService(context, single))
            singleImport.importFromZip(Uri.fromFile(singleZip)) { _, _, _ -> }
            assertEquals(listOf("Z 分类"), single.categoryDao().getAllCategories().map { it.name })
            assertEquals(expectedZ, single.resourceDao().getAllResourcesOrderedList().map { it.syncKey })

            val dao = source.resourceDao()
            val beforeRelations = source.resourceCategoryDao().getAllRelationsForSync()
            dao.reorderAll(listOf(red.resourceId, blue.resourceId, green.resourceId))
            dao.moveResourceAtAnchor(red.resourceId, green.resourceId, after = true)
            assertEquals(listOf(blue.resourceId, green.resourceId, red.resourceId), dao.getOrderedResourceIds())
            assertEquals(listOf(green.syncKey, red.syncKey), members(source, z))
            assertEquals(2, dao.moveSelectedResourcesToEdge(setOf(red.resourceId, blue.resourceId), front = true))
            assertEquals(listOf(blue.resourceId, red.resourceId, green.resourceId), dao.getOrderedResourceIds())
            assertEquals(2, dao.moveSelectedResourcesToEdge(setOf(green.resourceId, blue.resourceId), front = false))
            assertEquals(listOf(red.resourceId, blue.resourceId, green.resourceId), dao.getOrderedResourceIds())
            assertEquals(beforeRelations, source.resourceCategoryDao().getAllRelationsForSync())
        } finally {
            listOf(source, restored, single).forEach { database ->
                database.resourceDao().getAllResourcesOrderedList().forEach { File(context.filesDir, "resources/${it.filename}").delete() }
                database.close()
            }
            allZip.delete()
            singleZip.delete()
        }
    }

    private fun newLibrary() = Room.inMemoryDatabaseBuilder(context, SuzuDatabase::class.java).build()

    private suspend fun members(database: SuzuDatabase, category: Long) =
        database.resourceCategoryDao().getResourcesForCategoryList(category).map { it.syncKey }

    private fun png(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
            output.toByteArray()
        }
    }
}
