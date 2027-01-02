package com.suzu.test

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.resource.delete.ResourceDeletion
import com.suzu.test.resource.sync.CloudSync
import com.suzu.test.resource.sync.CloudAction
import com.suzu.test.resource.sync.CloudRecent
import com.suzu.test.resource.sync.CloudResetException
import kotlinx.coroutines.runBlocking
import org.eclipse.jgit.api.Git
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class CloudSyncTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = kotlin.io.path.createTempDirectory(app.cacheDir.toPath()).toFile()
    private val origin = File(root, "origin.git")

    private inner class Phone(label: String) {
        private val dir = File(root, label).apply { mkdirs() }
        val context = object : ContextWrapper(app) {
            override fun getFilesDir() = dir
            override fun getCacheDir() = File(dir, "cache")
            override fun getNoBackupFilesDir() = File(dir, "private").apply { mkdirs() }
        }
        val db = Room.inMemoryDatabaseBuilder(app, SuzuDatabase::class.java).build()
        val dao = db.resourceDao()
        var recent: CloudRecent? = null

        suspend fun add(color: Int): Long {
            val output = ByteArrayOutputStream()
            Bitmap.createBitmap(6, 5, Bitmap.Config.ARGB_8888).apply {
                eraseColor(color)
                compress(Bitmap.CompressFormat.PNG, 100, output)
                recycle()
            }
            return ResourceImportService(context, db).import(output.toByteArray()).resourceId
        }

        suspend fun seed(color: Int, icon: Boolean): Long {
            val id = add(color)
            val group = db.categoryDao().append("收藏", if (icon) "res:$id" else null)
            db.resourceCategoryDao().addResourcesToCategoryBatch(listOf(id), group)
            return id
        }

        suspend fun sync(action: CloudAction = CloudAction.SYNC, generation: String? = null): Int {
            val gallery = CloudSync(context, db, action, generation)
            try {
                return gallery.run(origin.toURI().toString(), 101, "synthetic")
            } finally {
                recent = gallery.recent
                assertFalse(File(context.cacheDir, "cloud-transfer").exists())
            }
        }
    }

    @Test fun mergeTwoNonemptyGalleriesAndRecoverAfterPublishedCommit() = runBlocking {
        val a = Phone("A")
        val b = Phone("B")
        val previous = System.getProperty("user.home")
        System.setProperty("user.home", root.path)
        try {
            Git.init().setBare(true).setDirectory(origin).call().use { git ->
                git.repository.config.apply {
                    setBoolean("uploadpack", null, "allowFilter", true)
                    setBoolean("uploadpack", null, "allowReachableSHA1InWant", true)
                    save()
                }
            }
            val red = a.seed(Color.RED, true)
            val blue = b.seed(Color.BLUE, false)
            assertTrue(runCatching { a.sync(CloudAction.AUTOMATIC) }.exceptionOrNull() is IOException)
            assertEquals(1, a.sync())
            val upload = checkNotNull(a.recent)
            assertEquals(1, upload.uploaded)
            assertEquals(0, upload.downloaded)
            assertEquals(listOf(a.dao.getAllResourcesOrderedList().single().filename), upload.uploadFiles)
            assertEquals(upload, CloudRecent.read(upload.json()))
            val sqlite = b.db.openHelper.writableDatabase
            sqlite.execSQL("""CREATE TRIGGER fail_apply BEFORE INSERT ON lan_sync_state
                WHEN NEW.`key` GLOB 'revision:*' BEGIN SELECT RAISE(ABORT, 'test interruption'); END""")
            val failure = runCatching { b.sync() }.exceptionOrNull()
            assertTrue(failure.toString(), failure?.message?.contains("test interruption") == true)
            assertEquals(null, b.recent)
            sqlite.execSQL("DROP TRIGGER fail_apply")
            assertEquals(1, b.dao.getAllResourcesOrderedList().size)
            assertEquals(2, a.sync(CloudAction.AUTOMATIC))
            val added = a.dao.getAllResourcesOrderedList().single { it.id != red }
            assertEquals(1, a.recent?.downloaded)
            assertEquals(listOf(added.filename), a.recent?.downloadFiles)
            a.dao.replaceKeywords(red, "电脑")
            ResourceDeletion(a.db, File(a.context.filesDir, "resources")).deleteBatch(listOf(added.id), null)
            assertEquals(1, a.sync())
            assertEquals(1, a.recent?.removedCloud)
            assertEquals(1, b.sync())
            assertEquals(1, b.recent?.removedLocal)
            assertTrue(b.context.noBackupFilesDir.list().orEmpty().isEmpty())
            val row = b.dao.getAllResourcesOrderedList().single()
            assertTrue(row.id != blue)
            assertEquals("电脑", row.keywords)
            val group = b.db.categoryDao().getAllCategories().single()
            assertTrue(group.iconPath!!.startsWith("file:category_icons/"))
            assertEquals(listOf(group.id), b.db.resourceCategoryDao().getCategoryIdsByResourceId(row.id))
            val image = File(b.context.filesDir, "resources/${row.filename}")
            val original = image.readBytes()
            image.writeBytes(original.copyOf(8))
            b.db.categoryDao().rename(group.id, "常用")
            assertEquals(0, b.sync())
            assertEquals(null, b.recent)
            assertEquals(8L, image.length())
            assertEquals(row.id, b.dao.getAllResourcesOrderedList().single().id)
            assertEquals(1, a.sync())
            assertEquals("常用", a.db.categoryDao().getAllCategories().single().name)
            a.dao.replaceKeywords(red, "远端修改")
            assertEquals(1, a.sync())
            assertEquals(0, b.sync())
            assertEquals(0, b.sync())
            image.writeBytes(original)
            assertEquals(1, b.sync())
            assertEquals("远端修改", b.dao.getAllResourcesOrderedList().single().keywords)
            a.dao.replaceKeywords(red, "编辑")
            ResourceDeletion(b.db, File(b.context.filesDir, "resources")).deleteBatch(listOf(row.id), null)
            assertEquals(0, b.sync())
            assertTrue(runCatching { a.sync() }.exceptionOrNull() is IOException)
            assertEquals("编辑", a.dao.getAllResourcesOrderedList().single().keywords)
            assertEquals(0, b.sync(CloudAction.CLEAR))
            val first = runCatching { a.sync(CloudAction.AUTOMATIC) }.exceptionOrNull() as CloudResetException
            assertEquals("编辑", a.dao.getAllResourcesOrderedList().single().keywords)
            assertEquals(0, b.sync(CloudAction.CLEAR))
            assertTrue(runCatching { a.sync(CloudAction.RECONNECT, first.generation) }.exceptionOrNull() is IOException)
            val reset = runCatching { a.sync() }.exceptionOrNull() as CloudResetException
            assertEquals(1, a.sync(CloudAction.RECONNECT, reset.generation))
            val onB = runCatching { b.sync() }.exceptionOrNull() as CloudResetException
            assertEquals(reset.generation, onB.generation)
            assertEquals(1, b.sync(CloudAction.RECONNECT, onB.generation))
            assertEquals(1, b.sync())
            // Both edit different stickers offline, then exchange independent additions and removals.
            val green = a.add(Color.GREEN)
            val yellow = b.add(Color.YELLOW)
            assertEquals(2, b.sync())
            assertEquals(3, a.sync(CloudAction.AUTOMATIC))
            assertEquals(1, a.recent?.uploaded)
            assertEquals(1, a.recent?.downloaded)
            assertEquals(3, b.sync())
            a.dao.replaceKeywords(green, "绿色")
            b.dao.replaceKeywords(yellow, "黄色")
            assertEquals(3, a.sync())
            assertEquals(3, b.sync())
            assertEquals(3, a.sync())
            for (phone in listOf(a, b)) {
                assertTrue(phone.dao.getAllResourcesOrderedList().map { it.keywords }.containsAll(listOf("绿色", "黄色")))
            }
            ResourceDeletion(a.db, File(a.context.filesDir, "resources")).deleteBatch(listOf(green), null)
            ResourceDeletion(b.db, File(b.context.filesDir, "resources")).deleteBatch(listOf(yellow), null)
            a.add(Color.CYAN)
            b.add(Color.MAGENTA)
            assertEquals(3, a.sync())
            assertEquals(3, b.sync())
            val changes = checkNotNull(b.recent)
            assertEquals(listOf(1, 1, 1, 1), listOf(changes.uploaded, changes.downloaded, changes.removedCloud, changes.removedLocal))
            assertEquals(3, a.sync())
            assertEquals(a.dao.getAllResourcesOrderedList().map { it.fileMd5 }.toSet(),
                b.dao.getAllResourcesOrderedList().map { it.fileMd5 }.toSet())
            assertEquals(3, b.sync())
            assertEquals(null, b.recent)
        } finally {
            a.db.close()
            b.db.close()
            if (previous == null) System.clearProperty("user.home") else System.setProperty("user.home", previous)
            root.deleteRecursively()
        }
    }
}
