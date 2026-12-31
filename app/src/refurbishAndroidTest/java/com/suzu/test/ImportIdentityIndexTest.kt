package com.suzu.test

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.resource.GifContentIdentity
import com.suzu.test.resource.ImportIdentityIndex
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.resource.StaticSendCache
import com.suzu.test.resource.clean.ResourceCleaner
import com.suzu.test.resource.hash.ResourceHasher
import com.suzu.test.resource.importpkg.ResourcePackageImportService
import com.suzu.test.storage.CacheCleanManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ImportIdentityIndexTest {
    private lateinit var root: File
    private lateinit var context: Context
    private lateinit var images: File
    private lateinit var db: SuzuDatabase
    private lateinit var importer: ResourceImportService
    @get:Rule val migration = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(),
        SuzuDatabase::class.java, emptyList(), FrameworkSQLiteOpenHelperFactory())

    @Before fun setup() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        root = File(base.cacheDir, "identity-${UUID.randomUUID()}").apply { mkdirs() }
        context = object : ContextWrapper(base) {
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        images = File(context.filesDir, "resources")
        db = Room.inMemoryDatabaseBuilder(context, SuzuDatabase::class.java).build()
        importer = ResourceImportService(context, db)
    }

    @After fun cleanup() { db.close(); root.deleteRecursively() }

    private fun gif(color: Byte = 0): ByteArray {
        val header = "GIF89a".toByteArray() + byteArrayOf(1, 0, 1, 0, 0x80.toByte(), 0, 0, color, 0, 0, -1, -1, -1)
        val frame = byteArrayOf(0x21, 0xf9.toByte(), 4, 0, 10, 0, 0, 0,
            0x2c, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0)
        return header + frame + frame + byteArrayOf(0x3b)
    }

    private fun png(): ByteArray {
        val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
        for (y in 0 until 24) for (x in 0 until 32) bitmap.setPixel(x, y,
            0xff000000.toInt() or ((x * 7) shl 16) or ((y * 9) shl 8) or (x * y))
        return try { ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray() }
        finally { bitmap.recycle() }
    }

    @Test fun startupAndFirstGifCanOpenTheSameNewIndex() = runBlocking {
        val start = CyclicBarrier(2)
        val jobs = listOf(false, true).map { write ->
            async(Dispatchers.IO) {
                ImportIdentityIndex(context, images).use { index ->
                    start.await(5, TimeUnit.SECONDS)
                    val opened = if (write) index.writableDatabase else index.readableDatabase
                    opened.rawQuery("SELECT COUNT(*) FROM gifs", null).use {
                        assertTrue(it.moveToFirst())
                        assertEquals(0, it.getInt(0))
                    }
                }
            }
        }
        jobs.forEach { it.await() }
        val bytes = gif()
        val first = importer.importSynced(bytes, "f:${ResourceHasher.fileMd5(bytes)}")
        assertEquals(first.resourceId, importer.import(bytes + byteArrayOf(7)).existingResourceId)
    }

    @Test fun gifSuffixMatchesWithoutChangingFilesOrWireIdentity() = runBlocking {
        val bytes = gif()
        val original = importer.import(bytes)
        val row = db.resourceDao().getById(original.resourceId)!!
        val returned = bytes + byteArrayOf(7, 8, 9)
        val match = ResourceImportService(context, db).import(returned)
        assertTrue(match.isDuplicate)
        assertEquals(original.resourceId, match.resourceId)
        assertEquals("f:${ResourceHasher.fileMd5(bytes)}", match.syncKey)
        assertArrayEquals(bytes, File(images, row.filename).readBytes())
        assertFalse(importer.import(gif(20)).isDuplicate)
        assertFalse(importer.import(bytes + "GIF".toByteArray()).isDuplicate)
        val wire = importer.importSynced(returned, "f:${ResourceHasher.fileMd5(returned)}")
        assertFalse(wire.isDuplicate)
        assertEquals("f:${ResourceHasher.fileMd5(returned)}", wire.syncKey)
    }

    @Test fun preprocessedGifVariantsAndConcurrentWritersStillReuseOneFile() = runBlocking {
        val bytes = gif()
        val a = importer.prepare(bytes)
        val b = importer.prepare(bytes + byteArrayOf(42))
        val first = importer.importPrepared(a)
        assertEquals(first.resourceId, importer.importPrepared(b).resourceId)
        coroutineScope {
            val results = List(6) { n -> async(Dispatchers.IO) {
                ResourceImportService(context, db).import(bytes + byteArrayOf(n.toByte()))
            } }.map { it.await() }
            assertTrue(results.all { it.resourceId == first.resourceId && it.isDuplicate })
        }
        assertEquals(1, db.resourceDao().getAllResources().size)
        assertEquals(1, images.listFiles()!!.size)
    }

    @Test fun replacedAndDeletedGifCandidatesAreNeverReused() = runBlocking {
        val bytes = gif()
        val first = importer.import(bytes)
        val file = File(images, first.filename)
        val prepared = importer.prepare(bytes + byteArrayOf(42))
        file.writeBytes(gif(50))
        assertFalse(importer.importPrepared(prepared).isDuplicate)
        db.resourceDao().deleteById(first.resourceId)
        file.delete()
        ImportIdentityIndex(context, images).use { index ->
            assertNull(index.findGif(gif(50), db.resourceDao()))
        }
    }

    @Test fun reopeningTheDerivedIndexDoesNotDecodeUnmatchedSendsOrParseOldGifs() = runBlocking {
        val rowId = importer.import(png()).resourceId
        val row = db.resourceDao().getById(rowId)!!
        val source = File(images, row.filename)
        val sent = StaticSendCache.prepare(source, StaticSendCache.directory(context)) { gif, md5 ->
            StaticSendCache.recordIdentity(context, source, gif, md5)
        }!!
        val encoded = gif()
        importer.import(encoded)
        ImportIdentityIndex(context, images).use { it.warmGifs(db.resourceDao()); it.discoverSends(context.cacheDir, db.resourceDao()) }
        ImportIdentityIndex(context, images).use { fresh ->
            fresh.warmGifs(db.resourceDao())
            fresh.discoverSends(context.cacheDir, db.resourceDao())
            assertNull(fresh.findGif(gif(99), db.resourceDao()))
            assertTrue(fresh.sends("missing").isEmpty())
            assertEquals(0, fresh.parsedGifs)
            assertEquals(0, fresh.decodedSends)
            val pixelKey = ResourceCleaner.decodeStatic(sent.readBytes(), normalize = true)!!.use { it.md5 }
            assertEquals(1, fresh.sends(pixelKey).size)
        }
    }

    @Test fun orphanedSendFilesDoNotRescanTheLibraryForEveryNewImage() = runBlocking {
        importer.import(png())
        val orphan = File(StaticSendCache.directory(context).apply { mkdirs() }, "static_v1_${"0".repeat(32)}.gif")
        orphan.writeBytes(gif())
        ImportIdentityIndex(context, images).use { index ->
            index.discoverSends(context.cacheDir, db.resourceDao())
            assertTrue(index.visitedResources > 0)
        }
        ImportIdentityIndex(context, images).use { index ->
            index.discoverSends(context.cacheDir, db.resourceDao())
            assertEquals(0, index.visitedResources)
            assertEquals(0, index.decodedSends)
        }
    }

    @Test fun migrationKeepsLibraryAndUsesCoveringDimensionAndPixelIndexes() {
        val name = "identity-migration-${UUID.randomUUID()}"
        try {
            migration.createDatabase(name, 5).use { old ->
                old.execSQL("""INSERT INTO resources(id,filename,format,is_animated,sync_key,pixel_md5,file_md5,
                    width,height,byte_size,quality_score,use_count,created_at,keywords,sort_order)
                    VALUES(9,'old.png','PNG',0,'old-key','pixel','md5',320,320,99,0,3,100,'标签',7)""")
                old.execSQL("INSERT INTO lan_sync_state VALUES('android.library-refurbish.wire:9','original')")
            }
            migration.runMigrationsAndValidate(name, 6, true, SuzuDatabase.MIGRATION_5_6).use { upgraded ->
                upgraded.query("SELECT sync_key, keywords, use_count, sort_order FROM resources WHERE id=9").use {
                    assertTrue(it.moveToFirst()); assertEquals("old-key", it.getString(0)); assertEquals("标签", it.getString(1))
                    assertEquals(3, it.getInt(2)); assertEquals(7, it.getInt(3))
                }
                fun plan(sql: String) = upgraded.query("EXPLAIN QUERY PLAN $sql").use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(3)) }.joinToString("\n")
                }
                assertTrue(plan("SELECT EXISTS(SELECT 1 FROM resources WHERE width=320 AND height=320)")
                    .contains("index_resources_width_height"))
                val query = plan("""SELECT r.* FROM resources r WHERE r.pixel_md5='pixel'
                    AND EXISTS(SELECT 1 FROM lan_sync_state s WHERE s.key='android.library-refurbish.wire:' || r.id)
                    ORDER BY r.id LIMIT 1""")
                assertTrue(query, query.contains("index_resources_pixel_md5"))
                assertFalse(query, query.contains("SCAN s"))
            }
        } finally { InstrumentationRegistry.getInstrumentation().targetContext.deleteDatabase(name) }
    }

    @Test fun zipPipelinePreservesOrderAndKeywordsAndAvoidsNewImagePreviewCopies() = runBlocking {
        val zip = File(root, "test.zip")
        val bytes = png()
        val resources = JSONArray()
        ZipOutputStream(zip.outputStream()).use { out ->
            fun entry(name: String, value: ByteArray) { out.putNextEntry(ZipEntry(name)); out.write(value); out.closeEntry() }
            entry("manifest.json", JSONObject().put("format_version", 1).put("preserves_order", true).toString().toByteArray())
            repeat(40) { i ->
                val path = "assets/$i.png"
                entry(path, bytes)
                resources.put(JSONObject().put("asset_path", path).put("sync_key", "ignored-$i")
                    .put("display_name", "$i.png").put("keywords", JSONArray().put("tag$i")))
            }
            entry("catalog.json", JSONObject().put("resources", resources).put("categories", JSONArray()).toString().toByteArray())
        }
        val result = ResourcePackageImportService(context, db, importer).importFromZip(Uri.fromFile(zip)) { _, _, _ -> }
        assertEquals(1, result.summary.successCount)
        assertEquals(39, result.summary.duplicateCount)
        assertEquals(0, result.summary.failCount)
        val row = db.resourceDao().getAllResources().single()
        assertEquals(40, row.keywords.split(' ').size)
        assertEquals(File(images, row.filename).absolutePath, result.records.first().previewFilePath)
        assertEquals(39, File(context.cacheDir, "import_previews").listFiles()!!.size)
        CacheCleanManager.cleanImportPreviewFiles(context, result.records.map { it.previewFilePath })
        assertTrue(File(images, row.filename).isFile)
    }
}
