package com.suzu.test

import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.resource.sync.AndroidSyncLibrary
import com.suzu.test.resource.sync.SyncExchange
import com.suzu.test.resource.sync.SyncExecutor
import com.suzu.test.resource.sync.SyncMerge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class SyncExecutorTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = kotlin.io.path.createTempDirectory(app.cacheDir.toPath()).toFile()
    private val cache = File(root, "transfers").apply { mkdirs() }
    private var space = Long.MAX_VALUE
    private val local = object : ContextWrapper(app) {
        override fun getFilesDir(): File = object : File(root.path) {
            override fun getUsableSpace() = minOf(space, super.getUsableSpace())
        }
    }
    private val remote = object : ContextWrapper(app) {
        override fun getFilesDir() = File(root, "remote").apply { mkdirs() }
    }
    private val db = Room.inMemoryDatabaseBuilder(app, SuzuDatabase::class.java).build()
    private val source = Room.inMemoryDatabaseBuilder(app, SuzuDatabase::class.java).build()
    private val library = AndroidSyncLibrary(local, db)
    private val other = AndroidSyncLibrary(remote, source)
    private val executor = SyncExecutor(library, cache)
    private val revision = "b".repeat(32)
    private val receipts = mutableListOf<Boolean>()

    @After fun close() {
        db.close()
        source.close()
        root.deleteRecursively()
    }

    private open inner class Exchange : SyncExchange {
        override val streaming = true
        override suspend fun receive(destination: File) { incoming.copyTo(destination, overwrite = true) }
        override suspend fun send(source: File) = error("unexpected upload")
        override suspend fun validate(localRejected: Set<String>) = localRejected
        override suspend fun awaitCommit() = Unit
        override suspend fun acknowledge(applied: Boolean) { receipts.add(applied) }
    }

    private val incoming = File(root, "fixture.zip")

    private suspend fun round(exchange: Exchange) {
        val bytes = ByteArrayOutputStream()
        Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.BLUE)
            compress(Bitmap.CompressFormat.PNG, 100, bytes)
            recycle()
        }
        val image = ResourceImportService(remote, source).import(bytes.toByteArray())
        source.categoryDao().append("blue", "res:${image.resourceId}")
        val a = library.device()
        val b = other.device()
        val localRows = library.capture(a, b)
        val remoteRows = other.capture(b, a)
        val merge = SyncMerge.reconcile(null, remoteRows.library, localRows.library, revision)
        other.files.export(remoteRows, incoming, merge.preferred.send, exchange.streaming)
        executor.execute(localRows, merge.other, exchange)
    }

    private suspend fun assertNotCommitted() {
        assertTrue(cache.list()!!.isEmpty())
        assertTrue(File(root, "resources").listFiles().orEmpty().isEmpty())
        assertTrue(File(root, "category_icons").listFiles().orEmpty().isEmpty())
        assertTrue(db.resourceDao().getAllResourcesOrderedList().isEmpty())
        val state = db.lanSyncStateDao()
        assertTrue(state.readGroup("android.sync.*").isEmpty())
        assertTrue(state.readGroup("android.history.*").isEmpty())
        assertTrue(state.readGroup("revision:*").isEmpty())
    }

    private suspend fun insufficientSpace(stream: Boolean) {
        val error = runCatching {
            round(object : Exchange() {
                override val streaming = stream
                override suspend fun receive(destination: File) {
                    super.receive(destination)
                    space = 1 // The archive fits, but the extracted assets do not.
                }
            })
        }.exceptionOrNull()
        assertEquals("手机暂存空间不足。", error?.message)
        assertTrue(receipts.isEmpty())
        assertNotCommitted()
    }

    @Test fun legacyPackageMustFitAfterDownload() = runBlocking { insufficientSpace(false) }
    @Test fun streamingPackageMustFitAfterDownload() = runBlocking { insufficientSpace(true) }

    @Test fun sqliteFullDuringCommitRollsBackHistoryAndStagedFiles() = runBlocking {
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL("CREATE TABLE pressure (payload BLOB)")
        sqlite.execSQL("""CREATE TRIGGER pressure_on_revision AFTER INSERT ON lan_sync_state
            WHEN NEW.`key` GLOB 'revision:*'
            BEGIN INSERT INTO pressure VALUES(zeroblob(1048576)); END""")
        val error = runCatching {
            round(object : Exchange() {
                override suspend fun awaitCommit() {
                    val pages = sqlite.query("PRAGMA page_count").use { it.moveToFirst(); it.getLong(0) }
                    sqlite.query("PRAGMA max_page_count=$pages").use { it.moveToFirst(); assertEquals(pages, it.getLong(0)) }
                }
            })
        }.exceptionOrNull()
        assertTrue(error.toString(), error is SyncExecutor.CommitFailure && !error.applied)
        assertTrue(error?.cause.toString(), error?.cause is android.database.sqlite.SQLiteFullException)
        assertEquals(listOf(false), receipts)
        assertNotCommitted()
        assertTrue(db.categoryDao().getAllCategories().isEmpty())
    }

    @Test fun cancellationDuringValidationAbortsStagedFilesWithoutReceipt() = runBlocking {
        val staged = CompletableDeferred<Unit>()
        val job = launch {
            round(object : Exchange() {
                override suspend fun validate(localRejected: Set<String>): Set<String> {
                    assertEquals(1, File(root, "resources").list()!!.size)
                    assertTrue(cache.list()!!.isEmpty())
                    staged.complete(Unit)
                    awaitCancellation()
                }
            })
        }
        withTimeout(10_000) { staged.await() }
        job.cancelAndJoin()
        assertTrue(receipts.isEmpty())
        assertNotCommitted()
    }

    @Test fun lostDecisionAbortsLegacyPackageWithoutReceipt() = runBlocking {
        val error = runCatching {
            round(object : Exchange() {
                override val streaming = false
                override suspend fun awaitCommit() { throw IOException("decision lost") }
            })
        }.exceptionOrNull()
        assertEquals("decision lost", error?.message)
        assertTrue(receipts.isEmpty())
        assertNotCommitted()
    }

    @Test fun cancellationAfterPositiveDecisionFinishesCommitAndReceipt() = runBlocking {
        val job = launch {
            round(object : Exchange() {
                override suspend fun awaitCommit() { currentCoroutineContext().cancel() }
            })
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf(true), receipts)
        val after = library.capture(library.device(), other.device())
        assertEquals(revision, after.revision)
        assertEquals(after.library, library.common(after).library)
        assertTrue(cache.list()!!.isEmpty())
    }

    @Test fun unrequestedRejectionStopsBeforeRemoteCommit() = runBlocking {
        val error = runCatching {
            round(object : Exchange() {
                override suspend fun validate(localRejected: Set<String>) = setOf("p:$revision")
                override suspend fun awaitCommit() = error("unexpected commit")
            })
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(receipts.isEmpty())
        assertNotCommitted()
    }

    @Test fun concurrentEditAfterPreparationReportsLocalFailureAndPreservesTheEdit() = runBlocking {
        val error = runCatching {
            round(object : Exchange() {
                override suspend fun awaitCommit() { db.categoryDao().append("local") }
            })
        }.exceptionOrNull()
        assertEquals(false, (error as SyncExecutor.CommitFailure).applied)
        assertEquals(listOf(false), receipts)
        assertEquals("local", db.categoryDao().getAllCategories().single().name)
        assertNotCommitted()
    }

    @Test fun lostReceiptDoesNotRollbackOrSendFailureAfterCommit() = runBlocking {
        val error = runCatching {
            round(object : Exchange() {
                override suspend fun acknowledge(applied: Boolean) {
                    super.acknowledge(applied)
                    throw IOException("receipt lost")
                }
            })
        }.exceptionOrNull()
        assertTrue((error as SyncExecutor.CommitFailure).applied)
        assertEquals(listOf(true), receipts)
        val after = library.capture(library.device(), other.device())
        assertEquals(revision, after.revision)
        assertEquals(after.library, library.common(after).library)
        assertEquals(1, after.library.resources.size)
        assertTrue(cache.list()!!.isEmpty())
    }
}
