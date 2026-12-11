package com.suzu.test

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Process
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.resource.ImportIdentityIndex
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.resource.StaticSendCache
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/** Run writeFixture and readFixture in separate instrumentation invocations. */
@RunWith(AndroidJUnit4::class)
class ImportIndexRestartTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(base.cacheDir, "import-index-restart-v1")
    private val context = object : ContextWrapper(base) {
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
    }
    private val images get() = File(context.filesDir, "resources")
    private fun database() = Room.databaseBuilder(context, SuzuDatabase::class.java,
        File(root, "library.db").absolutePath).build()

    private suspend fun withDatabase(action: suspend (SuzuDatabase) -> Unit) {
        val db = database()
        try { action(db) } finally { db.close() }
    }

    @Test fun writeFixture() = runBlocking {
        if (InstrumentationRegistry.getArguments().getString("restartPhase") != "write") return@runBlocking
        root.mkdirs()
        withDatabase { db ->
            val importer = ResourceImportService(context, db)
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(0xff4382ab.toInt())
            val png = try { ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray() }
            finally { bitmap.recycle() }
            val imported = importer.import(png)
            val source = File(images, imported.filename)
            StaticSendCache.prepare(source, StaticSendCache.directory(context)) { gif, md5 ->
                StaticSendCache.recordIdentity(context, source, gif, md5)
            }
            val gif = java.util.Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7")
            importer.importSynced(gif, "f:${com.suzu.test.resource.hash.ResourceHasher.fileMd5(gif)}")
            ImportIdentityIndex(context, images).use { it.warmGifs(db.resourceDao()) }
            context.getSharedPreferences("restart", Context.MODE_PRIVATE).edit().putInt("writerPid", Process.myPid()).commit()
            // ContextWrapper's preferences delegate to the application; they outlive this process.
        }
    }

    @Test fun readFixture() = runBlocking {
        if (InstrumentationRegistry.getArguments().getString("restartPhase") != "read") return@runBlocking
        try {
            assertNotEquals(context.getSharedPreferences("restart", Context.MODE_PRIVATE).getInt("writerPid", -1), Process.myPid())
            withDatabase { db ->
                ImportIdentityIndex(context, images).use { index ->
                    index.warmGifs(db.resourceDao())
                    index.discoverSends(context.cacheDir, db.resourceDao())
                    assertEquals(0, index.parsedGifs)
                    assertEquals(0, index.decodedSends)
                }
                val row = db.resourceDao().getAllResources().single { !it.isAnimated }
                val gif = StaticSendCache.path(File(images, row.filename), row.fileMd5, StaticSendCache.directory(context))
                assertEquals(row.id, ResourceImportService(context, db).import(gif.readBytes()).resourceId)
            }
        } finally { root.deleteRecursively() }
    }
}
