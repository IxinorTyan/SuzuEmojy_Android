package com.suzu.test

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.resource.sync.AndroidSyncLibrary
import com.suzu.test.resource.sync.SyncAssets
import com.suzu.test.resource.sync.SyncExchange
import com.suzu.test.resource.sync.SyncExecutor
import com.suzu.test.resource.sync.SyncFileRecovery
import com.suzu.test.resource.sync.SyncMerge
import com.suzu.test.resource.sync.SyncPlan
import com.suzu.test.storage.CacheCleanManager
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class SyncRecoveryTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(app.filesDir, "sync-restart-test")
    private val context = object : ContextWrapper(app) {
        override fun getFilesDir() = root
        override fun getCacheDir() = File(root, "transfers")
    }
    private val resources = File(root, "resources")
    private val revision = "b".repeat(32)
    private val peer = "a".repeat(32)
    private val database = "sync-restart-test.db"

    @Test fun twoAndroidLibrariesCanMergeAndApplyWithoutWindows() = runBlocking {
        root.mkdirs()
        val remote = object : ContextWrapper(app) {
            override fun getFilesDir() = File(root, "remote").apply { mkdirs() }
        }
        val first = Room.inMemoryDatabaseBuilder(app, SuzuDatabase::class.java).build()
        val second = Room.inMemoryDatabaseBuilder(app, SuzuDatabase::class.java).build()
        try {
            val left = AndroidSyncLibrary(context, first)
            val right = AndroidSyncLibrary(remote, second)
            val a = left.device()
            val b = right.device()
            val red = ResourceImportService(context, first).import(png(Color.RED))
            val blue = ResourceImportService(remote, second).import(png(Color.BLUE))
            val groupA = first.categoryDao().append("colors")
            val groupB = second.categoryDao().append("colors", "text:🎨")
            first.resourceCategoryDao().addResourcesToCategoryBatch(listOf(red.resourceId), groupA)
            second.resourceCategoryDao().addResourcesToCategoryBatch(listOf(blue.resourceId), groupB)
            val local = left.capture(a, b)
            val other = right.capture(b, a)
            val merge = SyncMerge.reconcile(null, local.library, other.library, revision)
            val toRight = File(root, "to-right.zip")
            val cache = File(root, "transfers").apply { mkdirs() }
            var acknowledged = false
            val exchange = object : SyncExchange {
                override val streaming = true
                override suspend fun receive(destination: File) {
                    right.files.export(other, destination, merge.other.send, streaming)
                }
                override suspend fun send(source: File) { source.copyTo(toRight) }
                override suspend fun validate(localRejected: Set<String>): Set<String> {
                    assertTrue(cache.list()!!.isEmpty())
                    return localRejected
                }
                override suspend fun awaitCommit() {
                    right.files.withPrepared(other.icons, merge.other, toRight, streaming) { prepared ->
                        right.apply(other, merge.other, prepared)
                    }
                }
                override suspend fun acknowledge(applied: Boolean) { acknowledged = applied }
            }
            SyncExecutor(left, cache).execute(local, merge.preferred, exchange) {
                if (it == SyncExecutor.Step.VALIDATING) assertEquals(1, cache.list()!!.size)
            }
            assertTrue(acknowledged)
            val common = merge.preferred.target
            val after = left.capture(a, b)
            val afterOther = right.capture(b, a)
            assertEquals(common, after.library)
            assertEquals(common, afterOther.library)
            assertEquals(revision, after.revision)
            assertEquals(revision, afterOther.revision)
            assertEquals(groupB, afterOther.categories.values.single().id)
            val saved = left.common(after, afterOther.revision)
            assertEquals(common, saved.library)
            assertEquals(common, right.common(afterOther, after.revision).library)
            val repeated = SyncMerge.reconcile(saved.library, after.library, afterOther.library, "c".repeat(32),
                previouslyHeld = saved.held)
            assertTrue(repeated.conflicts.isEmpty())
            assertTrue(!repeated.preferred.send.any && !repeated.other.send.any)
        } finally {
            first.close()
            second.close()
            root.deleteRecursively()
        }
    }

    @Test fun returningToEarlierIconReusesCommittedFile() = runBlocking {
        root.mkdirs()
        val remote = object : ContextWrapper(app) {
            override fun getFilesDir() = File(root, "remote").apply { mkdirs() }
        }
        val source = Room.inMemoryDatabaseBuilder(app, SuzuDatabase::class.java).build()
        val db = Room.inMemoryDatabaseBuilder(app, SuzuDatabase::class.java).build()
        try {
            val library = AndroidSyncLibrary(context, db)
            val other = AndroidSyncLibrary(remote, source)
            val device = library.device()
            val importer = ResourceImportService(remote, source)
            val a = importer.import(png(Color.RED)).resourceId
            val b = importer.import(png(Color.BLUE)).resourceId
            val group = source.categoryDao().append("colors")
            val paths = listOf(a, b, a).mapIndexed { index, id ->
                source.categoryDao().setIcon(group, "res:$id")
                val before = library.capture(device, peer)
                val outgoing = other.capture(peer, device)
                val plan = SyncPlan.create(before.library, emptySet(), index.toString().repeat(32), outgoing.library,
                    before.categories.keys.associateWith { it }, emptySet(), SyncAssets(emptySet(), emptySet()))
                val zip = File(root, "incoming-$index.zip")
                other.files.export(outgoing, zip, plan.receive, true)
                library.files.withPrepared(before.icons, plan, zip, true) {
                    library.apply(before, plan, it)
                }
                db.categoryDao().getAllCategories().single().iconPath
            }
            assertEquals(paths.first(), paths.last())
            assertEquals(2, File(root, "category_icons").listFiles()!!.size)
        } finally {
            db.close()
            source.close()
            root.deleteRecursively()
        }
    }

    @Test fun rollbackLeavesNoRetirementOrUncommittedFiles() = runBlocking {
        root.mkdirs()
        val db = Room.inMemoryDatabaseBuilder(app, SuzuDatabase::class.java).build()
        try {
            db.openHelper.writableDatabase.execSQL("""
                CREATE TRIGGER fail_retire BEFORE INSERT ON lan_sync_state
                WHEN NEW.`key` GLOB 'android.sync.retire:*'
                BEGIN SELECT RAISE(ABORT, 'stop retirement'); END
            """.trimIndent())
            val failure = runCatching { prepare(AndroidSyncLibrary(context, db), db, "rollback") }.exceptionOrNull()
            assertEquals(false, (failure as SyncExecutor.CommitFailure).applied)
            assertTrue(failure.cause?.message.orEmpty().contains("stop retirement"))
            val oldName = File(root, "old-name").readText()
            assertEquals(oldName, db.resourceDao().getAllResourcesOrderedList().single().filename)
            assertEquals(setOf(oldName, "sync-unrelated.png"), resources.list()!!.toSet())
            assertTrue(File(root, "category_icons").listFiles().orEmpty().isEmpty())
            assertTrue(db.categoryDao().getAllCategories().isEmpty())
            assertEquals(null, db.lanSyncStateDao().read("revision:$peer"))
            assertEquals(null, db.lanSyncStateDao().read("bindings:$peer"))
            assertTrue(db.lanSyncStateDao().readGroup("android.history.*").isEmpty())
            assertTrue(db.lanSyncStateDao().readGroup("android.sync.*").isEmpty())
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    // A host stops the isolated test process at the marker, then runs the check in a fresh process.
    @Test fun restart() = runBlocking<Unit> {
        val phase = InstrumentationRegistry.getArguments().getString("recoveryPhase")
        assumeTrue("Needs a host-driven process restart", phase != null)
        val check = phase!!.startsWith("check")
        val committed = phase.endsWith("Committed")
        if (!check) {
            app.deleteDatabase(database)
            root.deleteRecursively()
            root.mkdirs()
        }
        val db = Room.databaseBuilder(app, SuzuDatabase::class.java, database).build()
        try {
            val library = AndroidSyncLibrary(context, db)
            if (!check) {
                prepare(library, db, phase)
                File(root, "ready").writeText(phase)
                awaitCancellation()
            }
            val recovery = SyncFileRecovery(root, db)
            CacheCleanManager.cleanAbandonedImports(context)
            File(root, "lan-sync-trash").takeIf { it.isFile }?.delete()
            recovery.recover()
            recovery.recover()
            assertEquals(emptyList<String>(), context.cacheDir.list()!!.toList())
            assertTrue(db.lanSyncStateDao().readGroup("android.sync.*").isEmpty())
            val oldName = File(root, "old-name").readText()
            val rows = db.resourceDao().getAllResourcesOrderedList()
            assertEquals(1, rows.size)
            val icons = File(root, "category_icons").listFiles().orEmpty()
            assertEquals(if (committed) 1 else 0, icons.size)
            assertEquals(if (committed) revision else null, db.lanSyncStateDao().read("revision:$peer"))
            assertEquals(setOf(rows.single().filename, "sync-unrelated.png"), resources.list()!!.toSet())
            val opened = library.capture(library.device(), peer)
            assertTrue(opened.skipped.isEmpty())
            assertEquals(if (committed) opened.library else null, library.common(opened).library)
            if (committed) assertTrue(File(root, "lan-sync-trash/$revision/$oldName").isFile)
            else assertEquals(oldName, rows.single().filename)
        } finally {
            db.close()
            if (check) {
                app.deleteDatabase(database)
                root.deleteRecursively()
            }
        }
    }

    private suspend fun prepare(library: AndroidSyncLibrary, db: SuzuDatabase, phase: String) {
        val old = ResourceImportService(context, db).import(png(Color.RED))
        File(root, "old-name").writeText(old.filename)
        File(resources, "sync-unrelated.png").writeText("unowned")
        val remote = object : ContextWrapper(app) {
            override fun getFilesDir() = File(root, "remote").apply { mkdirs() }
        }
        val source = Room.inMemoryDatabaseBuilder(app, SuzuDatabase::class.java).build()
        try {
            val added = ResourceImportService(remote, source).import(png(Color.GREEN))
            source.categoryDao().append("green", "res:${added.resourceId}")
            val other = AndroidSyncLibrary(remote, source)
            val device = library.device()
            val before = library.capture(device, peer)
            val outgoing = other.capture(peer, device)
            val plan = SyncPlan.create(before.library, emptySet(), revision, outgoing.library,
                emptyMap(), emptySet(), SyncAssets(emptySet(), emptySet()))
            val cache = File(root, "transfers").apply { mkdirs() }
            SyncExecutor(library, cache).execute(before, plan, object : SyncExchange {
                override val streaming = true
                override suspend fun receive(destination: File) {
                    other.files.export(outgoing, destination, plan.receive, streaming)
                    if (phase == "transfer") {
                        CacheCleanManager.cleanAbandonedImports(context)
                        assertTrue(destination.length() > 0)
                        File(root, "ready").writeText(phase)
                        awaitCancellation()
                    }
                }
                override suspend fun send(source: File) = error("unexpected upload")
                override suspend fun validate(localRejected: Set<String>) = localRejected
                override suspend fun awaitCommit() {
                    val staged = resources.listFiles()!!.single { it.name.startsWith("sync-") && it.name != "sync-unrelated.png" }
                    SyncFileRecovery(root, db).recover()
                    assertTrue(staged.isFile)
                    if (phase == "stage") {
                        File(root, "ready").writeText("stage")
                        awaitCancellation()
                    }
                    // Simulate unavailable storage after Room commits, before retirement.
                    if (phase == "afterCommitted") File(root, "lan-sync-trash").writeText("blocked")
                }
                override suspend fun acknowledge(applied: Boolean) {
                    assertEquals(phase != "rollback", applied)
                }
            })
        } finally {
            source.close()
        }
    }

    private fun png(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
            it.toByteArray()
        }
    }
}
