package com.suzu.test

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.View
import android.view.inputmethod.BaseInputConnection
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.ime.ImageItem
import com.suzu.test.ime.config.KeyboardConfig
import com.suzu.test.ime.diag.ImageSendDiagnostics
import com.suzu.test.ime.sender.ImageSender
import com.suzu.test.resource.ImportIdentityIndex
import com.suzu.test.resource.similar.SimilarityScanner
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.resource.StaticSendCache
import com.suzu.test.resource.clean.ResourceCleaner
import com.suzu.test.resource.hash.ResourceHasher
import com.suzu.test.storage.CacheCleanManager
import com.suzu.test.ui.library.ResourceShareHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class SendRoundtripTest {
    private lateinit var root: File
    private lateinit var context: Context
    private lateinit var db: SuzuDatabase
    private lateinit var images: File
    private lateinit var send: File
    private lateinit var importer: ResourceImportService

    @Before fun setup() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        // FileProvider caches its roots by authority, not by ContextWrapper.
        FileProvider.getUriForFile(base, BuildConfig.FILE_PROVIDER_AUTHORITY, File(base.cacheDir, "send/roundtrip-probe.gif"))
        root = File(base.cacheDir, "send/roundtrip-${UUID.randomUUID()}").apply { mkdirs() }
        context = object : ContextWrapper(base) {
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        images = File(context.filesDir, "resources")
        send = StaticSendCache.directory(context)
        db = Room.inMemoryDatabaseBuilder(context, SuzuDatabase::class.java).build()
        importer = ResourceImportService(context, db)
    }

    @After fun teardown() { db.close(); root.deleteRecursively() }

    private suspend fun legacy(bytes: ByteArray): ResourceEntity {
        val key = ResourceCleaner.decodeStatic(bytes)!!.use { "p:${it.md5}" }
        val result = importer.importSynced(bytes, key)
        return db.resourceDao().getById(result.resourceId)!!
    }

    private fun share(row: ResourceEntity): File {
        val intent = ResourceShareHelper.prepareShareIntent(context, row, true)
        assertEquals("image/gif", intent.type)
        val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val file = StaticSendCache.path(File(images, row.filename), row.fileMd5, send)
        assertArrayEquals(bytes, file.readBytes())
        return file
    }

    @Test fun oldLibrarySendReturnsKeepOriginalsAndIdentities() = runBlocking {
        for (mode in listOf("two-colors", "gradient", "alpha", "hidden-rgb", "oversized")) {
            val row = legacy(png(mode))
            val original = File(images, row.filename).readBytes()
            val sent = share(row).readBytes()
            val downloaded = sent.copyOf(sent.size - 1) + byteArrayOf(0x21, 0xfe.toByte(), 3, 65, 66, 67, 0, 0x3b)
            // A new service must recognize sends produced in an earlier session.
            val fresh = ResourceImportService(context, db)
            val result = fresh.import(downloaded)
            assertTrue(mode, result.isDuplicate)
            assertEquals(row.id, result.resourceId)
            val decoded = BitmapFactory.decodeByteArray(downloaded, 0, downloaded.size)!!
            val pngReturn = try { encode(decoded) } finally { decoded.recycle() }
            assertEquals(row.id, fresh.import(pngReturn).resourceId)
            assertArrayEquals(original, File(images, row.filename).readBytes())
            assertEquals(row, db.resourceDao().getById(row.id)!!.copy(
                useCount = row.useCount, lastUsedAt = row.lastUsedAt, sortOrder = row.sortOrder))
        }
        assertEquals(5, db.resourceDao().getAllResources().size)
    }

    @Test fun imeAndLibraryShareUseTheSameRetainedCache() = runBlocking {
        val row = legacy(png("gradient"))
        val shared = share(row)
        val sender = ImageSender(context)
        try {
            val method = ImageSender::class.java.getDeclaredMethod("prepareValidatedUri", ImageItem::class.java,
                String::class.java, String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType)
            method.isAccessible = true
            val prepared = method.invoke(sender, ImageItem.SuzuResource(row.id, File(images, row.filename),
                row.format, false, row.filename, "image/png"), context.packageName, context.packageName, "roundtrip-test", false, false)
            val file = prepared.javaClass.getDeclaredField("file").apply { isAccessible = true }.get(prepared) as File
            val cleanup = prepared.javaClass.getDeclaredField("deleteFileOnCleanup").apply { isAccessible = true }.getBoolean(prepared)
            assertEquals(shared, file)
            assertFalse(cleanup)
            assertEquals(row.id, importer.import(file.readBytes()).resourceId)
        } finally { sender.destroy() }
    }

    @Test fun oldRecipientExpiryDoesNotMarkNewSendOfSameFileAsRevoked() {
        val file = File(root, "shared.gif")
        fun sent(pkg: String, source: File) =
            ImageSendDiagnostics.newRecord(pkg, pkg, source, "test", source).also(ImageSendDiagnostics::add)
        val old = sent("first.app", file)
        repeat(10) { sent("other.app", File(root, "$it.gif")) }
        val current = sent("second.app", file)
        assertNull(ImageSendDiagnostics.recordForEvent(old.eventId))
        fun expire(id: String) = ImageSendDiagnostics.recordCleanup(
            id, null, file, "grant expired", true, 100, "REVOKE_SUCCESS")
        expire(old.eventId)
        assertTrue(current.revokeOrDelete.isEmpty())
        expire(current.eventId)
        assertTrue(current.revokeOrDelete.contains("REVOKE_SUCCESS"))
    }

    @Test fun renewedGrantSurvivesFirstExpiry() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().context.packageName
        val row = legacy(png("gradient"))
        val item = ImageItem.SuzuResource(row.id, File(images, row.filename), row.format, false, row.filename, "image/png")
        val delivered = java.util.concurrent.LinkedBlockingQueue<Uri>()
        val local = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                delivered.add(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!)
            }
        }
        fun send(): Uri {
            val sender = ImageSender(local)
            try {
                sender.executeDirectShare(item, target) {}
                return delivered.poll(8, TimeUnit.SECONDS)!!
            } finally { sender.destroy() }
        }
        val uri = send()
        val uid = context.packageManager.getPackageUid(target, 0)
        fun granted() = context.checkUriPermission(uri, -1, uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0
        assertTrue(granted())
        kotlinx.coroutines.delay(8000)
        assertEquals(uri, send())
        kotlinx.coroutines.delay(55000)
        assertTrue("first timer revoked the later grant", granted())
        kotlinx.coroutines.delay(8000)
        assertFalse(granted())
    }

    @Test fun acceptedCommandCannotForwardAfterSenderIsDestroyed() =
        checkUnreadCommand(destroyOnSuccess = true, expectedLaunches = 0)

    @Test fun unreadCommandForwardsOnlyOnceAndCountsUsageOnce() =
        checkUnreadCommand(destroyOnSuccess = false, expectedLaunches = 1)

    private fun checkUnreadCommand(destroyOnSuccess: Boolean, expectedLaunches: Int) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.context.packageName
        val launches = AtomicInteger()
        val callbacks = AtomicInteger()
        val done = CountDownLatch(1)
        val sender = ImageSender(object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                assertEquals(Intent.ACTION_SEND, intent.action)
                assertEquals(target, intent.`package`)
                launches.incrementAndGet()
            }
        })
        val previous = KeyboardConfig.isSendFailureForwardEnabled(context)
        KeyboardConfig.setSendFailureForwardEnabled(context, true)
        try {
            val row = legacy(png("gradient"))
            val item = ImageItem.SuzuResource(row.id, File(images, row.filename), row.format, false, row.filename, "image/png")
            sender.executeH1b(item, target, icProvider = {
                object : BaseInputConnection(View(context), false) {
                    override fun performPrivateCommand(action: String?, data: android.os.Bundle?): Boolean {
                        assertEquals("com.sogou.inputmethod.exp.commit", action)
                        assertEquals(BuildConfig.FILE_PROVIDER_AUTHORITY,
                            data?.getParcelable<Uri>("EXP_PATH_URI")?.authority)
                        return true
                    }
                }
            }) {
                callbacks.incrementAndGet()
                if (destroyOnSuccess) sender.destroy()
                done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            val sampled = CountDownLatch(1)
            android.os.Handler(context.mainLooper).postDelayed({ sampled.countDown() }, 5500)
            assertTrue(sampled.await(10, TimeUnit.SECONDS))
            assertEquals(1, callbacks.get())
            assertEquals(expectedLaunches, launches.get())
        } finally {
            sender.destroy()
            KeyboardConfig.setSendFailureForwardEnabled(context, previous)
        }
    }

    @Test fun onePixelDifferenceIsNotMerged() = runBlocking {
        val row = legacy(png("gradient"))
        val sent = share(row).readBytes()
        val decoded = ResourceHasher.decodeRgba(sent)!!
        val pixels = ByteBuffer.allocate(decoded.width * decoded.height * 4)
        decoded.copyPixelsToBuffer(pixels)
        pixels.array()[0] = (pixels.array()[0].toInt() xor 1).toByte()
        val changed = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
        changed.setPremultiplied(false)
        changed.copyPixelsFromBuffer(ByteBuffer.wrap(pixels.array()))
        val bytes = try { encode(changed) } finally { changed.recycle(); decoded.recycle() }
        assertFalse(importer.import(bytes).isDuplicate)
        assertEquals(2, db.resourceDao().getAllResources().size)
    }

    @Test fun ambiguousLossyOutputsAreNotMerged() = runBlocking {
        val first = legacy(png("alpha-a"))
        val second = legacy(png("alpha-b"))
        val a = share(first).readBytes()
        val b = share(second).readBytes()
        assertTrue(ResourceCleaner.decodeStatic(a)!!.use { left ->
            ResourceCleaner.decodeStatic(b)!!.use { left.matches(it) }
        })
        assertFalse(importer.import(a).isDuplicate)
        assertEquals(3, db.resourceDao().getAllResources().size)
    }

    @Test fun replacedSourceInvalidatesEvenAnAlreadyPreparedMatch() = runBlocking {
        val row = legacy(png("gradient"))
        val sent = share(row).readBytes()
        val prepared = importer.prepare(sent)
        assertNotNull(prepared.sentMatch)
        File(images, row.filename).writeBytes(png("replacement"))
        assertFalse(importer.importPrepared(prepared).isDuplicate)
        assertEquals(2, db.resourceDao().getAllResources().size)
    }

    @Test fun clearedCacheAndDeletedOriginalDoNotInventMatches() = runBlocking {
        val row = legacy(png("gradient"))
        val sentFile = share(row)
        val sent = sentFile.readBytes()
        val prepared = importer.prepare(sent)
        assertNotNull(prepared.sentMatch)
        sentFile.delete()
        assertFalse(importer.importPrepared(prepared).isDuplicate)
        val other = legacy(png("hidden-rgb"))
        val otherSent = share(other).readBytes()
        val beforeDelete = importer.prepare(otherSent)
        db.resourceDao().deleteById(other.id)
        File(images, other.filename).delete()
        assertFalse(importer.importPrepared(beforeDelete).isDuplicate)
    }

    @Test fun incomingSyncAssetsKeepTheirWireIdentity() = runBlocking {
        val row = legacy(png("gradient"))
        val sent = share(row).readBytes()
        val expected = "f:${ResourceHasher.fileMd5(sent)}"
        val wire = importer.importSynced(sent, expected)
        assertFalse(wire.isDuplicate)
        assertEquals(expected, wire.syncKey)
        assertEquals(row.syncKey, db.resourceDao().getById(row.id)!!.syncKey)
    }

    @Test fun packageImportsDoNotUseLocalSendAliases() = runBlocking {
        val row = legacy(png("gradient"))
        val sent = share(row).readBytes()
        val imported = importer.importFromOrderedPackage(sent)
        assertFalse(imported.isDuplicate)
        assertNotEquals(row.syncKey, imported.syncKey)
        assertEquals(imported.resourceId, importer.importFromPackage(sent).resourceId)
    }

    @Test fun reusableCacheSurvivesTemporarySendExpiry() = runBlocking {
        val row = legacy(png("gradient"))
        val file = share(row)
        val sent = file.readBytes()
        assertTrue(file.setLastModified(System.currentTimeMillis() - 60 * 60 * 1000))
        CacheCleanManager.cleanExpired(context)
        assertTrue(file.exists())
        assertEquals(row.id, importer.import(sent).resourceId)
    }

    @Test fun temporaryCleanupRespectsActiveFilesAndUnrelatedDirectories() = runBlocking {
        fun fixture(path: String, old: Boolean = true) = File(context.cacheDir, path).apply {
            parentFile!!.mkdirs()
            writeText("1234")
            if (old) assertTrue(setLastModified(System.currentTimeMillis() - 172800000L))
        }
        val expired = listOf("send", "send/overlay-work", "send/overlay-attempts", "send/wechat-probe")
            .map { fixture("$it/send_image.png") }
        val abandoned = listOf("import_tmp_1.zip", "suzu-lan-123.zip", "picker_results/a.txt",
            "import_previews/a.png").map { fixture(it) }
        val keep = listOf(fixture("send/other/a.png"), fixture("send/send_active.gif", false),
            fixture("import_tmp_2.zip", false), fixture("import_previews/b.png", false), fixture("unrelated.zip"))
        val result = CacheCleanManager.cleanExpired(context)
        assertEquals(16L, result.freedBytes)
        assertTrue(expired.none { it.exists() })
        CacheCleanManager.cleanAbandonedImports(context)
        assertTrue(abandoned.none { it.exists() })
        assertTrue(keep.all { it.exists() })
    }

    @Test fun startupPrunesDeletedResourcesButPreservesOldSendMatches() = runBlocking {
        val row = legacy(png("gradient"))
        val deleted = legacy(png("alpha"))
        val live = share(row)
        val orphan = share(deleted)
        val oldShare = live.copyTo(File(context.cacheDir, "send/share_${row.fileMd5}.gif"))
        val partial = File.createTempFile(".static-send-", ".part", send)
        val recent = live.copyTo(File(send, "static_v1_${"f".repeat(32)}.gif"))
        for (file in listOf(live, orphan, oldShare, partial)) {
            assertTrue(file.setLastModified(System.currentTimeMillis() - 172800000L))
        }
        assertEquals(2, SimilarityScanner.scan(context, listOf(row, deleted)) { }.items.size)
        db.resourceDao().deleteById(deleted.id)
        File(images, deleted.filename).delete()
        CacheCleanManager.cleanExpired(context)
        ImportIdentityIndex(context, images).use { index ->
            CacheCleanManager.maintainLibrary(context, index, db.resourceDao())
            index.discoverSends(context.cacheDir, db.resourceDao(), pruneMissing = true)
        }
        assertFalse(orphan.exists())
        assertFalse(partial.exists())
        assertTrue(recent.exists() && live.exists() && oldShare.exists())
        SQLiteDatabase.openDatabase(File(context.cacheDir, "similarity-v1.db").path, null,
            SQLiteDatabase.OPEN_READONLY).use { sql ->
            sql.rawQuery("SELECT resource_id FROM fingerprints", null).use {
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                assertEquals(row.id, it.getLong(0))
            }
        }
        assertTrue(recent.setLastModified(System.currentTimeMillis() - 172800000L))
        val fresh = File(context.cacheDir, "send/send_active.png").apply { writeText("active") }
        CacheCleanManager.cleanAll(context, db.resourceDao())
        assertFalse(recent.exists())
        assertTrue(fresh.exists())
        assertTrue(live.exists() && oldShare.exists())
        assertEquals(row.id, importer.import(live.readBytes()).resourceId)
    }

    @Test fun legacyHashFixturesAreUnchanged() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val keys = listOf("92b93896345dc57b4b461983afe3ac48", "d5499ed1398cc8cc2f346db3cce16da6", "426cac601783a517be01ee830c5e940c")
        val files = listOf("20260702121038188211.png", "20260702121038215660.png", "20260702121038248736.png")
        files.zip(keys).forEach { (file, key) ->
            val bytes = assets.open("hashtest/$file").use { it.readBytes() }
            ResourceCleaner.decodeStatic(bytes)!!.use { assertEquals(key, it.md5) }
        }
    }

    @Test fun parallelReturnsReuseOneOriginal() = runBlocking {
        val row = legacy(png("gradient"))
        val sent = share(row).readBytes()
        coroutineScope {
            val results = List(8) { async(Dispatchers.IO) { importer.import(sent) } }.map { it.await() }
            assertTrue(results.all { it.isDuplicate && it.resourceId == row.id })
        }
        assertEquals(1, db.resourceDao().getAllResources().size)
    }

    @Test fun oldDigestBoundShareCacheStillWorks() = runBlocking {
        val row = legacy(png("gradient"))
        val sentFile = share(row)
        val oldCache = File(File(context.cacheDir, "send").apply { mkdirs() }, "share_${row.fileMd5}.gif")
        assertTrue(sentFile.renameTo(oldCache))
        assertEquals(row.id, importer.import(oldCache.readBytes()).resourceId)
    }

    private fun png(mode: String): ByteArray {
        val width = if (mode == "oversized") 900 else 48
        val height = if (mode == "oversized") 500 else 32
        val pixels = ByteArray(width * height * 4)
        for (i in 0 until width * height) {
            val offset = i * 4
            pixels[offset] = (i * 13).toByte()
            pixels[offset + 1] = (i * 7 / width).toByte()
            pixels[offset + 2] = (i / 3).toByte()
            pixels[offset + 3] = 255.toByte()
            when (mode) {
                "two-colors" -> { pixels[offset] = if (i % 2 == 0) 0 else 255.toByte(); pixels[offset + 1] = 0; pixels[offset + 2] = 0 }
                "alpha" -> pixels[offset + 3] = (i % 256).toByte()
                "hidden-rgb" -> pixels[offset + 3] = if (i % 3 == 0) 0 else 255.toByte()
                "alpha-a", "alpha-b" -> {
                    pixels[offset] = 255.toByte(); pixels[offset + 1] = 0; pixels[offset + 2] = 0
                    pixels[offset + 3] = if (mode == "alpha-a") 140.toByte() else 200.toByte()
                }
                "replacement" -> { pixels[offset] = 0; pixels[offset + 1] = 255.toByte(); pixels[offset + 2] = 0 }
            }
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPremultiplied(false)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
        return try { encode(bitmap) } finally { bitmap.recycle() }
    }

    private fun encode(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().also {
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
    }.toByteArray()
}
