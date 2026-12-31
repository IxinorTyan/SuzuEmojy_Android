package com.suzu.test

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.LanSyncStateEntity
import com.suzu.test.resource.sync.AndroidSyncLibrary
import com.suzu.test.resource.sync.SyncAssets
import com.suzu.test.resource.sync.SyncBaseline
import com.suzu.test.resource.sync.SyncCategory
import com.suzu.test.resource.sync.SyncHistory
import com.suzu.test.resource.sync.SyncIcon
import com.suzu.test.resource.sync.SyncLibrary
import com.suzu.test.resource.sync.SyncMerge
import com.suzu.test.resource.sync.SyncPlan
import com.suzu.test.resource.sync.SyncResource
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class SyncHistoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val db = Room.inMemoryDatabaseBuilder(context, SuzuDatabase::class.java).build()
    private val state = db.lanSyncStateDao()
    private val library = AndroidSyncLibrary(context, db)
    private val device = "1".repeat(32)
    private val peer = "2".repeat(32)
    private val a = "a".repeat(32)
    private val b = "b".repeat(32)
    private val c = "c".repeat(32)
    private val empty = SyncAssets(emptySet(), emptySet())

    @After fun close() = db.close()

    private suspend fun apply(
        before: AndroidSyncLibrary.Capture, revision: String, common: SyncHistory.Checkpoint? = null
    ) {
        val plan = SyncPlan.create(before.library, before.skipped, revision, before.library,
            before.categories.keys.associateWith { it }, before.skipped, empty)
        library.files.withPrepared(before.icons, plan, null, true) { library.apply(before, plan, it, common) }
    }

    @Test fun retryBranchesFromTheLastAcknowledgedRevisionWithoutRevertingLocalEdits() = runBlocking {
        val id = db.categoryDao().append("first", "text:🐈")
        val first = library.capture(device, peer)
        apply(first, a)
        val acknowledged = library.capture(device, peer)
        assertEquals(null, library.common(acknowledged, null).library)
        db.categoryDao().rename(id, "second")
        apply(library.capture(device, peer), b)
        db.categoryDao().rename(id, "local edit")
        val retry = library.capture(device, peer)
        val old = library.common(retry, a)
        assertEquals(first.library, old.library)
        assertEquals("second", library.common(retry).library!!.categories.single().name)
        assertTrue(runCatching { library.common(retry, null) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { library.common(retry, c) }.exceptionOrNull() is IOException)
        val merge = SyncMerge.reconcile(old.library, retry.library, first.library, c, previouslyHeld = old.held)
        library.files.withPrepared(retry.icons, merge.preferred, null, true) {
            library.apply(retry, merge.preferred, it, old)
        }
        val latest = library.capture(device, peer)
        assertEquals("local edit", latest.library.categories.single().name)
        assertEquals(latest.library, library.common(latest).library)
        assertEquals(first.library, library.common(latest, a).library)
        assertTrue(runCatching { library.common(latest, b) }.exceptionOrNull() is IOException)
        assertTrue(state.readGroup("${SyncHistory.prefix(peer)}:$b:*").isEmpty())
        val another = library.capture(device, "3".repeat(32))
        assertTrue(runCatching { library.common(another, a) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { apply(another, a, old) }.exceptionOrNull() is IOException)
    }

    @Test fun legacyRevisionNeedsOneCompleteRoundBeforeIndependentMerge() = runBlocking {
        state.write(LanSyncStateEntity("revision:$peer", a))
        val legacy = library.capture(device, peer)
        assertTrue(runCatching { library.common(legacy) }.exceptionOrNull() is IOException)
        val plan = SyncPlan.create(legacy.library, emptySet(), b, legacy.library, emptyMap(), setOf("p:$a"), empty)
        library.files.withPrepared(legacy.icons, plan, null, true) { library.apply(legacy, plan, it) }
        val partial = library.capture(device, peer)
        assertEquals(b, partial.revision)
        assertTrue(runCatching { library.common(partial) }.exceptionOrNull() is IOException)
        apply(partial, c)
        val complete = library.capture(device, peer)
        assertEquals(complete.library, library.common(complete).library)
        assertTrue(runCatching { library.common(complete, b) }.exceptionOrNull() is IOException)
    }

    @Test fun fullLibraryHistorySurvivesHeldRowsAndChunkRotation() = runBlocking {
        val random = kotlin.random.Random(81)
        val group = SyncCategory(device, "收藏😺", SyncIcon("image", "icons/$a$b.png"))
        val rows = List(35_000) {
            val key = java.util.UUID(random.nextLong(), random.nextLong()).toString().replace("-", "")
            SyncResource("p:$key", listOf("词", "😄"), listOf(device))
        }
        val all = SyncLibrary(listOf(group), rows)
        suspend fun save(next: String, target: SyncLibrary, held: Set<String>): SyncHistory.Checkpoint {
            val base = SyncBaseline.read(state, device, peer)
            val plan = SyncPlan.create(target, held, next, target, mapOf(device to device), held, empty)
            val update = base.history.prepare(state, plan, null)
            db.withTransaction { base.commit(state, next, mapOf(device to 1L), update) }
            return SyncBaseline.read(state, device, peer).history.match(state, next)
        }
        assertEquals(all, save(a, all, emptySet()).library)
        val held = setOf(rows.first().key)
        val changed = all.copy(resources = rows.drop(1) + rows.first().copy(key = "f:$c"))
        val partial = save(b, changed, held)
        assertEquals(held, partial.held)
        assertEquals(35_001, partial.library!!.resources.size)
        assertEquals(rows.first(), partial.library!!.resources.first())
        val chunks = state.readGroup("${SyncHistory.prefix(peer)}:$b:*")
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.value.length <= 128 * 1024 })
        assertEquals(changed, save(c, changed, emptySet()).library)
        assertTrue(state.readGroup("${SyncHistory.prefix(peer)}:$a:*").isEmpty())
        val latest = SyncBaseline.read(state, device, peer).history
        assertEquals(partial.library, latest.match(state, b).library)
        state.remove(chunks.first().key)
        assertTrue(runCatching { latest.match(state, b) }.isFailure)
        assertEquals(changed, latest.match(state, c).library)
    }
}
