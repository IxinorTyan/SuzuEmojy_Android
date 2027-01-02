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
import com.suzu.test.resource.sync.CloudGallery
import com.suzu.test.resource.sync.CloudAction
import com.suzu.test.resource.sync.CloudDeleteException
import com.suzu.test.resource.sync.CloudPending
import com.suzu.test.resource.sync.CloudSelectionException
import com.suzu.test.resource.sync.CloudStaleException
import com.suzu.test.resource.sync.massDeletion
import com.suzu.test.resource.sync.CloudRecent
import com.suzu.test.resource.sync.CloudResetException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.revwalk.RevWalk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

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
        var pending = emptyList<CloudPending>()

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

        suspend fun sync(action: CloudAction = CloudAction.SYNC, generation: String? = null, resolve: CloudPending? = null,
                         keep: Boolean = false, approval: String? = null, race: (() -> Unit)? = null): Int {
            val gallery = CloudSync(context, db, action, generation, resolve, keep, approval) { message, done, total ->
                if (message == "正在打包图片" && done == total) race?.invoke()
            }
            try {
                return gallery.run(origin.toURI().toString(), 101, "synthetic").also { pending = gallery.pending }
            } finally {
                recent = gallery.recent
                assertFalse(File(context.cacheDir, "cloud-transfer").exists())
            }
        }
    }

    @Test fun deletionThresholds() {
        assertFalse(massDeletion(0, 0))
        assertFalse(massDeletion(1, 20))
        assertTrue(massDeletion(2, 2))
        assertFalse(massDeletion(9, 10))
        assertFalse(massDeletion(29, 100))
        assertTrue(massDeletion(30, 100))
        assertFalse(massDeletion(99, 1800))
        assertTrue(massDeletion(100, 1800))
    }

    @Test fun browseByVisibleKeysWithoutWritingToEitherGallery() = runBlocking {
        val source = Phone("source")
        val viewer = Phone("viewer")
        val previous = System.getProperty("user.home")
        System.setProperty("user.home", root.path)
        try {
            initOrigin()
            val sync = CloudSync(viewer.context, viewer.db)
            val remote = origin.toURI().toString()
            assertTrue(sync.browseGit(remote, "synthetic").library.resources.isEmpty())
            val red = source.seed(Color.RED, true)
            source.dao.replaceKeywords(red, "云端")
            source.add(Color.BLUE)
            source.add(Color.GREEN)
            source.sync()
            viewer.add(Color.RED)
            val localRows = viewer.dao.getAllResourcesOrderedList()
            val local = localRows.single()
            val view = sync.browseGit(remote, "synthetic")
            val keys = view.library.resources.map { it.key }
            assertEquals(source.dao.getAllResourcesOrderedList().map { it.syncKey }, keys)
            assertEquals(listOf("云端"), view.library.resources.single { it.key == local.syncKey }.keywords)
            assertEquals("收藏", view.library.categories.single().name)
            assertEquals(mapOf(local.syncKey to File(viewer.context.filesDir, "resources/${local.filename}")),
                view.local(keys))
            assertFalse(view.isGif(local.syncKey))
            assertFalse(File(viewer.context.cacheDir, "cloud-transfer").exists())
            val requested = keys - local.syncKey
            val batch = view.load(requested, 3)
            assertEquals(requested.toSet(), batch.keys)
            assertTrue(batch.values.all { it.width <= 3 })
            val large = view.load(requested.take(1), 256)
            assertEquals(6, large.values.single().width)
            val hash = com.suzu.test.resource.PackageIcons.sha256(File(viewer.context.filesDir, "resources/${local.filename}").readBytes())
            val onlyLocal = CloudGallery(viewer.context, viewer.db, view.library, mapOf(local.syncKey to "$hash.png")) { _, _ ->
                error("Matched local image should not require a download")
            }
            assertEquals(Color.RED, onlyLocal.load(listOf(local.syncKey), 128).values.single().getPixel(0, 0))
            val bytes = File(viewer.context.filesDir, "resources/${local.filename}").readBytes()
            val names = (0..7).associate { index ->
                val data = bytes + index.toByte()
                val suffix = if (index == 7) ".gif" else ".png"
                index.toString() to com.suzu.test.resource.PackageIcons.sha256(data) + suffix
            }
            val active = AtomicInteger()
            val full = CompletableDeferred<Unit>()
            val visible = CompletableDeferred<Unit>()
            val tiles = CloudGallery(viewer.context, viewer.db, view.library, names) { paths, write ->
                val path = paths.single()
                val index = names.entries.single { path.endsWith(it.value) }.key.toInt()
                val count = active.incrementAndGet()
                assertTrue(count <= 4)
                if (count == 4) full.complete(Unit)
                try {
                    full.await()
                    if (index == 0) visible.await()
                    if (index == 7) throw IOException("missing image")
                    val body = if (index == 6) bytes else bytes + index.toByte()
                    write(path, body.inputStream())
                } finally {
                    active.decrementAndGet()
                }
            }
            assertTrue(tiles.isGif("7"))
            val shown = mutableListOf<String>()
            withTimeout(5000) {
                tiles.loadVisible(names.keys.toList(), 128) { key, _ ->
                    shown.add(key)
                    visible.complete(Unit)
                }
            }
            assertTrue(shown.first() != "0")
            assertEquals((0..5).map { it.toString() }.toSet(), shown.toSet())
            val gif = android.util.Base64.decode(CloudGalleryUiTest.ANIMATED, 0)
            val filename = com.suzu.test.resource.PackageIcons.sha256(gif) + ".gif"
            val id = ResourceImportService(source.context, source.db).import(gif).resourceId
            val gifKey = source.dao.getById(id)!!.syncKey
            fun preview(phone: Phone) = CloudGallery(phone.context, phone.db, view.library, mapOf(gifKey to filename)) { paths, write ->
                assertSame(viewer, phone)
                write(paths.single(), gif.inputStream())
            }
            for (phone in listOf(source, viewer)) {
                assertArrayEquals(gif, preview(phone).gif(gifKey))
            }
            assertEquals(localRows, viewer.dao.getAllResourcesOrderedList())
            assertEquals(null, viewer.db.lanSyncStateDao().read("device"))
            assertTrue(viewer.context.cacheDir.list().orEmpty().isEmpty())
            assertTrue(viewer.context.noBackupFilesDir.list().orEmpty().isEmpty())
        } finally {
            source.db.close()
            viewer.db.close()
            if (previous == null) System.clearProperty("user.home") else System.setProperty("user.home", previous)
            root.deleteRecursively()
        }
    }

    private fun initOrigin() {
        Git.init().setBare(true).setDirectory(origin).call().use { git ->
            git.repository.config.apply {
                setBoolean("uploadpack", null, "allowFilter", true)
                setBoolean("uploadpack", null, "allowReachableSHA1InWant", true)
                save()
            }
        }
    }

    // Replace the Git head between snapshot and push without changing any object in its tree.
    private fun advanceHead() {
        Git.open(origin).use { git ->
            val repo = git.repository
            val branch = "refs/heads/suzu-sync-v1"
            val prior = RevWalk(repo).use { it.parseCommit(repo.resolve(branch)) }
            val actor = PersonIdent("Test", "test@example.org")
            val next = repo.newObjectInserter().use { out ->
                val commit = CommitBuilder().apply {
                    setTreeId(prior.tree)
                    setParentId(prior)
                    author = actor
                    committer = actor
                    message = "concurrent publication"
                }
                out.insert(commit).also { out.flush() }
            }
            val update = repo.updateRef(branch)
            update.setNewObjectId(next)
            assertEquals(RefUpdate.Result.FAST_FORWARD, update.update())
        }
    }

    @Test fun mergeTwoNonemptyGalleriesAndRecoverAfterPublishedCommit() = runBlocking {
        val a = Phone("A")
        val b = Phone("B")
        val previous = System.getProperty("user.home")
        System.setProperty("user.home", root.path)
        try {
            initOrigin()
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
            // B has no completed checkpoint: first publication recovery is manual.
            val replace = runCatching { b.sync() }.exceptionOrNull() as CloudDeleteException
            assertEquals(1, replace.localCount)
            assertEquals(blue, b.dao.getAllResourcesOrderedList().single().id)
            assertEquals(1, b.sync(approval = replace.stamp))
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
            val review = runCatching { b.sync() }.exceptionOrNull() as CloudDeleteException
            assertEquals(1, review.cloudCount)
            a.dao.replaceKeywords(red, "又一次编辑")
            assertEquals(1, a.sync())
            assertEquals(0, b.sync(approval = review.stamp))
            val cloudChoice = b.pending.single()
            assertEquals(null, cloudChoice.localFile)
            assertEquals(listOf("又一次编辑"), cloudChoice.keywords)
            val confirm = runCatching { b.sync(resolve = cloudChoice) }.exceptionOrNull() as CloudDeleteException
            assertEquals(0, b.sync(resolve = cloudChoice, approval = confirm.stamp))
            a.dao.replaceKeywords(red, "编辑")
            assertEquals(1, a.sync())
            val choice = a.pending.single()
            assertEquals(choice, CloudPending.read(choice.json()))
            assertEquals(null, a.recent)
            assertEquals(1, a.sync())
            assertEquals(choice, a.pending.single())
            a.dao.replaceKeywords(red, "改动")
            assertTrue(runCatching { a.sync(resolve = choice, keep = true) }.exceptionOrNull() is CloudSelectionException)
            a.dao.replaceKeywords(red, "编辑")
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

            // A local edit is held across restart while an independent addition still uploads.
            val remoteRed = b.dao.getAllResourcesOrderedList().single { it.keywords == "编辑" }
            ResourceDeletion(b.db, File(b.context.filesDir, "resources")).deleteBatch(listOf(remoteRed.id), null)
            assertEquals(2, b.sync())
            a.dao.replaceKeywords(red, "保留")
            a.add(Color.GRAY)
            assertEquals(4, a.sync())
            val localChoice = a.pending.single()
            assertEquals(1, a.recent?.uploaded)
            assertEquals(0, a.recent?.removedLocal)
            assertEquals(3, b.sync())
            assertEquals(4, a.sync())
            assertEquals(4, a.sync(resolve = localChoice, keep = true))
            assertEquals(4, b.sync())
            val restored = b.dao.getAllResourcesOrderedList().single { it.keywords == "保留" }
            b.dao.replaceKeywords(restored.id, "来自云端")
            assertEquals(4, b.sync())
            ResourceDeletion(a.db, File(a.context.filesDir, "resources")).deleteBatch(listOf(red), null)
            assertEquals(3, a.sync())
            assertEquals(null, a.pending.single().localFile)
            assertEquals(4, a.sync(resolve = a.pending.single(), keep = true))
            val back = a.dao.getAllResourcesOrderedList().single { it.keywords == "来自云端" }
            a.dao.replaceKeywords(back.id, "应删除")
            ResourceDeletion(b.db, File(b.context.filesDir, "resources")).deleteBatch(listOf(restored.id), null)
            assertEquals(3, b.sync())
            assertEquals(4, a.sync())
            assertEquals(3, a.sync(resolve = a.pending.single()))
            assertEquals(1, a.recent?.removedLocal)

            var attempts = 0
            a.add(Color.WHITE)
            assertEquals(4, a.sync { if (++attempts == 1) advanceHead() })
            assertEquals(2, attempts)
            attempts = 0
            a.add(Color.BLACK)
            val stale = runCatching { a.sync { attempts++; advanceHead() } }.exceptionOrNull()
            assertTrue(stale.toString(), stale is CloudStaleException)
            assertEquals(2, attempts)
            assertEquals(5, a.sync())
            assertEquals(5, b.sync())
            val ids = a.dao.getAllResourcesOrderedList().map { it.id }
            ResourceDeletion(a.db, File(a.context.filesDir, "resources")).deleteBatch(ids, null)
            a.add(Color.DKGRAY)
            val batch = runCatching { a.sync() }.exceptionOrNull() as CloudDeleteException
            assertEquals(5, batch.cloudCount)
            b.db.categoryDao().rename(b.db.categoryDao().getAllCategories().single().id, "归档")
            assertEquals(5, b.sync())
            // A new cloud version must not reuse the original approval.
            val newer = runCatching { a.sync(approval = batch.stamp) }.exceptionOrNull() as CloudDeleteException
            assertTrue(batch.stamp != newer.stamp)
            assertEquals(1, a.sync(approval = newer.stamp))
        } finally {
            a.db.close()
            b.db.close()
            if (previous == null) System.clearProperty("user.home") else System.setProperty("user.home", previous)
            root.deleteRecursively()
        }
    }
}
