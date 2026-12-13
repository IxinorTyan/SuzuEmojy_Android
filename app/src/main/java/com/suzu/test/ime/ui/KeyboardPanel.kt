package com.suzu.test.ime.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import androidx.viewpager2.widget.ViewPager2
import com.suzu.test.databinding.ViewImeKeyboardBinding
import com.suzu.test.ime.ImageItem
import com.suzu.test.ime.data.KeyboardDataSource
import com.suzu.test.ime.theme.KeyboardTheme
import com.suzu.test.ime.theme.KeyboardWallpaper
import com.suzu.test.ime.theme.ThemeApplier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** One grid and one set of collectors, even when the panel starts in the handoff window. */
internal class KeyboardPanel(context: Context) {
    val viewBinding = ViewImeKeyboardBinding.inflate(LayoutInflater.from(context))
    val pagerAdapter: CategoryPagerAdapter
    var tabBar: KeyboardTabBar? = null
        private set
    var imeTabDropdown: ImeTabDropdownController? = null
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val firstWallpaper = CompletableDeferred<Unit>()
    var wallpaper: KeyboardWallpaper.Frame? = null
        private set
    var onWallpaperChanged: (KeyboardWallpaper.Frame?) -> Unit = {}
    var onTap: (ImageItem) -> Unit = {}
    var onPreview: (ImageItem, View) -> Unit = { _, _ -> }
    var onScroll: () -> Unit = {}
    var onExit: () -> Unit = {}

    init {
        pagerAdapter = CategoryPagerAdapter(
            context = context,
            scope = scope,
            dataSource = KeyboardDataSource(context),
            onItemClick = { item -> onTap(item) },
            onItemLongClick = { item, anchor ->
                onPreview(item, anchor)
            },
            onGridScrolled = {
                onScroll()
            }
        )
        viewBinding.vpCategoryPager.adapter = pagerAdapter
        // 关键：预加载前后各 1 页，拖动时 0ms 顺畅露边，绝不白屏
        viewBinding.vpCategoryPager.offscreenPageLimit = 1
        var updatingTabs = false
        viewBinding.vpCategoryPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrollStateChanged(state: Int) {
                if (state == ViewPager2.SCROLL_STATE_DRAGGING) {
                    onScroll()
                }
            }

            override fun onPageSelected(position: Int) {
                if (updatingTabs || tabBar?.hasLoadedCategories() != true ||
                    position != viewBinding.vpCategoryPager.currentItem) return
                val tabKey = pagerAdapter.getTabKey(position) ?: return
                if (tabBar?.currentTab != tabKey) {
                    tabBar?.selectTab(tabKey, notify = false)
                    imeTabDropdown?.setSelectedTab(tabKey)
                }
            }
        })

        KeyboardLayoutApplier.apply(context, viewBinding)
        ThemeApplier.applyTo(viewBinding, KeyboardTheme.current(context), null)
        scope.launch {
            KeyboardWallpaper.frames(context).collect { frame ->
                wallpaper = frame
                ThemeApplier.applyWallpaper(viewBinding, KeyboardTheme.current(context), frame)
                pagerAdapter.setWallpaperVisible(frame != null)
                onWallpaperChanged(frame)
                firstWallpaper.complete(Unit)
            }
        }
        viewBinding.btnExit.setOnClickListener { onExit() }

        val tb = KeyboardTabBar(
            context = context,
            container = viewBinding.llTabBarContainer,
            scope = scope,
            onTabSelected = { tabKey ->
                imeTabDropdown?.setSelectedTab(tabKey)
                val pos = pagerAdapter.getPositionForTab(tabKey)
                if (pos >= 0 && viewBinding.vpCategoryPager.currentItem != pos) {
                    // 点击 Tab 时平滑横向滚动至对应分类
                    viewBinding.vpCategoryPager.setCurrentItem(pos, true)
                }
            }
        )
        tb.onTabsStructureChanged = { tabs, selectedTab ->
            updatingTabs = true
            try {
                pagerAdapter.setTabs(tabs)
                val pos = pagerAdapter.getPositionForTab(selectedTab)
                if (pos >= 0 && viewBinding.vpCategoryPager.currentItem != pos) {
                    viewBinding.vpCategoryPager.setCurrentItem(pos, false)
                }
                imeTabDropdown?.setSelectedTab(selectedTab)
            } finally {
                updatingTabs = false
            }
        }
        tabBar = tb

        val dropdown = ImeTabDropdownController(
            context = context,
            button = viewBinding.btnTabDropdown,
            panel = viewBinding.svImeTabDropdown,
            grid = viewBinding.glImeTabDropdown,
            scope = scope,
            tabSizeDpProvider = { tb.getTabSizeDp() },
            onTabSelected = { tabKey -> tb.selectTab(tabKey) }
        )
        imeTabDropdown = dropdown
        dropdown.refreshTheme()

        val initialEffectiveTab = tb.getEffectiveTab()
        dropdown.setSelectedTab(initialEffectiveTab)
        tb.start()
        dropdown.start()

        val initialPos = pagerAdapter.getPositionForTab(initialEffectiveTab)
        if (initialPos >= 0) {
            viewBinding.vpCategoryPager.setCurrentItem(initialPos, false)
        }
    }

    suspend fun awaitWallpaper() = firstWallpaper.await()

    fun destroy() {
        imeTabDropdown?.destroy()
        tabBar?.destroy()
        pagerAdapter.clear()
        scope.cancel()
    }
}
