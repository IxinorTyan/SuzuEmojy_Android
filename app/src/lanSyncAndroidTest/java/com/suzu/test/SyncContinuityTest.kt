package com.suzu.test

import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.ResourceCategoryEntity
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.hash.ResourceHasher
import com.suzu.test.resource.sync.AndroidSyncLibrary
import com.suzu.test.resource.sync.SyncExchange
import com.suzu.test.resource.sync.SyncExecutor
import com.suzu.test.resource.sync.SyncFileRecovery
import com.suzu.test.resource.sync.SyncHistory
import com.suzu.test.resource.sync.SyncMerge
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Two isolated stores. Only the transport is local; both use the real ZIP, history and commit paths. */
@RunWith(AndroidJUnit4::class)
class SyncContinuityTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = kotlin.io.path.createTempDirectory(app.cacheDir.toPath()).toFile()
    private val cache = File(root, "transfer").apply { mkdirs() }

    private inner class Store(name: String) {
        val dir = File(root, name)
        val resources = File(dir, "resources").apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(app, SuzuDatabase::class.java).build()
        val library = AndroidSyncLibrary(object : ContextWrapper(app) {
            override fun getFilesDir() = dir
        }, db, SyncFileRecovery(dir, db))

        suspend fun add(n: Int): ResourceEntity {
            val image = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
            image.eraseColor(0xff000000.toInt() or n)
            val pixel = ResourceHasher.pixelMd5(image)
            val bytes = ByteArrayOutputStream().use {
                image.compress(Bitmap.CompressFormat.PNG, 100, it)
                it.toByteArray()
            }
            image.recycle()
            val file = File(resources, "$n.png").apply { writeBytes(bytes) }
            val row = ResourceEntity(filename = file.name, format = "PNG", isAnimated = false,
                syncKey = "p:$pixel", pixelMd5 = pixel, fileMd5 = ResourceHasher.fileMd5(bytes),
                width = 3, height = 3, byteSize = file.length(), sortOrder = n)
            return row.copy(id = db.resourceDao().insert(row))
        }

        suspend fun remove(key: String) {
            val row = db.resourceDao().getBySyncKey(key)!!
            db.resourceDao().deleteById(row.id)
            check(File(resources, row.filename).delete())
        }

        suspend fun verifyStorage(peer: String) {
            val state = db.lanSyncStateDao()
            assertTrue(state.readGroup("android.sync.*").isEmpty())
            val prefix = SyncHistory.prefix(peer)
            val revisions = state.readGroup("$prefix:*").map { it.key.removePrefix("$prefix:").substringBefore(':') }
            assertTrue(revisions.toSet().size in 1..2)
            val live = db.resourceDao().getAllResourcesOrderedList().map { it.filename }.toSet()
            assertEquals(live, resources.list()!!.toSet())
        }
    }

    private val phone = Store("phone")
    private val host = Store("host")
    private var roundId = 0

    @After fun close() {
        phone.db.close()
        host.db.close()
        root.deleteRecursively()
    }

    private suspend fun round(
        downloads: Set<String> = emptySet(), uploads: Set<String> = emptySet(), dropDecision: Boolean = false
    ): SyncMerge {
        val a = host.library.device()
        val b = phone.library.device()
        val desktop = host.library.capture(a, b)
        val mobile = phone.library.capture(b, a)
        val baseline = host.library.common(desktop, mobile.revision)
        val next = (++roundId).toString(16).padStart(32, '0')
        val merge = SyncMerge.reconcile(baseline.library, desktop.library, mobile.library, next,
            desktop.skipped + mobile.skipped, baseline.held)
        assertEquals("round $roundId download", downloads, merge.other.receive.keys)
        assertEquals("round $roundId upload", uploads, merge.other.send.keys)
        val outgoing = File(cache, "upload.zip")
        val exchange = object : SyncExchange {
            override val streaming = true
            override suspend fun receive(destination: File) {
                host.library.files.export(desktop, destination, merge.preferred.send, true)
            }
            override suspend fun send(source: File) { source.copyTo(outgoing) }
            override suspend fun validate(localRejected: Set<String>): Set<String> {
                assertTrue(localRejected.isEmpty())
                return localRejected
            }
            override suspend fun awaitCommit() {
                host.library.files.withPrepared(desktop.icons, merge.preferred, outgoing.takeIf { it.exists() }, true) {
                    assertTrue(it.rejected.isEmpty())
                    host.library.apply(desktop, merge.preferred, it, baseline)
                }
                if (dropDecision) throw IOException("lost decision")
            }
            override suspend fun acknowledge(applied: Boolean) { assertTrue(applied) }
        }
        try {
            SyncExecutor(phone.library, cache).execute(mobile, merge.other, exchange)
            check(!dropDecision)
        } catch (e: IOException) {
            if (!dropDecision || e.message != "lost decision") throw e
        } finally {
            outgoing.delete()
        }
        assertTrue(cache.list()!!.isEmpty())
        host.verifyStorage(b)
        phone.verifyStorage(a)
        val first = host.library.capture(a, b)
        val second = phone.library.capture(b, a)
        assertEquals(next, first.revision)
        if (dropDecision) {
            assertEquals(mobile.revision, second.revision)
            assertEquals(mobile.library, second.library)
            assertEquals(baseline.library, host.library.common(first, second.revision).library)
        } else {
            assertEquals(next, second.revision)
            val saved = host.library.common(first)
            val other = phone.library.common(second)
            assertEquals(saved.held, other.held)
            assertEquals(saved.library, other.library)
            if (saved.held.isEmpty()) {
                assertEquals(merge.preferred.target, first.library)
                assertEquals(first.library, second.library)
                assertEquals(first.library, saved.library)
            }
        }
        return merge
    }

    @Test fun largeLibraryRetiresMultipleBatchesAndRetriesOnlyMissingImages() = runBlocking {
        val originals = host.db.withTransaction { (1..1862).map { host.add(it) } }
        round(downloads = originals.mapTo(hashSetOf()) { it.syncKey })
        val removed = originals.take(257)
        host.db.withTransaction { for (row in removed) host.remove(row.syncKey) }
        val uploaded = phone.add(2000).syncKey
        val downloaded = host.add(2001).syncKey
        round(setOf(downloaded), setOf(uploaded), dropDecision = true)
        round(setOf(downloaded))
        val stable = round().other.target.resources
        assertEquals(1607, stable.size)
        assertEquals(originals.drop(257).map { it.syncKey }.toSet() + uploaded + downloaded,
            stable.map { it.key }.toSet())
        val trash = File(phone.dir, "lan-sync-trash").walkTopDown().filter { it.isFile }.toList()
        assertEquals(257, trash.size)
        assertEquals(removed.map { it.fileMd5 }.toSet(), trash.map { ResourceHasher.fileMd5(it.readBytes()) }.toSet())
    }

    @Test fun independentEditsAndRepeatedInterruptionsConvergeWithoutResurrectingDeletes() = runBlocking {
        val original = host.add(1)
        val second = host.add(2)
        val group = host.db.categoryDao().append("initial")
        round(downloads = setOf(original.syncKey, second.syncKey))
        val local = phone.db.resourceDao().getBySyncKey(original.syncKey)!!
        val folder = phone.db.categoryDao().getAllCategories().single().id
        var last = second.syncKey
        repeat(6) { index ->
            val added = host.add(3 + index)
            host.remove(last)
            phone.db.resourceDao().updateKeywords(local.id, "phone$index")
            host.db.resourceDao().updateKeywords(original.id, "host$index")
            host.db.categoryDao().rename(group, "host$index")
            phone.db.categoryDao().rename(folder, "phone$index")
            val links = phone.db.resourceCategoryDao()
            if (index % 2 == 0) links.addResourceToCategory(ResourceCategoryEntity(local.id, folder))
            else links.removeResourceFromCategory(local.id, folder)
            if (index % 2 == 0) round(setOf(added.syncKey), dropDecision = true)
            val merged = round(setOf(added.syncKey))
            val target = merged.other.target
            assertEquals("host$index", target.categories.single().name)
            assertEquals(setOf(added.syncKey, original.syncKey), target.resources.map { it.key }.toSet())
            val edited = target.resources.single { it.key == original.syncKey }
            assertEquals(listOf("host$index", "phone$index"), edited.keywords)
            assertEquals(index % 2 == 0, edited.categories.isNotEmpty())
            val order = phone.db.resourceDao().getOrderedResourceIds().reversed()
            phone.db.resourceDao().reorderAll(order)
            val reordered = round()
            assertEquals(target.resources.reversed(), reordered.other.target.resources)
            last = added.syncKey
        }
        val file = File(phone.resources, local.filename)
        val bytes = file.readBytes()
        file.writeBytes(bytes.reversedArray())
        host.remove(original.syncKey)
        assertEquals(setOf(original.syncKey), round().other.held)
        file.writeBytes(bytes)
        assertEquals(listOf(last), round().other.target.resources.map { it.key })
        assertEquals(listOf(last), round().other.target.resources.map { it.key })
    }

    @Test fun unchangedRoundsDoNotAccumulateHistoryOrTrash() = runBlocking {
        var active = host.add(1)
        round(setOf(active.syncKey))
        val prefix = SyncHistory.prefix(host.library.device())
        val trash = File(phone.dir, "lan-sync-trash")
        var retiredBytes = 0L
        repeat(10) { batch ->
            host.remove(active.syncKey)
            retiredBytes += active.byteSize
            active = host.add(batch + 2)
            val revision = round(setOf(active.syncKey)).other.revision
            val current = phone.db.lanSyncStateDao().readGroup("$prefix:$revision:*").single().value
            repeat(9) {
                round()
                val saved = phone.db.lanSyncStateDao().readGroup("$prefix:*")
                assertEquals(listOf(current, current), saved.map { it.value })
                val files = trash.walkTopDown().filter { it.isFile }.toList()
                assertEquals(batch + 1, files.size)
                assertEquals(retiredBytes, files.sumOf { it.length() })
            }
        }
    }

    @Test fun largeImageIconsRoundTripWithoutChangingBytes() = runBlocking {
        val icons = File(host.dir, "category_icons").apply { mkdirs() }
        val gif = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", 0)
        val expected = (1..13).map { n ->
            val file = File(icons, "$n.gif")
            file.outputStream().buffered().use { out ->
                out.write(gif, 0, gif.size - 1)
                out.write(0x21)
                out.write(0xfe)
                val block = ByteArray(256) { n.toByte() }.apply { this[0] = 0xff.toByte() }
                repeat(65536) { out.write(block) }
                out.write(0)
                out.write(0x3b)
            }
            host.db.categoryDao().append("icon$n", "file:category_icons/$n.gif")
            file.inputStream().use(ResourceHasher::fileMd5)
        }
        val result = round()
        assertEquals(expected.size, result.other.receive.icons.size)
        val actual = phone.db.categoryDao().getAllCategories().map {
            File(phone.dir, it.iconPath!!.removePrefix("file:")).inputStream().use(ResourceHasher::fileMd5)
        }
        assertEquals(expected, actual)
        assertTrue(!round().other.receive.any)
    }
}
