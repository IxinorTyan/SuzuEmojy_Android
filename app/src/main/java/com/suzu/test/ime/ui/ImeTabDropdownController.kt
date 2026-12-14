package com.suzu.test.ime.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.view.Choreographer
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import android.widget.GridLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import com.bumptech.glide.Glide
import com.suzu.test.R
import com.suzu.test.db.CategoryIconResolver
import com.suzu.test.db.CategoryIconResult
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.ime.config.KeyboardConfig
import com.suzu.test.ime.theme.KeyboardTheme
import com.suzu.test.ime.theme.ThemeApplier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

class ImeTabDropdownController(
    private val context: Context,
    private val button: ImageButton,
    private val panel: ScrollView,
    private val grid: GridLayout,
    private val scope: CoroutineScope,
    private val tabSizeDpProvider: () -> Int,
    private val includeSearch: Boolean = true,
    private val onTabSelected: (String) -> Unit
) {

    companion object {
        private const val RECENT = "RECENT"
        private const val ALL = "ALL"
        private const val MIN_COLUMN_COUNT = 3
        private const val TAB_ICON_SCALE = 0.72f
        private val PULL_CURVE = PathInterpolator(0.32f, 0.12f, 0.52f, 1f)
    }

    private val resourcesDir = File(context.filesDir, "resources")
    private var observeJob: Job? = null
    private var categories: List<CategoryEntity> = emptyList()
    private var selectedTab = ALL
    private var expanded = false
    private var progress = 0f
    private val drawer = panel.parent as View
    private var travel = 0
    private val choreographer = Choreographer.getInstance()
    private var animation: Choreographer.FrameCallback? = null
    private var renderedWithSearch = false
    private var needsRender = true
    private val hasSearch: Boolean
        get() = includeSearch && !com.suzu.test.floating.ImeSearchStateHolder.searchQuery.value.isNullOrBlank()

    init {
        panel.visibility = View.GONE
        button.setOnClickListener { setExpanded(!expanded) }
        button.setOnTouchListener(PullGesture())
        grid.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft && panel.visibility == View.VISIBLE) {
                applyColumnCountAndHeight()
            }
        }
    }

    fun start() {
        observeJob?.cancel()
        observeJob = scope.launch {
            DatabaseProvider.getDatabase(context).categoryDao().getAllCategoriesFlow()
                .collectLatest { newCategories ->
                    withContext(Dispatchers.Main) {
                        categories = newCategories
                        render()
                    }
                }
        }
    }

    fun setSelectedTab(tabKey: String) {
        selectedTab = tabKey
        updateSelection()
    }

    fun setExpanded(expanded: Boolean) {
        this.expanded = expanded
        button.contentDescription = if (expanded) "收起分组" else "展开分组"
        cancelAnimation()
        if (expanded) {
            if (needsRender || renderedWithSearch != hasSearch) render()
            panel.visibility = View.VISIBLE
        }
        val target = if (expanded) 1f else 0f
        if (progress == target || !button.isLaidOut || !ValueAnimator.areAnimatorsEnabled()) {
            finishAnimation()
            return
        }
        val start = progress
        val duration = ((if (expanded) 380 else 320) * abs(target - start)).coerceAtLeast(90f)
        val pull = object : Choreographer.FrameCallback {
            private var lastFrame = 0L
            private var elapsed = 0f

            override fun doFrame(frameTimeNanos: Long) {
                if (animation !== this) return
                // Start on this vsync, never the last draw of an idle keyboard.
                // Bound each step so a slow IME resize can't skip the pull.
                if (lastFrame != 0L) {
                    elapsed += ((frameTimeNanos - lastFrame) / 1_000_000f).coerceAtMost(56f)
                }
                lastFrame = frameTimeNanos
                if (elapsed >= duration) {
                    finishAnimation()
                    return
                }
                val fraction = PULL_CURVE.getInterpolation(elapsed / duration)
                applyProgress(start + (target - start) * fraction)
                choreographer.postFrameCallback(this)
            }
        }
        animation = pull
        choreographer.postFrameCallback(pull)
    }

    private fun applyProgress(value: Float) {
        progress = value
        // The IME is bottom anchored. Clip the full-size panel at the grid edge
        // so the header and rows rise together without reflowing the icons.
        val height = (travel * value).toInt()
        if (drawer.layoutParams.height != height) {
            drawer.layoutParams = drawer.layoutParams.apply { this.height = height }
        }
    }

    private inner class PullGesture : View.OnTouchListener {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downY = 0f
        private var start = 0f
        private var dragging = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    dragging = false
                    view.parent.requestDisallowInterceptTouchEvent(true)
                    view.isPressed = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val distance = downY - event.rawY
                    if (!dragging && abs(distance) > slop) {
                        dragging = true
                        cancelAnimation()
                        start = progress
                        if (needsRender || renderedWithSearch != hasSearch) render()
                        panel.visibility = View.VISIBLE
                    }
                    if (dragging) applyProgress((start + distance / travel).coerceIn(0f, 1f))
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    view.parent.requestDisallowInterceptTouchEvent(false)
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        if (dragging) setExpanded(expanded)
                    } else if (dragging) {
                        setExpanded(progress >= 0.5f)
                    } else {
                        view.performClick()
                    }
                    dragging = false
                }
            }
            return true
        }
    }

    private fun cancelAnimation() {
        animation?.let { choreographer.removeFrameCallback(it) }
        animation = null
    }

    private fun finishAnimation() {
        animation = null
        applyProgress(if (expanded) 1f else 0f)
        if (!expanded) panel.visibility = View.GONE
    }

    fun close() {
        cancelAnimation()
        expanded = false
        button.contentDescription = "展开分组"
        finishAnimation()
    }

    private fun render() {
        grid.removeAllViews()
        grid.columnCount = calculateColumnCount()
        val theme = KeyboardTheme.current(context)

        needsRender = false
        renderedWithSearch = hasSearch
        if (renderedWithSearch) {
            addTab(
                key = "SEARCH",
                icon = R.drawable.ic_search_24,
                theme = theme
            )
        }

        if (KeyboardConfig.isRecentTabEnabled(context)) {
            addTab(
                key = RECENT,
                icon = R.drawable.ic_tab_recent,
                theme = theme
            )
        }
        if (KeyboardConfig.isAllTabEnabled(context)) {
            addTab(key = ALL, icon = R.drawable.ic_tab_all, theme = theme)
        }

        categories.forEach { category ->
            addCategoryTab(category, theme)
        }

        applyColumnCountAndHeight()
    }

    private fun applyColumnCountAndHeight() {
        val targetColumnCount = calculateColumnCount()
        if (grid.columnCount != targetColumnCount) {
            grid.columnCount = targetColumnCount
        }
        updatePanelHeight()
    }

    private fun calculateColumnCount(): Int {
        // 下拉菜单的列数必须根据实际可用宽度计算，不能固定上限为 8 列。
        // 当收藏夹图标尺寸较小时，固定列数会导致整行右侧留下空白。
        val gridWidth = grid.width.takeIf { it > 0 }
            ?: grid.measuredWidth.takeIf { it > 0 }
            ?: context.resources.displayMetrics.widthPixels
        val contentWidth = (gridWidth - grid.paddingLeft - grid.paddingRight).coerceAtLeast(1)
        val minItemWidth = dp(tabSizeDpProvider()).coerceAtLeast(1) + dp(4)
        return (contentWidth / minItemWidth)
            .coerceAtLeast(MIN_COLUMN_COUNT)
            .coerceAtMost(contentWidth.coerceAtLeast(1))
    }

    private fun updatePanelHeight() {
        val columnCount = grid.columnCount.coerceAtLeast(1)
        val itemCount = grid.childCount
        val rowCount = ((itemCount + columnCount - 1) / columnCount).coerceIn(1, 3)

        val itemSize = dp(tabSizeDpProvider())
        val itemSpacing = dp(4)
        val gridPadding = dp(4)
        travel = gridPadding + rowCount * (itemSize + itemSpacing)

        panel.layoutParams = panel.layoutParams.apply { height = travel }
        applyProgress(progress)
    }

    private fun addTab(key: String, icon: Int, theme: KeyboardTheme) {
        val item = createItem(theme)
        val iconView = item.findViewById<ImageView>(R.id.ivTabIcon)
        iconView.visibility = View.VISIBLE
        iconView.setImageResource(icon)
        iconView.imageTintList = ColorStateList.valueOf(theme.iconColor)
        item.tag = key
        item.isSelected = selectedTab == key
        item.setOnClickListener { selectAndClose(key) }
        grid.addView(item)
    }

    private fun addCategoryTab(category: CategoryEntity, theme: KeyboardTheme) {
        val item = createItem(theme)
        val iconView = item.findViewById<ImageView>(R.id.ivTabIcon)
        val textView = item.findViewById<TextView>(R.id.tvTabName)

        when (val result = CategoryIconResolver.resolve(category.iconPath)) {
            is CategoryIconResult.Text -> {
                iconView.visibility = View.GONE
                textView.visibility = View.VISIBLE
                textView.text = result.content
                textView.setTextColor(if (selectedTab == "cat:${category.id}") {
                    theme.tabTextSelected
                } else {
                    theme.tabTextUnselected
                })
            }

            is CategoryIconResult.ImageFile -> {
                iconView.visibility = View.VISIBLE
                textView.visibility = View.GONE
                iconView.imageTintList = null
                Glide.with(iconView).asBitmap()
                    .load(File(iconView.context.filesDir, result.relativePath))
                    .error(R.drawable.ic_category_default).centerCrop().into(iconView)
            }
            is CategoryIconResult.Resource -> {
                iconView.visibility = View.VISIBLE
                textView.visibility = View.GONE
                loadResourceIcon(iconView, result.resourceId, theme)
            }

            else -> {
                iconView.visibility = View.VISIBLE
                textView.visibility = View.GONE
                iconView.setImageResource(R.drawable.ic_category_default)
                iconView.imageTintList = ColorStateList.valueOf(theme.iconColor)
            }
        }

        item.tag = "cat:${category.id}"
        item.isSelected = selectedTab == item.tag
        item.setOnClickListener { selectAndClose("cat:${category.id}") }
        grid.addView(item)
    }

    private fun createItem(theme: KeyboardTheme): View {
        val item = LayoutInflater.from(context)
            .inflate(R.layout.item_keyboard_tab, grid, false)
        val size = dp(tabSizeDpProvider())
        item.layoutParams = GridLayout.LayoutParams(
            GridLayout.spec(GridLayout.UNDEFINED, 1f),
            GridLayout.spec(GridLayout.UNDEFINED, 1f)
        ).apply {
            // 宽度交给 GridLayout 按列权重均分，确保最后一列也填满可用宽度。
            width = 0
            height = size
            setMargins(dp(2), dp(2), dp(2), dp(2))
        }
        item.background = ThemeApplier.createTabBackground(
            theme,
            context.resources.displayMetrics.density
        )
        item.isSelected = false
        item.findViewById<TextView>(R.id.tvTabName).visibility = View.GONE
        item.findViewById<ImageView>(R.id.ivTabIcon).let { icon ->
            // 下拉项的图标与栏位尺寸保持比例，避免小栏位仍使用固定 28dp
            // 导致内容挤压并影响 GridLayout 的测量和换行表现。
            val iconSize = (size * TAB_ICON_SCALE).toInt().coerceAtLeast(dp(1))
            icon.layoutParams = icon.layoutParams.apply {
                width = iconSize
                height = iconSize
            }
        }
        return item
    }

    private fun loadResourceIcon(imageView: ImageView, resourceId: Long, theme: KeyboardTheme) {
        scope.launch {
            val resource = withContext(Dispatchers.IO) {
                DatabaseProvider.getDatabase(context).resourceDao().getById(resourceId)
            }
            val file = resource?.let { File(resourcesDir, it.filename) }
            if (file != null && file.exists()) {
                imageView.imageTintList = null
                Glide.with(context).asBitmap().load(file).centerCrop().into(imageView)
            } else {
                imageView.setImageResource(R.drawable.ic_category_default)
                imageView.imageTintList = ColorStateList.valueOf(theme.iconColor)
            }
        }
    }

    private fun selectAndClose(tabKey: String) {
        setExpanded(false)
        selectedTab = tabKey
        updateSelection()
        onTabSelected(tabKey)
    }

    private fun updateSelection() {
        for (index in 0 until grid.childCount) {
            val item = grid.getChildAt(index)
            item.isSelected = item.tag == selectedTab
        }
    }

    private fun dp(value: Int): Int {
        return (value * context.resources.displayMetrics.density).toInt()
    }

    fun refreshTheme() {
        applyButtonTheme()
        needsRender = true
        if (button.visibility != View.VISIBLE) close()
        else if (expanded) render()
    }

    private fun applyButtonTheme() {
        val theme = KeyboardTheme.current(context)
        button.setImageResource(KeyboardConfig.getDropdownIconRes(context))
        button.imageTintList = ColorStateList.valueOf(theme.iconColor)
        button.setPadding(dp(8), dp(8), dp(8), dp(8))
        button.scaleType = ImageView.ScaleType.CENTER_INSIDE
        button.background = ThemeApplier.createTabBackground(
            theme,
            context.resources.displayMetrics.density
        )
    }

    fun destroy() {
        close()
        observeJob?.cancel()
        observeJob = null
        grid.removeAllViews()
    }
}
