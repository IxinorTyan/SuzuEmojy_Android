package com.suzu.test.ui.settings

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.ScrollView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.R
import com.suzu.test.databinding.ActivitySettingsAppearanceBinding
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.ime.config.KeyboardConfig
import com.suzu.test.ime.theme.KeyboardTheme
import com.suzu.test.ime.ui.CategoryPagerAdapter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Run with -PlanSyncTestOnly=true, never against the user's production package. */
@RunWith(AndroidJUnit4::class)
class KeyboardSettingsPreviewTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private val db = DatabaseProvider.getDatabase(context)
    private val prefs = context.getSharedPreferences(KeyboardConfig.SP_NAME, Context.MODE_PRIVATE)
    private val navigation = context.getSharedPreferences("ime_prefs", Context.MODE_PRIVATE)
    private var categoryId = 0L

    @Before fun prepare() = runBlocking {
        assertTrue("Only run in the isolated test package", context.packageName.endsWith(".lansynctest"))
        prefs.edit().clear().commit()
        navigation.edit().clear().putString("last_selected_tab", "RECENT").putInt("tab_scroll_x", 23).commit()
        categoryId = db.categoryDao().insertCategory(CategoryEntity(
            name = "preview_${UUID.randomUUID()}", iconPath = "text:★"))
    }

    @After fun clean(): Unit = runBlocking {
        if (categoryId > 0) db.categoryDao().deleteCategoryById(categoryId)
        prefs.edit().clear().commit()
        navigation.edit().clear().commit()
    }

    private fun await(check: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 7000
        while (!check() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertTrue("Expected preview UI state", check())
    }

    private fun loaded(scenario: ActivityScenario<SettingsAppearanceActivity>) {
        await {
            var ready = false
            scenario.onActivity {
                ready = binding(it).keyboardPreview.llTabBarContainer.childCount >= 3
            }
            ready
        }
    }

    private fun binding(activity: SettingsAppearanceActivity) =
        ActivitySettingsAppearanceBinding.bind(activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0))

    private fun screenshot(name: String) {
        runner.waitForIdleSync()
        SystemClock.sleep(350) // Let the activity transition finish before capturing pixels.
        val directory = File(context.getExternalFilesDir(null), "preview-tests").apply { mkdirs() }
        val bitmap = runner.uiAutomation.takeScreenshot()
        File(directory, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun showPreview(scenario: ActivityScenario<SettingsAppearanceActivity>) {
        runner.waitForIdleSync()
        scenario.onActivity {
            (binding(it).root.getChildAt(0) as ScrollView).fullScroll(View.FOCUS_DOWN)
        }
        await {
            var visible = false
            scenario.onActivity {
                val preview = binding(it).flPreviewContainer
                val rect = Rect()
                visible = preview.getGlobalVisibleRect(rect) && rect.height() == preview.height
            }
            visible
        }
    }

    @Test fun previewContainsRealCategoriesAndDoesNotPersistNavigation() {
        ActivityScenario.launch(SettingsAppearanceActivity::class.java).use { scenario ->
            loaded(scenario)
            scenario.onActivity {
                val view = binding(it)
                val keyboard = view.keyboardPreview
                val pages = keyboard.vpCategoryPager.adapter as CategoryPagerAdapter
                val keys = pages.getTabs()
                val position = keys.indexOf("cat:$categoryId")
                assertTrue(position >= 0)
                assertEquals(keys.size, keyboard.llTabBarContainer.childCount)
                keyboard.llTabBarContainer.getChildAt(position).performClick()
                assertEquals(position, keyboard.vpCategoryPager.currentItem)
                assertEquals("RECENT", navigation.getString("last_selected_tab", null))
                assertEquals(23, navigation.getInt("tab_scroll_x", -1))
                // Selecting a folder in the real dropdown also changes preview content only.
                keyboard.btnTabDropdown.performClick()
                assertEquals(View.VISIBLE, keyboard.svImeTabDropdown.visibility)
                keyboard.glImeTabDropdown.findViewWithTag<View>("ALL").performClick()
                assertEquals(pages.getPositionForTab("ALL"), keyboard.vpCategoryPager.currentItem)
                assertEquals(View.GONE, keyboard.svImeTabDropdown.visibility)
            }
            showPreview(scenario)
            screenshot("keyboard-preview-dark.png")
        }
        assertEquals("RECENT", navigation.getString("last_selected_tab", null))
        assertEquals(23, navigation.getInt("tab_scroll_x", -1))
    }

    @Test fun groupsPullUpAboveTheGridAndReverseInPlace() {
        ActivityScenario.launch(SettingsAppearanceActivity::class.java).use { scenario ->
            loaded(scenario)
            showPreview(scenario)
            var height = 0
            var headerY = 0
            var gridY = 0
            fun screenY(view: View) = IntArray(2).also { view.getLocationOnScreen(it) }[1]
            var reversed = false
            scenario.onActivity {
                val keyboard = binding(it).keyboardPreview
                height = keyboard.root.height
                headerY = screenY(keyboard.llTabHeaderBar)
                gridY = screenY(keyboard.flGridContainer)
                val panel = keyboard.svImeTabDropdown
                val observer = object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        val distance = keyboard.flGroupDrawer.height
                        if (distance in 1 until panel.height) {
                            panel.viewTreeObserver.removeOnPreDrawListener(this)
                            keyboard.btnTabDropdown.performClick()
                            reversed = keyboard.flGroupDrawer.layoutParams.height == distance
                        }
                        return true
                    }
                }
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    panel.viewTreeObserver.addOnPreDrawListener(observer)
                }
                keyboard.btnTabDropdown.performClick()
                if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    keyboard.btnTabDropdown.performClick()
                    reversed = true
                }
            }
            fun awaitPanel(visible: Boolean) = await {
                var ready = false
                scenario.onActivity {
                    val keyboard = binding(it).keyboardPreview
                    val panel = keyboard.svImeTabDropdown
                    val travel = if (visible) panel.height else 0
                    ready = reversed && keyboard.root.height == height + travel &&
                        screenY(keyboard.llTabHeaderBar) == headerY - travel &&
                        screenY(keyboard.flGridContainer) == gridY &&
                        if (visible) panel.visibility == View.VISIBLE && travel > 0
                        else panel.visibility == View.GONE
                }
                ready
            }
            awaitPanel(false)
            scenario.onActivity {
                val keyboard = binding(it).keyboardPreview
                val button = keyboard.btnTabDropdown
                val distance = keyboard.svImeTabDropdown.layoutParams.height
                val down = SystemClock.uptimeMillis()
                fun drag(action: Int, dy: Float) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                        button.width / 2f, button.height / 2f - dy, 0)
                    button.dispatchTouchEvent(event)
                    event.recycle()
                }
                drag(MotionEvent.ACTION_DOWN, 0f)
                drag(MotionEvent.ACTION_MOVE, distance * 0.65f)
                assertEquals(distance * 0.65f, keyboard.flGroupDrawer.layoutParams.height.toFloat(), 1f)
                drag(MotionEvent.ACTION_UP, distance * 0.65f)
            }
            awaitPanel(true)
            scenario.onActivity {
                binding(it).keyboardPreview.glImeTabDropdown.findViewWithTag<View>("ALL").performClick()
            }
            awaitPanel(false)
        }
    }

    @Test fun settingsRefreshHeaderDimensionsButtonsThemeAndGridTogether() {
        ActivityScenario.launch(SettingsAppearanceActivity::class.java).use { scenario ->
            loaded(scenario)
            scenario.onActivity {
                val view = binding(it)
                val keyboard = view.keyboardPreview
                val density = it.resources.displayMetrics.density
                view.sbKeyboardHeight.progress = 220 - KeyboardConfig.MIN_GRID_HEIGHT_DP
                view.sbKeyboardTabSize.progress = 40 - KeyboardConfig.MIN_TAB_ICON_SIZE_DP
                view.sbKeyboardSpan.progress = 5 - KeyboardConfig.MIN_SPAN_COUNT
                assertEquals((220 * density).toInt(), keyboard.flGridContainer.layoutParams.height)
                assertEquals((40 * density).toInt(), keyboard.llTabHeaderBar.layoutParams.height)
                assertEquals((40 * density).toInt(), keyboard.llTabBarContainer.getChildAt(0).layoutParams.height)
                view.rbDropdownPosRight.isChecked = true
                assertEquals(keyboard.llTabHeaderBar.indexOfChild(keyboard.btnExit) - 1,
                    keyboard.llTabHeaderBar.indexOfChild(keyboard.btnTabDropdown))
                view.swShowExitButton.isChecked = false
                assertEquals(View.GONE, keyboard.btnExit.visibility)
                view.swShowTabDropdown.isChecked = false
                assertEquals(View.GONE, keyboard.btnTabDropdown.visibility)
                view.swShowRecentTab.isChecked = false
                view.swShowAllTab.isChecked = false
                val pages = keyboard.vpCategoryPager.adapter as CategoryPagerAdapter
                assertFalse(pages.getTabs().contains("RECENT"))
                assertFalse(pages.getTabs().contains("ALL"))
                assertTrue(pages.getTabs().contains("cat:$categoryId"))
                view.rbThemeLight.isChecked = true
                assertFalse(KeyboardTheme.current(it).isDark)
            }
            await {
                var correct = false
                scenario.onActivity {
                    val grid = binding(it).keyboardPreview.vpCategoryPager
                        .findViewById<RecyclerView>(R.id.rvPageGrid)
                    correct = (grid?.layoutManager as? GridLayoutManager)?.spanCount == 5
                }
                correct
            }
            showPreview(scenario)
            screenshot("keyboard-preview-light.png")
        }
    }

    @Test fun otherSettingsHasShareIconAndExistingNavigation() {
        ActivityScenario.launch(SettingsOtherActivity::class.java).use { scenario ->
            scenario.onActivity {
                val icon = it.findViewById<ImageView>(R.id.ivDefaultShareApp)
                assertNotNull(icon.drawable)
                assertEquals(View.VISIBLE, icon.visibility)
                assertTrue(it.findViewById<View>(R.id.btnDefaultShareApp).hasOnClickListeners())
            }
            screenshot("other-settings-share-icon.png")
        }
    }
}
