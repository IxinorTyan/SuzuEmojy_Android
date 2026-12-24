package com.suzu.test

import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.LanSyncStateEntity
import com.suzu.test.resource.ImportSize
import com.suzu.test.resource.LibraryRefurbish
import com.suzu.test.ui.settings.SettingsOtherActivity
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.resource.clean.ResourceCleaner
import com.suzu.test.resource.hash.ResourceHasher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class EdgeAuditTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private fun fixture(name: String) = runner.context.assets.open("resize-fixtures/$name")

    @Test fun sameKeysAsWindowsForImportsAndFileResize() = runBlocking {
        val lines = fixture("keys.tsv").bufferedReader().use { it.readLines() }
        assertEquals(9, lines.size)
        for (line in lines) {
            val root = Files.createTempDirectory(context.cacheDir.toPath(), "resize-").toFile()
            val db = Room.inMemoryDatabaseBuilder(context, SuzuDatabase::class.java).build()
            try {
                val (name, size, key, fileMd5) = line.split('\t')
                val dir = File(root, "resources")
                val service = ResourceImportService(context, db, dir, size.toInt())
                val file = File(root, name)
                val raw = fixture(name).use { it.readBytes() }
                file.writeBytes(raw)
                val result = service.import(raw)
                assertEquals("$name $size", key, result.syncKey)
                val saved = File(dir, result.filename).readBytes()
                assertEquals("$name $size", fileMd5, ResourceHasher.fileMd5(saved))
                assertArrayEquals(ResourceCleaner.normalizeOversized(file, size.toInt()), saved)
                assertEquals(result.resourceId, service.import(raw).existingResourceId)
                assertEquals(result.resourceId, service.import(saved).existingResourceId)
            } finally { db.close(); root.deleteRecursively() }
        }
    }

    @Test fun savedImportLimitAppliesToTheNextImportAndCanBeDisabled() = runBlocking {
        val previous = ImportSize.read(context)
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "resize-settings-").toFile()
        val db = Room.inMemoryDatabaseBuilder(context, SuzuDatabase::class.java).build()
        try {
            ImportSize.save(context, 720)
            ActivityScenario.launch(SettingsOtherActivity::class.java).use { screen ->
                screen.onActivity { activity ->
                    val input = activity.findViewById<android.widget.EditText>(R.id.etMaxSide)
                    assertFalse(input.isShown)
                    activity.findViewById<android.view.View>(R.id.switchImportLimit).performClick()
                    assertTrue(input.isShown)
                    input.setText("480")
                    activity.findViewById<android.view.View>(R.id.btnApplySide).performClick()
                }
                val source = fixture("partial.gif").use { it.readBytes() }
                suspend fun importKey() = ResourceImportService(context, db, root).import(source).syncKey
                val expected = fixture("keys.tsv").bufferedReader().use { it.readLines() }
                    .filter { it.startsWith("partial.gif\t") }.associate { it.split('\t').let { row -> row[1] to row[2] } }
                assertEquals(expected["480"], importKey())
                screen.recreate()
                screen.onActivity { activity ->
                    assertEquals("480", activity.findViewById<android.widget.EditText>(R.id.etMaxSide).text.toString())
                    activity.findViewById<android.view.View>(R.id.switchImportLimit).performClick()
                }
                assertEquals(expected["720"], importKey())
            }
        } finally { ImportSize.save(context, previous); db.close(); root.deleteRecursively() }
    }

    @Test fun v2UpgradeAndManualResizeKeepTheSameRows() = runBlocking {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "resize-upgrade-").toFile()
        val dir = File(root, "resources")
        val db = Room.inMemoryDatabaseBuilder(context, SuzuDatabase::class.java).build()
        try {
            val service = ResourceImportService(context, db, dir)
            val gif = fixture("partial.gif").use { it.readBytes() }
            val rawKey = "f:${ResourceHasher.fileMd5(gif)}"
            val movie = service.importSynced(gif, rawKey)
            val still = service.import(fixture("alpha.png").use { it.readBytes() })
            db.resourceDao().updateKeywords(movie.resourceId, "动画")
            db.lanSyncStateDao().write(LanSyncStateEntity("android.library-refurbish.v2", "done"))
            db.lanSyncStateDao().write(LanSyncStateEntity("revision:peer", "test"))
            val tool = LibraryRefurbish(root)
            tool.run(db)
            val saved = db.resourceDao().getById(movie.resourceId)!!
            assertEquals(rawKey, saved.syncKey)
            assertEquals(720, saved.width)
            assertTrue(saved.isAnimated)
            assertEquals(movie.resourceId, service.import(gif).existingResourceId)
            assertEquals(movie.resourceId, service.import(File(dir, saved.filename).readBytes()).existingResourceId)
            val before = db.resourceDao().getAllResourcesOrderedList()
            val ids = before.map { it.id }
            assertEquals(2, tool.resize(db, ids, 480))
            assertEquals(0, tool.resize(db, ids, 480))
            val after = db.resourceDao().getAllResourcesOrderedList()
            assertEquals(ids, after.map { it.id })
            assertEquals(before.map { it.keywords }, after.map { it.keywords })
            assertTrue(after.all { it.width == 480 })
            assertEquals(1, tool.resize(db, listOf(movie.resourceId), 320))
            assertEquals(480, db.resourceDao().getById(still.resourceId)!!.width)
            val resized = db.resourceDao().getById(movie.resourceId)!!
            assertEquals(320, resized.width)
            assertEquals("f:${resized.fileMd5}", resized.syncKey)
            assertEquals(movie.resourceId, service.import(File(dir, resized.filename).readBytes()).existingResourceId)
        } finally { db.close(); root.deleteRecursively() }
    }
}
