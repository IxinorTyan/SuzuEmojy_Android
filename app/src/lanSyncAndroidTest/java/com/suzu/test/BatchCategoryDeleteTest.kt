package com.suzu.test

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.db.entity.ResourceCategoryEntity
import com.suzu.test.resource.ResourceImportService
import com.suzu.test.ui.library.LibraryActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BatchCategoryDeleteTest {
    private val runner = InstrumentationRegistry.getInstrumentation()

    @Test fun deletingSelectedFoldersKeepsTheirOriginalImagesAndOtherFolders() = runBlocking<Unit> {
        val context = runner.targetContext
        val db = DatabaseProvider.getDatabase(context)
        val suffix = UUID.randomUUID().toString().take(6)
        val names = listOf("待删除甲-$suffix", "待删除乙-$suffix", "保留-$suffix")
        val ids = names.mapIndexed { index, name -> db.categoryDao().insertCategory(CategoryEntity(name = name, sortOrder = -10 + index)) }
        val resource = ResourceImportService(context, db).import(png(suffix.toInt(16)))
        val file = File(context.filesDir, "resources/${resource.filename}")
        val original = file.readBytes()
        try {
            ids.forEach { db.resourceCategoryDao().addResourceToCategory(ResourceCategoryEntity(resource.resourceId, it)) }
            ActivityScenario.launch(LibraryActivity::class.java).use { scenario ->
                val delete = { openPicker(scenario, names); choose(names[0]); choose(names[1]); click("继续") }
                delete()
                click("取消")
                ids.forEach { assertNotNull(db.categoryDao().getCategoryById(it)) }

                delete()
                click("删除")
                var updated = false
                await {
                    scenario.onActivity { activity ->
                        val tabs = activity.findViewById<ViewGroup>(R.id.llCategoryContainer)
                        updated = tabs.categoryTab(names[0]) == null && tabs.categoryTab(names[1]) == null &&
                            tabs.categoryTab(names[2]) != null && tabs.categoryTab("全部")?.isSelected == true
                    }
                    updated
                }
            }
            assertNull(db.categoryDao().getCategoryById(ids[0]))
            assertNull(db.categoryDao().getCategoryById(ids[1]))
            assertNotNull(db.categoryDao().getCategoryById(ids[2]))
            assertEquals(listOf(ids[2]), db.resourceCategoryDao().getCategoryIdsByResourceId(resource.resourceId))
            assertNotNull(db.resourceDao().getById(resource.resourceId))
            assertTrue(original.contentEquals(file.readBytes()))
        } finally {
            ids.forEach { db.categoryDao().deleteCategoryById(it) }
            if (!resource.isDuplicate) {
                db.resourceDao().deleteById(resource.resourceId)
                file.delete()
            }
        }
    }

    private fun openPicker(scenario: ActivityScenario<LibraryActivity>, names: List<String>) {
        await { tab(scenario, names[0]) != null }
        scenario.onActivity { activity ->
            val tabs = activity.findViewById<ViewGroup>(R.id.llCategoryContainer)
            val first = tabs.categoryTab(names[0])!!
            first.performClick()
            first.performLongClick()
        }
        click("批量删除分类夹")
        await { findText("继续")?.isEnabled == false }
    }

    private fun choose(name: String) {
        fun row(): AccessibilityNodeInfo? {
            var node = findText(name)
            while (node != null && node.stateDescription == null) node = node.parent
            return node
        }
        await { row() != null }
        assertTrue(row()!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        await { row()?.stateDescription?.toString() == "已选中" }
    }

    private fun click(text: String) {
        await { findText(text)?.isEnabled == true }
        val bounds = Rect()
        findText(text)!!.getBoundsInScreen(bounds)
        val automation = runner.uiAutomation
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("input tap ${bounds.centerX()} ${bounds.centerY()}"))
            .use { it.readBytes() }
        automation.waitForIdle(200, 3_000)
    }

    private fun findText(text: String): AccessibilityNodeInfo? = runner.uiAutomation.rootInActiveWindow
        ?.findAccessibilityNodeInfosByText(text)?.firstOrNull { it.text?.toString() == text && it.isVisibleToUser }

    private fun tab(scenario: ActivityScenario<LibraryActivity>, name: String): View? {
        var result: View? = null
        scenario.onActivity { result = it.findViewById<ViewGroup>(R.id.llCategoryContainer).categoryTab(name) }
        return result
    }

    private fun ViewGroup.categoryTab(name: String): View? =
        (0 until childCount).map(::getChildAt).firstOrNull { it.contentDescription == name }

    private fun await(condition: () -> Boolean) {
        repeat(100) {
            if (condition()) return
            Thread.sleep(50)
        }
        error("UI did not reach expected state")
    }

    private fun png(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(color shr 16 and 255, color shr 8 and 255, color and 255))
        return ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
            output.toByteArray()
        }
    }
}
