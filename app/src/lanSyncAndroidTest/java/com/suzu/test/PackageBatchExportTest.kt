package com.suzu.test

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.db.entity.ResourceCategoryEntity
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.ui.export.ExportActivity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

@RunWith(AndroidJUnit4::class)
class PackageBatchExportTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val automation get() = runner.uiAutomation

    @Test fun fourSelectionsCreateFourIndependentPacksInOneDirectory() {
        val suffix = UUID.randomUUID().toString().take(6)
        val names = ('B'..'E').map { "$it-$suffix" }
        val folder = "SuzuBatch-$suffix"
        val path = "/sdcard/Documents/$folder"
        val png = File(runner.targetContext.filesDir, "resources/batch-$suffix.png")
        png.parentFile!!.mkdirs()
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        png.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val md5 = MessageDigest.getInstance("MD5").digest(png.readBytes()).joinToString("") { "%02x".format(it) }
        val pixelMd5 = "f1d3ff8443297732862df21dc4e57262"
        val db = DatabaseProvider.getDatabase(runner.targetContext)
        val (categoryIds, resourceId) = runBlocking {
            val ids = names.mapIndexed { index, name ->
                db.categoryDao().insertCategory(CategoryEntity(name = name, sortOrder = Int.MIN_VALUE + index))
            }
            val id = db.resourceDao().insert(ResourceEntity(filename = png.name, format = "PNG", isAnimated = false,
                syncKey = "p:$pixelMd5", pixelMd5 = pixelMd5,
                fileMd5 = md5, width = 1, height = 1, byteSize = png.length()))
            ids.take(2).forEach { db.resourceCategoryDao().addResourceToCategory(ResourceCategoryEntity(id, it)) }
            ids to id
        }
        try {
            shell("mkdir -p $path")
            shell("touch $path/${names.first()}.zip")
            ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
                scenario.onActivity {
                    val card = it.findViewById<View>(R.id.btnExportSeparately)
                    assertEquals("按分类夹分别导出", card.findViewById<TextView>(R.id.actionTitle).text.toString())
                    card.performClick()
                }
                names.forEach(::selectCategory)
                clickText("继续")
                awaitText("Use this folder")
                if (findText(folder, "android:id/title") == null) clickText("Documents")
                clickText(folder, "android:id/title")
                clickText("Use this folder")
                fun confirmationText(node: AccessibilityNodeInfo): List<String> =
                    listOfNotNull(node.text?.toString(), node.contentDescription?.toString()) +
                        (0 until node.childCount).flatMap { node.getChild(it)?.let(::confirmationText).orEmpty() }
                awaitText("Allow")
                val confirmation = confirmationText(checkNotNull(automation.rootInActiveWindow))
                assertTrue(confirmation.toString(), confirmation.any { it.contains(folder) })
                clickText("Allow")
                awaitExportResult(scenario)
            }
            assertEquals("0", shell("stat -c %s $path/${names.first()}.zip").decodeToString().trim())
            val files = shell("ls -1 $path").decodeToString().lineSequence().filter { it.endsWith(".zip") }.toList()
            assertEquals(files.toString(), 5, files.size)
            names.forEachIndexed { index, name ->
                val zipName = if (index == 0) "${name}_1.zip" else "$name.zip"
                ZipInputStream(shell("cat $path/$zipName").inputStream()).use { zip ->
                    assertEquals("manifest.json", zip.nextEntry.name)
                    assertEquals("categories", JSONObject(zip.readBytes().decodeToString()).getString("export_scope"))
                    assertEquals("catalog.json", zip.nextEntry.name)
                    val catalog = JSONObject(zip.readBytes().decodeToString())
                    val categories = catalog.getJSONArray("categories")
                    assertEquals(1, categories.length())
                    assertEquals(name, categories.getJSONObject(0).getString("name"))
                    val resources = catalog.getJSONArray("resources")
                    assertEquals(if (index < 2) 1 else 0, resources.length())
                    if (index < 2) {
                        val resource = resources.getJSONObject(0)
                        assertEquals("[1]", resource.getJSONArray("category_refs").toString())
                        assertEquals(resource.getString("asset_path"), zip.nextEntry.name)
                        assertTrue(png.readBytes().contentEquals(zip.readBytes()))
                    }
                }
            }
        } finally {
            runBlocking {
                categoryIds.forEach { db.categoryDao().deleteCategoryById(it) }
                db.resourceDao().deleteById(resourceId)
            }
            png.delete()
            shell("rm -f $path/${names.first()}_1.zip ${names.joinToString(" ") { "$path/$it.zip" }}")
            shell("rmdir $path")
        }
    }

    private fun clickText(text: String, viewId: String? = null) {
        val bounds = Rect()
        awaitText(text, viewId).getBoundsInScreen(bounds)
        shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
        automation.waitForIdle(200, 3_000)
    }

    private fun selectCategory(name: String) {
        var row = awaitText(name)
        while (row.stateDescription == null) row = checkNotNull(row.parent) { "No category row for $name" }
        assertEquals("未选中", row.stateDescription.toString())
        assertTrue("Could not select $name", row.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        repeat(40) {
            var updated = findText(name)
            while (updated != null && updated.stateDescription == null) updated = updated.parent
            if (updated?.stateDescription?.toString() == "已选中") return
            Thread.sleep(50)
        }
        error("Category did not stay selected: $name")
    }

    private fun findText(text: String, viewId: String? = null): AccessibilityNodeInfo? =
        automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)?.firstOrNull {
            it.isVisibleToUser && (viewId == null || it.viewIdResourceName == viewId) &&
                it.text?.toString()?.equals(text, ignoreCase = true) == true
        }

    private fun awaitText(text: String, viewId: String? = null): AccessibilityNodeInfo {
        repeat(120) {
            findText(text, viewId)?.let { return it }
            Thread.sleep(50)
        }
        error("Did not see $text in ${automation.rootInActiveWindow?.packageName}")
    }

    private fun awaitExportResult(scenario: ActivityScenario<ExportActivity>) {
        var status = ""
        var summary = ""
        repeat(120) {
            scenario.onActivity {
                status = it.findViewById<TextView>(R.id.tvProgress).text.toString()
                summary = it.findViewById<TextView>(R.id.tvSummary).text.toString()
            }
            if (status == "导出完成：已导出 4 个资源包") return
            check(status != "导出失败") { "Export failed: $summary" }
            Thread.sleep(50)
        }
        error("Export did not complete: $status $summary")
    }

    private fun shell(command: String): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
}
