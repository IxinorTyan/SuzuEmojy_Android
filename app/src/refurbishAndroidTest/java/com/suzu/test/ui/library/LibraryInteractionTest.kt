package com.suzu.test.ui.library

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.room.withTransaction
import androidx.core.widget.NestedScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.suzu.test.R
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.db.entity.ResourceCategoryEntity
import com.suzu.test.resource.delete.ResourceDeleteHelper
import com.suzu.test.ui.tools.ResizeActivity
import com.suzu.test.ui.tools.ToolboxActivity
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.share.ShareApp
import com.suzu.test.share.SharePreferences
import com.suzu.test.share.ShareTargetActivity
import com.suzu.test.share.ShareTargets
import com.suzu.test.ui.components.SuzuAction
import com.suzu.test.ui.components.SuzuActionMenu
import com.suzu.test.ui.export.ExportActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LibraryInteractionTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private val db = DatabaseProvider.getDatabase(context)
    private val resources = mutableListOf<ResourceEntity>()
    private val prefs get() = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)

    @Before fun createImages() = runBlocking {
        prefs.edit().remove("share_single_frame_gif").commit()
        repeat(2) { index ->
            val token = "library_ui_${UUID.randomUUID()}"
            val file = File(context.filesDir, "resources/$token.png")
            file.parentFile!!.mkdirs()
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(if (index == 0) 0xff4d9577.toInt() else 0xffd5a37a.toInt())
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            val resource = ResourceEntity(filename = file.name, format = "png", isAnimated = false,
                syncKey = token, fileMd5 = token, pixelMd5 = null, width = 32, height = 32,
                byteSize = file.length(), sortOrder = Int.MIN_VALUE + index)
            resources += resource.copy(id = db.resourceDao().insert(resource))
        }
        val apps = ShareTargets.queryApps(context).take(2)
        assertEquals(2, apps.size)
        SharePreferences.setTargets(context, apps)
    }

    @After fun clean(): Unit = runBlocking {
        resources.forEach {
            db.resourceDao().getById(it.id)?.let { row -> File(context.filesDir, "resources/${row.filename}").delete() }
            db.resourceDao().deleteById(it.id)
            File(context.filesDir, "resources/${it.filename}").delete()
        }
        prefs.edit().remove("default_share_apps").remove("share_single_frame_gif").commit()
    }

    private fun <T> main(block: () -> T): T {
        var result: T? = null
        runner.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST") return result as T
    }

    private fun await(check: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 6000
        while (!check() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertTrue("Expected UI state", check())
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun action(id: String): View? = WindowInspector.getGlobalWindowViews().asReversed()
        .firstNotNullOfOrNull { it.findViewWithTag<View>("suzu-action:$id") }

    private fun image(activity: LibraryActivity): View? = descendants(activity.window.decorView)
        .filterIsInstance<RecyclerView>().firstOrNull { it.adapter is LibraryAdapter && it.isShown }
        ?.findViewHolderForAdapterPosition(0)?.itemView

    private fun waitImage(scenario: ActivityScenario<LibraryActivity>) {
        await { var ready = false; scenario.onActivity { ready = image(it) != null }; ready }
    }

    private fun resumedShare(): ShareTargetActivity? =
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<ShareTargetActivity>().firstOrNull()

    private fun closeSheet() = main {
        WindowInspector.getGlobalWindowViews().asReversed()
            .firstNotNullOf { it.findViewById<View>(R.id.btnCancel) }.performClick()
    }

    private fun screenshot(name: String) {
        runner.waitForIdleSync()
        SystemClock.sleep(450)
        val folder = File(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
            ?: context.cacheDir.absolutePath).apply { mkdirs() }
        val bitmap = runner.uiAutomation.takeScreenshot()
        File(folder, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun singleTapOpensDetailPagerAndLongPressKeepsShareAndDetailActions() {
        var monitor = runner.addMonitor(ResourceDetailActivity::class.java.name, null, false)
        try {
            ActivityScenario.launch(LibraryActivity::class.java).use { scenario ->
                waitImage(scenario)
                scenario.onActivity { image(it)!!.performClick() }
                val tappedDetail = runner.waitForMonitorWithTimeout(monitor, 5000) as ResourceDetailActivity
                assertEquals(resources.first().id,
                    tappedDetail.intent.getLongArrayExtra(ResourceDetailActivity.EXTRA_RESOURCE_IDS)!!.first())
                assertEquals(0, tappedDetail.intent.getIntExtra(ResourceDetailActivity.EXTRA_START_POSITION, -1))
                main { assertNull(resumedShare()); tappedDetail.finish() }
                waitImage(scenario)
                monitor = runner.addMonitor(ResourceDetailActivity::class.java.name, null, false)
                scenario.onActivity { image(it)!!.performLongClick() }
                await { main { action("detail") != null } }
                main {
                    assertNotNull(action("share"))
                    assertNotNull(action("delete"))
                    assertTrue(action("share")!!.performLongClick())
                    assertTrue(SharePreferences.useSingleFrameGif(context))
                    assertEquals("分享（单帧 GIF）", action("share")!!.findViewById<TextView>(R.id.actionLabel).text.toString())
                    action("detail")!!.performClick()
                }
                val detail = runner.waitForMonitorWithTimeout(monitor, 5000) as ResourceDetailActivity
                assertEquals(resources.first().id,
                    detail.intent.getLongArrayExtra(ResourceDetailActivity.EXTRA_RESOURCE_IDS)!!.first())
                assertEquals(0, detail.intent.getIntExtra(ResourceDetailActivity.EXTRA_START_POSITION, -1))
                assertTrue(detail.intent.getLongArrayExtra(ResourceDetailActivity.EXTRA_RESOURCE_IDS)!!.contains(resources.last().id))
                main { detail.finish() }
            }
        } finally { runner.removeMonitor(monitor) }
    }

    private fun editGroup(category: CategoryEntity, operation: String, edit: (View) -> Unit) {
        ActivityScenario.launch(LibraryActivity::class.java).use { scenario ->
            scenario.onActivity {
                CategoryDialogHelper(it, it.lifecycleScope).showCategoryMenuDialog(category, listOf(category)) {}
            }
            await { main { action(operation) != null } }
            main { action(operation)!!.performClick() }
            fun dialog() = WindowInspector.getGlobalWindowViews().asReversed()
                .firstOrNull { it.findViewById<View>(android.R.id.button1)?.isShown == true }
            await { main { dialog() != null } }
            main {
                val window = checkNotNull(dialog())
                edit(window)
                window.findViewById<View>(android.R.id.button1).performClick()
            }
            await { runBlocking {
                val current = db.categoryDao().getCategoryById(category.id)
                if (operation == "delete") current == null else current?.name != category.name
            } }
        }
    }

    @Test fun renamingFromAnOlderMenuKeepsNewCoverAndOrder() = runBlocking {
        val dao = db.categoryDao()
        val id = dao.insertCategory(CategoryEntity(name = "old-${UUID.randomUUID()}"))
        try {
            val opened = checkNotNull(dao.getCategoryById(id))
            val latest = opened.copy(iconPath = "text:⭐", sortOrder = 42)
            dao.updateCategory(latest)
            val newName = "new-${UUID.randomUUID()}"
            editGroup(opened, "rename") { descendants(it).filterIsInstance<EditText>().single().setText(newName) }
            assertEquals(latest.copy(name = newName), dao.getCategoryById(id))
        } finally {
            dao.deleteCategoryById(id)
        }
    }

    @Test fun deletingGroupWithImagesKeepsSharedFileAndItsOtherLink() = runBlocking {
        val dao = db.categoryDao()
        val remove = dao.insertCategory(CategoryEntity(name = "remove-${UUID.randomUUID()}"))
        val keep = dao.insertCategory(CategoryEntity(name = "keep-${UUID.randomUUID()}"))
        val (shared, exclusive) = resources
        fun file(row: ResourceEntity) = File(context.filesDir, "resources/${row.filename}")
        val content = file(shared).readBytes()
        try {
            val links = db.resourceCategoryDao()
            links.addResourcesToCategoryBatch(resources.map { it.id }, remove)
            links.addResourcesToCategoryBatch(listOf(shared.id), keep)
            editGroup(checkNotNull(dao.getCategoryById(remove)), "delete") {
                descendants(it).filterIsInstance<CheckBox>().single().isChecked = true
            }
            assertEquals(listOf(shared), links.getResourcesForCategoryList(keep))
            assertArrayEquals(content, file(shared).readBytes())
            assertNull(db.resourceDao().getById(exclusive.id))
            assertFalse(file(exclusive).exists())
        } finally {
            dao.deleteCategoryById(remove)
            dao.deleteCategoryById(keep)
        }
    }

    @Test fun cancelledDeletionFinishesOnlyTheStartedBatchAndRechecksMembership() = runBlocking {
        val groups = db.categoryDao()
        val origin = groups.append("origin-${UUID.randomUUID()}")
        val keep = groups.append("keep-${UUID.randomUUID()}")
        val links = db.resourceCategoryDao()
        val first = resources.first()
        val last = resources.last()
        val extra = mutableListOf<ResourceEntity>()
        try {
            db.withTransaction {
                repeat(49) {
                    val key = UUID.randomUUID().toString()
                    val row = first.copy(id = 0, filename = "$key.png", syncKey = key)
                    extra.add(row.copy(id = db.resourceDao().insert(row)))
                }
            }
            val selected = listOf(first) + extra + last
            links.addResourcesToCategoryBatch(selected.map { it.id }, origin)
            ActivityScenario.launch(LibraryActivity::class.java).use { scenario ->
                val result = CompletableDeferred<ResourceDeleteHelper.DeleteResult>()
                // Hold the writer until the first batch is queued and the user has pressed cancel.
                db.withTransaction {
                    scenario.onActivity {
                        ResourceDeleteHelper.deleteResources(it, it.lifecycleScope, db, selected,
                            deletingCategoryId = origin) { result.complete(it) }
                        WindowInspector.getGlobalWindowViews().asReversed()
                            .firstNotNullOf { it.findViewById<View>(android.R.id.button2) }.performClick()
                    }
                    links.addResourcesToCategoryBatch(listOf(first.id), keep)
                }
                assertEquals(ResourceDeleteHelper.DeleteResult(49, 0, true), withTimeout(6000) { result.await() })
                assertEquals(listOf(first), links.getResourcesForCategoryList(keep))
                assertEquals(listOf(first, last), links.getResourcesForCategoryList(origin))
                resources.forEach { assertTrue(File(context.filesDir, "resources/${it.filename}").exists()) }
            }
        } finally {
            extra.forEach { db.resourceDao().deleteById(it.id) }
            groups.deleteCategoryById(origin)
            groups.deleteCategoryById(keep)
        }
    }

    @Test fun toolboxResizeOnlyChangesSelectedMatches() = runBlocking {
        val category = db.categoryDao().insertCategory(CategoryEntity(name = "工具箱测试", sortOrder = Int.MAX_VALUE))
        val first = resources.first().id
        db.resourceCategoryDao().addResourceToCategory(ResourceCategoryEntity(first, category))
        val monitor = runner.addMonitor(ResizeActivity::class.java.name, null, false)
        try {
            ActivityScenario.launch(ToolboxActivity::class.java).use { scenario ->
                screenshot("toolbox.png")
                scenario.onActivity {
                    assertTrue(it.findViewById<View>(R.id.similarity).isShown)
                    it.findViewById<View>(R.id.resize).performClick()
                }
                val page = runner.waitForMonitorWithTimeout(monitor, 5000) as ResizeActivity
                try {
                    val grid = page.findViewById<RecyclerView>(R.id.grid)
                    val scope = page.findViewById<android.widget.Spinner>(R.id.spinnerScope)
                    val apply = page.findViewById<View>(R.id.btnApplySide)
                    val all = page.findViewById<View>(R.id.btnSelectAll)
                    val min = page.findViewById<android.widget.EditText>(R.id.minSide)
                    val max = page.findViewById<android.widget.EditText>(R.id.maxSide)
                    await { main { all.isEnabled && scope.count >= 3 && grid.adapter!!.itemCount >= 2 } }
                    main {
                        all.performClick()
                        scope.setSelection(scope.count - 1)
                    }
                    await { main { grid.adapter!!.itemCount == 1 && apply.isEnabled } }
                    main { min.setText("33") }
                    await { main { grid.adapter!!.itemCount == 0 && !apply.isEnabled } }
                    main { min.setText("32"); max.setText("32") }
                    await { main { grid.findViewHolderForAdapterPosition(0) != null && grid.adapter!!.itemCount == 1 && all.isEnabled } }
                    main {
                        assertFalse(apply.isEnabled)
                        grid.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
                        page.findViewById<android.widget.EditText>(R.id.etMaxSide).setText("16")
                    }
                    screenshot("resize-tool.png")
                    main { apply.performClick() }
                    await { main { grid.adapter!!.itemCount == 0 && !apply.isEnabled } }
                    assertEquals(16, db.resourceDao().getById(first)!!.width)
                    assertEquals(32, db.resourceDao().getById(resources.last().id)!!.width)
                    main { page.findViewById<View>(R.id.btnReset).performClick() }
                    await { main { grid.adapter!!.itemCount >= 2 && all.isEnabled } }
                } finally { main { page.finish() } }
            }
        } finally {
            runner.removeMonitor(monitor)
            db.categoryDao().deleteCategoryById(category)
        }
    }

    @Test fun resizeUsesTheSharedSheetAndChangesOnlyTheSelectedItem() {
        ActivityScenario.launch(LibraryActivity::class.java).use { scenario ->
            waitImage(scenario)
            scenario.onActivity { image(it)!!.performLongClick() }
            await { main { action("resize") != null } }
            main { action("resize")!!.performClick() }
            fun field() = WindowInspector.getGlobalWindowViews().asReversed()
                .firstNotNullOfOrNull { it.findViewById<android.widget.EditText>(R.id.etMaxSide) }
            await { main { field() != null } }
            screenshot("resize.png")
            main {
                val input = field()!!
                val apply = input.rootView.findViewById<View>(R.id.btnApplySide)
                input.setText("721")
                apply.performClick()
                assertNotNull(input.error)
                input.setText("16")
                apply.performClick()
            }
            await { main { field() == null } }
            runBlocking {
                assertEquals(16, db.resourceDao().getById(resources[0].id)!!.width)
                assertEquals(resources[1], db.resourceDao().getById(resources[1].id))
            }
        }
    }

    @Test fun selectionAndSortingDoNotShareAndBatchMenuUsesFramework() {
        ActivityScenario.launch(LibraryActivity::class.java).use { scenario ->
            waitImage(scenario)
            scenario.onActivity {
                it.findViewById<View>(R.id.btnToggleSelectMode).performClick()
                image(it)!!.performClick()
                image(it)!!.performLongClick()
                it.findViewById<View>(R.id.btnBatchOperation).performClick()
            }
            await { main { action("keywords") != null } }
            main { assertNotNull(action("export")); assertNotNull(action("resize")); assertNull(resumedShare()) }
            screenshot("batch-menu.png")
            closeSheet()
            scenario.onActivity {
                it.findViewById<View>(R.id.btnToggleSelectMode).performClick()
                image(it)!!.performLongClick()
            }
            await { main { action("sort") != null } }
            main { action("sort")!!.performClick() }
            scenario.onActivity {
                assertEquals(View.VISIBLE, it.findViewById<View>(R.id.tvSortingModeHint).visibility)
                image(it)!!.performClick()
                image(it)!!.performLongClick()
            }
            main { assertNull(resumedShare()); assertNull(action("detail")) }
        }
    }

    @Test fun resourceAndCategoryMenusUseSharedThemeAndKeepDestructiveActionsSeparate() {
        ActivityScenario.launch(LibraryActivity::class.java).use { scenario ->
            scenario.onActivity { it.delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_NO }
            waitImage(scenario)
            scenario.onActivity { image(it)!!.performLongClick() }
            await { main { action("detail") != null } }
            screenshot("resource-menu-light.png")
            main {
                val normal = action("detail")!!.findViewById<TextView>(R.id.actionLabel)
                val delete = action("delete")!!.findViewById<TextView>(R.id.actionLabel)
                assertEquals(delete.context.getColor(R.color.ui_danger), delete.currentTextColor)
                assertNotEquals(normal.currentTextColor, delete.currentTextColor)
                assertNotEquals(action("detail")!!.parent, action("delete")!!.parent)
            }
            closeSheet()
            scenario.onActivity { it.delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES }
            waitImage(scenario)
            scenario.onActivity { image(it)!!.performLongClick() }
            await { main { action("detail") != null } }
            screenshot("resource-menu-dark.png")
            closeSheet()
            val category = CategoryEntity(id = 123456, name = "测试分组", iconPath = "text:⭐")
            var reordered = false
            scenario.onActivity {
                CategoryDialogHelper(it, it.lifecycleScope, onReorderCategories = { reordered = true })
                    .showCategoryMenuDialog(category, listOf(category)) {}
            }
            await { main { action("rename") != null } }
            screenshot("category-menu-dark.png")
            main { assertNotNull(action("delete-many")); action("reorder")!!.performClick() }
            assertTrue(reordered)
        }
    }

    @Test fun frameworkSupportsDuplicateLabelsByIdAndKeepsLongPressMenuOpen() {
        ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
            var clicked = ""
            lateinit var menu: com.suzu.test.ui.components.SuzuSheetDialog
            scenario.onActivity {
                menu = SuzuActionMenu.show(it, "测试操作", listOf(
                    SuzuAction("one", "相同文字", R.drawable.ic_share_24, onLongClick = { "已切换" }) { clicked = "one" },
                    SuzuAction("two", "相同文字", R.drawable.ic_info_24) { clicked = "two" }
                ))
            }
            main {
                action("one")!!.performLongClick()
                assertTrue(menu.isShowing)
                assertEquals("已切换", action("one")!!.findViewById<TextView>(R.id.actionLabel).text.toString())
                action("two")!!.performClick()
                assertEquals("two", clicked)
                assertFalse(menu.isShowing)
            }
        }
    }

    @Test fun longMenusKeepCloseAndLastActionReachable() {
        ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
            var clicked = false
            scenario.onActivity {
                SuzuActionMenu.show(it, "测试操作", (1..16).map { index ->
                    SuzuAction("item-$index", "第 $index 项操作，较长文字换行显示", R.drawable.ic_info_24) {
                        clicked = index == 16
                    }
                })
            }
            await { main { action("item-16")?.height != null } }
            main {
                val last = action("item-16")!!
                generateSequence(last.parent) { it.parent }.filterIsInstance<NestedScrollView>().first()
                    .fullScroll(View.FOCUS_DOWN)
            }
            runner.waitForIdleSync()
            main {
                val last = action("item-16")!!
                val rect = Rect()
                assertTrue("Last action must be visible after scrolling", last.getGlobalVisibleRect(rect))
                assertEquals("Last action must not be clipped", last.height, rect.height())
                val close = WindowInspector.getGlobalWindowViews().asReversed()
                    .firstNotNullOf { it.findViewById<View>(R.id.btnCancel) }
                assertTrue(close.getGlobalVisibleRect(rect))
                assertEquals(close.height, rect.height())
            }
            screenshot("long-menu-layout.png")
            main { action("item-16")!!.performClick() }
            assertTrue(clicked)
        }
    }
}
