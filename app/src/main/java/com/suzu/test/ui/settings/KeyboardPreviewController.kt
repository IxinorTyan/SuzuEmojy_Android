package com.suzu.test.ui.settings

import android.content.Context
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.core.view.ancestors
import androidx.viewpager2.widget.ViewPager2
import com.suzu.test.databinding.ViewImeKeyboardBinding
import com.suzu.test.ime.config.KeyboardConfig
import com.suzu.test.ime.data.KeyboardDataSource
import com.suzu.test.ime.theme.KeyboardTheme
import com.suzu.test.ime.theme.KeyboardWallpaper
import com.suzu.test.ime.theme.ThemeApplier
import com.suzu.test.ime.theme.WallpaperDrawable
import com.suzu.test.ime.ui.CategoryPagerAdapter
import com.suzu.test.ime.ui.ImeTabDropdownController
import com.suzu.test.ime.ui.KeyboardLayoutApplier
import com.suzu.test.ime.ui.KeyboardTabBar
import kotlinx.coroutines.CoroutineScope

/** Uses production keyboard components, but never sends images or saves IME navigation. */
internal class KeyboardPreviewController(
    private val context: Context,
    private val container: FrameLayout,
    private val binding: ViewImeKeyboardBinding,
    scope: CoroutineScope
) {
    private val pages = CategoryPagerAdapter(context, scope, KeyboardDataSource(context), {}, { _, _ -> }, {})
    private val tabs = KeyboardTabBar(context, binding.llTabBarContainer, scope,
        persistNavigation = false, onTabSelected = ::selectTab)
    private val dropdown = ImeTabDropdownController(context, binding.btnTabDropdown,
        binding.svImeTabDropdown, binding.glImeTabDropdown, scope, tabs::getTabSizeDp,
        includeSearch = false) { tabs.selectTab(it) }
    private var updatingTabs = false
    private var wallpaper: KeyboardWallpaper.Frame? = null
    private val pageCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) {
            if (updatingTabs || !tabs.hasLoadedCategories()) return
            val key = pages.getTabKey(position) ?: return
            tabs.selectTab(key, notify = false)
            dropdown.setSelectedTab(key)
        }
    }

    init {
        // Match the bottom-anchored IME inside the settings page's scrolling layout.
        binding.flGroupDrawer.addOnLayoutChangeListener { view, _, top, _, bottom, _, oldTop, _, oldBottom ->
            val delta = (bottom - top) - (oldBottom - oldTop)
            if (delta != 0) view.ancestors.filterIsInstance<ScrollView>().first().scrollBy(0, delta)
        }
        binding.vpCategoryPager.adapter = pages
        binding.vpCategoryPager.offscreenPageLimit = 1
        binding.vpCategoryPager.registerOnPageChangeCallback(pageCallback)
        binding.btnExit.setOnClickListener { dropdown.setExpanded(false) }
        tabs.onTabsStructureChanged = { keys, selected ->
            updatingTabs = true
            try {
                pages.setTabs(keys)
                selectTab(selected)
            } finally {
                updatingTabs = false
            }
        }
        refresh()
        tabs.start()
        dropdown.start()
    }

    private fun selectTab(key: String) {
        val position = pages.getPositionForTab(key)
        if (position >= 0 && binding.vpCategoryPager.currentItem != position) {
            binding.vpCategoryPager.setCurrentItem(position, false)
        }
        dropdown.setSelectedTab(key)
    }

    fun refresh() {
        KeyboardLayoutApplier.apply(context, binding)
        pages.updateSpanCount(KeyboardConfig.getSpanCount(context))
        tabs.refreshConfiguration()
        dropdown.refreshTheme()
        val theme = KeyboardTheme.current(context)
        val frame = wallpaper
        if (frame == null) container.setBackgroundColor(theme.gridBg)
        else container.background = WallpaperDrawable(frame, theme.gridBg)
        ThemeApplier.applyTo(binding, theme, wallpaper)
        pages.notifyThemeChanged()
    }

    fun setWallpaper(frame: KeyboardWallpaper.Frame?) {
        wallpaper = frame
        pages.setWallpaperVisible(frame != null)
        refresh()
    }

    fun destroy() {
        binding.vpCategoryPager.unregisterOnPageChangeCallback(pageCallback)
        binding.vpCategoryPager.adapter = null
        tabs.destroy()
        dropdown.destroy()
        pages.clear()
    }
}
