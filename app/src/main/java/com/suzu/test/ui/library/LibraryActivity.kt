package com.suzu.test.ui.library

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewpager2.widget.ViewPager2
import androidx.room.withTransaction
import com.suzu.test.R
import com.suzu.test.databinding.ActivityLibraryBinding
import com.suzu.test.databinding.ViewResizeLimitBinding
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.CategoryEntity
import com.suzu.test.db.entity.ResourceCategoryEntity
import com.suzu.test.ui.components.CategoryRows
import com.suzu.test.ui.components.SuzuAction
import com.suzu.test.ui.components.SuzuActionMenu
import com.suzu.test.ui.components.SuzuSheetDialog
import com.suzu.test.ui.components.bindLimit
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.log.TestLog
import com.suzu.test.resource.KeywordUtils
import com.suzu.test.resource.LibraryRefurbish
import com.suzu.test.resource.delete.ResourceDeleteHelper
import com.suzu.test.resource.export.ResourceExportHelper
import com.suzu.test.ui.picker.SlideSelectionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class LibraryActivity : AppCompatActivity() {

    companion object {
        private const val MODULE = "LibraryActivity"
        private const val KEY_LIBRARY_SPAN_COUNT = "library_span_count"
        private const val DEFAULT_SPAN_COUNT = 4
        private const val MIN_SPAN_COUNT = 3
        private const val MAX_SPAN_COUNT = 8
    }

    private lateinit var binding: ActivityLibraryBinding
    private lateinit var database: SuzuDatabase
    private val viewModel: LibraryViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LibraryViewModel(database) as T
            }
        }
    }
    private lateinit var libraryPagerAdapter: LibraryPagerAdapter
    private lateinit var categoryController: CategoryBarController
    private var dragHelper: LibraryDragHelper? = null
    private lateinit var resourcesDir: File
    private var searchDebounceJob: Job? = null

    private var isSelectionMode: Boolean = false
    private var isSortingMode: Boolean = false
    private var categoryReorderOpening = false
    private val selectedIds: MutableSet<Long> = mutableSetOf()
    private var currentDisplayedItems: List<ResourceEntity> = emptyList()
    private var slideHelper: SlideSelectionHelper? = null
    private lateinit var dragTouchListener: LibraryDragTouchListener

    private val detailLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val data = result.data!!
            val isDeleted = data.getBooleanExtra(ResourceDetailActivity.EXTRA_DELETED, false)
            val targetPos = data.getIntExtra(ResourceDetailActivity.EXTRA_CURRENT_POSITION, 0)
            val deletedIdx = data.getIntExtra(ResourceDetailActivity.EXTRA_DELETED_INDEX, -1)
            val shouldReposition = data.getBooleanExtra(
                ResourceDetailActivity.EXTRA_REPOSITION_AFTER_PREVIEW,
                false
            )

            val currentHolder = libraryPagerAdapter.getViewHolderForPosition(binding.vpLibraryPager.currentItem)
            if (isDeleted && deletedIdx >= 0) {
                val currentCount = currentHolder?.adapter?.itemCount ?: currentDisplayedItems.size
                val safePos = deletedIdx.coerceIn(0, (currentCount - 1).coerceAtLeast(0))
                currentHolder?.gridLayoutManager?.scrollToPositionWithOffset(safePos, 0)
            } else if (shouldReposition) {
                currentHolder?.gridLayoutManager?.scrollToPositionWithOffset(targetPos, 0)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLibraryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        database = DatabaseProvider.getDatabase(this)
        resourcesDir = File(filesDir, "resources").apply { if (!exists()) mkdirs() }

        val sp = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val savedSpan = sp.getInt(KEY_LIBRARY_SPAN_COUNT, DEFAULT_SPAN_COUNT)
            .coerceIn(MIN_SPAN_COUNT, MAX_SPAN_COUNT)

        libraryPagerAdapter = LibraryPagerAdapter(
            context = this,
            scope = lifecycleScope,
            viewModel = viewModel,
            resourcesDir = resourcesDir,
            onItemClick = { resource ->
                if (!isSelectionMode && !isSortingMode) {
                    openDetailActivity(resource)
                }
            },
            onItemSelectToggle = { resource ->
                if (!isSortingMode) {
                    toggleItemSelection(resource.id)
                }
            },
            onItemLongClick = { resource ->
                if (!isSelectionMode && !isSortingMode) {
                    showResourceActionDialog(resource)
                }
            },
            onPageListUpdated = { selection, list ->
                if (selection == categoryController.currentSelection) {
                    currentDisplayedItems = list
                    updateTitleAndCount(selection, list)
                }
            },
            isScaleEnabled = { !isSortingMode && !isSelectionMode },
            onScale = { factor ->
                val currentSpan = libraryPagerAdapter.spanCount
                when {
                    factor > 1.15f && currentSpan > MIN_SPAN_COUNT -> changeSpanCount(currentSpan - 1)
                    factor < 0.85f && currentSpan < MAX_SPAN_COUNT -> changeSpanCount(currentSpan + 1)
                }
            }
        )
        libraryPagerAdapter.updateSpanCount(savedSpan)

        binding.vpLibraryPager.adapter = libraryPagerAdapter
        binding.vpLibraryPager.offscreenPageLimit = 1
        binding.vpLibraryPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                val selection = libraryPagerAdapter.getSelection(position) ?: return
                if (categoryController.currentSelection != selection) {
                    categoryController.selectCategory(selection, notify = false)
                }
                viewModel.selectCategory(selection)
                val currentHolder = libraryPagerAdapter.getViewHolderForPosition(position)
                val list = currentHolder?.displayedItems ?: emptyList()
                currentDisplayedItems = list
                updateTitleAndCount(selection, list)
            }
        })

        val categoryPicker = binding.categoryPicker
        categoryController = CategoryBarController(
            context = this,
            container = categoryPicker.llCategoryContainer,
            categoryBarScrollView = categoryPicker.svCategoryBar,
            dropdownButton = categoryPicker.btnCategoryDropdown,
            dropdownArrow = categoryPicker.ivCategoryDropdownArrow,
            disclosure = categoryPicker.root,
            dropdownGrid = categoryPicker.rvCategoryDropdown,
            scope = lifecycleScope,
            isSortingMode = { isSortingMode },
            onAllLongClick = {
                showCategoryReorderBottomSheet()
            },
            onCategoryReorderClick = {
                showCategoryReorderBottomSheet()
            },
            onCategorySelected = { selection ->
                switchCategoryView(selection)
            },
            onEnterSortingMode = {
                enterSortingMode()
            }
        )

        dragTouchListener = LibraryDragTouchListener(
            context = this,
            isSortingMode = { isSortingMode && viewModel.searchQuery.value.isBlank() && !viewModel.filterState.value.isActive }
        ) { viewHolder ->
            dragHelper?.startDrag(viewHolder)
        }

        setupTopBar()
        setupImportButton()
        setupFilterButton()
        setupBatchActionBar()
        setupSearchBox()
        setupBackPressedHandler()
        observeCategories()
        observeViewModel()
    }

    private fun setupImportButton() {
        binding.btnImport.setOnClickListener {
            if (isSelectionMode || isSortingMode) return@setOnClickListener
            val currentSelection = categoryController.currentSelection
            val intent = Intent(this, com.suzu.test.ui.import.ImportActivity::class.java).apply {
                if (currentSelection != "ALL") {
                    val catId = currentSelection.toLongOrNull()
                    if (catId != null) {
                        putExtra(com.suzu.test.ui.import.ImportActivity.EXTRA_TARGET_CATEGORY_ID, catId)
                    }
                }
            }
            startActivity(intent)
        }
    }

    private fun setupFilterButton() {
        binding.btnFilter.setOnClickListener {
            if (isSortingMode) return@setOnClickListener
            val bottomSheet = LibraryFilterBottomSheet(
                context = this,
                initialState = viewModel.filterState.value
            ) { newState ->
                viewModel.updateFilterState(newState)
            }
            bottomSheet.show()
        }
    }

    private fun enterSortingMode() {
        if (viewModel.searchQuery.value.isNotBlank() || viewModel.filterState.value.isActive) {
            Toast.makeText(this, "请清除搜索或筛选后再调整位置", Toast.LENGTH_SHORT).show()
            return
        }

        categoryController.closeDropdown()
        binding.root.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        if (isSelectionMode) {
            setSelectionMode(false)
        }
        setSortingMode(true)
    }

    private fun showCategoryReorderBottomSheet() {
        if (categoryReorderOpening) return
        categoryReorderOpening = true
        categoryController.closeDropdown()
        lifecycleScope.launch {
            val categories = withContext(Dispatchers.IO) {
                database.categoryDao().getAllCategories()
            }
            if (categories.isEmpty()) {
                Toast.makeText(this@LibraryActivity, "暂无自定义分组可排序", Toast.LENGTH_SHORT).show()
                categoryReorderOpening = false
                return@launch
            }
            val bottomSheet = CategoryReorderBottomSheet(
                this@LibraryActivity, lifecycleScope, categories, libraryPagerAdapter.spanCount
            ) {
                categoryReorderOpening = false
            }
            bottomSheet.show()
        }
    }

    private fun setSortingMode(enabled: Boolean) {
        if (isSortingMode == enabled) return
        isSortingMode = enabled

        // 关键：在排序模式下禁用 ViewPager2 横向滑动，避免左右滑动与拖拽排斥
        binding.vpLibraryPager.isUserInputEnabled = !enabled

        if (enabled) {
            categoryController.closeDropdown()
            if (isSelectionMode) {
                setSelectionMode(false)
            }
            viewModel.clearFilterState()
            binding.flFilterContainer.visibility = View.GONE
            binding.btnImport.visibility = View.GONE
            binding.btnToggleSelectMode.visibility = View.GONE
            binding.tvSortingModeHint.visibility = View.VISIBLE

            val currentHolder = libraryPagerAdapter.getViewHolderForPosition(binding.vpLibraryPager.currentItem)
            currentHolder?.let { holder ->
                val helper = LibraryDragHelper(
                    scope = lifecycleScope,
                    adapter = holder.adapter,
                    isDragAllowed = { isSortingMode && viewModel.searchQuery.value.isBlank() && !viewModel.filterState.value.isActive }
                )
                helper.attachToRecyclerView(holder.binding.rvPageGrid)
                dragHelper = helper
                holder.binding.rvPageGrid.addOnItemTouchListener(dragTouchListener)
            }
        } else {
            dragTouchListener.cancelTimer()
            dragHelper?.detach()
            dragHelper = null
            binding.flFilterContainer.visibility = View.VISIBLE
            binding.btnImport.visibility = if (!isSelectionMode) View.VISIBLE else View.GONE
            binding.btnToggleSelectMode.visibility = View.VISIBLE
            binding.tvSortingModeHint.visibility = View.GONE
        }
    }

    private fun changeSpanCount(newSpan: Int) {
        val clampedSpan = newSpan.coerceIn(MIN_SPAN_COUNT, MAX_SPAN_COUNT)
        if (clampedSpan == libraryPagerAdapter.spanCount) return

        libraryPagerAdapter.updateSpanCount(clampedSpan)
        getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_LIBRARY_SPAN_COUNT, clampedSpan)
            .apply()

        TestLog.i(MODULE, "已缩放网格列数: spanCount=$clampedSpan")
    }

    private fun openDetailActivity(resource: ResourceEntity) {
        val allIds = currentDisplayedItems.map { it.id }.toLongArray()
        val index = currentDisplayedItems.indexOfFirst { it.id == resource.id }.coerceAtLeast(0)
        val intent = Intent(this, ResourceDetailActivity::class.java).apply {
            putExtra(ResourceDetailActivity.EXTRA_RESOURCE_IDS, allIds)
            putExtra(ResourceDetailActivity.EXTRA_START_POSITION, index)
        }
        detailLauncher.launch(intent)
    }

    private fun setupBackPressedHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isSortingMode) {
                    setSortingMode(false)
                } else if (isSelectionMode) {
                    setSelectionMode(false)
                } else if (categoryController.isDropdownExpanded) {
                    categoryController.closeDropdown()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun setupTopBar() {
        binding.pageHeading.tvTitle.setText(R.string.suzu_library_title)
        binding.pageHeading.tvSubtitle.apply {
            text = getString(R.string.suzu_library_count, 0)
            visibility = View.VISIBLE
        }
        binding.pageHeading.btnBack.setOnClickListener {
            if (isSortingMode) {
                setSortingMode(false)
            } else if (isSelectionMode) {
                setSelectionMode(false)
            } else if (categoryController.isDropdownExpanded) {
                categoryController.closeDropdown()
            } else {
                finish()
            }
        }

        binding.btnToggleSelectMode.setOnClickListener {
            if (isSortingMode) {
                setSortingMode(false)
            } else {
                setSelectionMode(!isSelectionMode)
            }
        }
    }

    private fun setSelectionMode(enabled: Boolean) {
        if (isSelectionMode == enabled) return
        isSelectionMode = enabled

        if (enabled && isSortingMode) {
            setSortingMode(false)
        }

        // 关键：在多选模式下锁定 ViewPager2 横向滑动，确保滑动连续多选绝不与切页冲突
        binding.vpLibraryPager.isUserInputEnabled = !enabled

        if (!enabled) {
            slideHelper?.cleanup()
            slideHelper = null
            selectedIds.clear()
        } else {
            val currentHolder = libraryPagerAdapter.getViewHolderForPosition(binding.vpLibraryPager.currentItem)
            currentHolder?.let { holder ->
                val helper = SlideSelectionHelper(
                    context = this,
                    recyclerView = holder.binding.rvPageGrid,
                    isEnabled = { isSelectionMode && !isSortingMode }
                ) { start, end, isSelecting ->
                    val items = holder.displayedItems
                    for (pos in start..end) {
                        if (pos in items.indices) {
                            val item = items[pos]
                            if (isSelecting) {
                                selectedIds.add(item.id)
                            } else {
                                selectedIds.remove(item.id)
                            }
                        }
                    }
                    libraryPagerAdapter.setSelectionState(isSelectionMode, selectedIds)
                    updateBatchActionBar()
                }
                helper.setItemStateProvider { pos ->
                    val items = holder.displayedItems
                    if (pos in items.indices) {
                        selectedIds.contains(items[pos].id)
                    } else {
                        false
                    }
                }
                slideHelper = helper
                holder.binding.rvPageGrid.addOnItemTouchListener(helper)
            }
        }

        binding.btnToggleSelectMode.isSelected = enabled
        binding.btnImport.visibility = if (!enabled && !isSortingMode) View.VISIBLE else View.GONE
        binding.llBatchActionBar.visibility = if (enabled) View.VISIBLE else View.GONE

        libraryPagerAdapter.setSelectionState(isSelectionMode, selectedIds)
        updateBatchActionBar()
    }

    private fun toggleItemSelection(resourceId: Long) {
        if (selectedIds.contains(resourceId)) {
            selectedIds.remove(resourceId)
        } else {
            selectedIds.add(resourceId)
        }
        libraryPagerAdapter.setSelectionState(isSelectionMode, selectedIds)
        updateBatchActionBar()
    }

    private fun updateBatchActionBar() {
        val count = selectedIds.size
        binding.tvSelectedCount.text = "${count}张"

        val hasSelection = count > 0
        binding.btnBatchOperation.isEnabled = hasSelection
        binding.btnBatchDelete.isEnabled = hasSelection
        binding.btnBatchMoveToFront.isEnabled = hasSelection
        binding.btnBatchMoveToBack.isEnabled = hasSelection
        listOf(binding.btnBatchOperation, binding.btnBatchDelete,
            binding.btnBatchMoveToFront, binding.btnBatchMoveToBack).forEach {
            it.alpha = if (hasSelection) 1f else 0.3f
        }

        val visibleIds = currentDisplayedItems.map { it.id }
        val isAllVisibleSelected = visibleIds.isNotEmpty() && visibleIds.all { selectedIds.contains(it) }
        binding.btnBatchSelectAll.isSelected = isAllVisibleSelected
        val selectAllLabel = if (isAllVisibleSelected) "取消全选" else "全选"
        binding.btnBatchSelectAll.contentDescription = selectAllLabel
        binding.btnBatchSelectAll.tooltipText = selectAllLabel
        listOf(binding.btnBatchSelectAll, binding.btnBatchInvertSelection).forEach {
            it.isEnabled = visibleIds.isNotEmpty()
            it.alpha = if (it.isEnabled) 1f else 0.3f
        }
    }

    private fun setupBatchActionBar() {
        binding.btnBatchSelectAll.setOnClickListener {
            val visibleIds = currentDisplayedItems.map { it.id }
            if (visibleIds.isEmpty()) return@setOnClickListener

            val isAllVisibleSelected = visibleIds.all { selectedIds.contains(it) }
            if (isAllVisibleSelected) {
                selectedIds.removeAll(visibleIds.toSet())
            } else {
                selectedIds.addAll(visibleIds)
            }
            libraryPagerAdapter.setSelectionState(isSelectionMode, selectedIds)
            updateBatchActionBar()
        }

        binding.btnBatchInvertSelection.setOnClickListener {
            currentDisplayedItems.forEach { item ->
                if (!selectedIds.remove(item.id)) selectedIds.add(item.id)
            }
            libraryPagerAdapter.setSelectionState(isSelectionMode, selectedIds)
            updateBatchActionBar()
        }
        binding.btnBatchMoveToFront.setOnClickListener { handleBatchMoveToEdge(front = true) }
        binding.btnBatchMoveToBack.setOnClickListener { handleBatchMoveToEdge(front = false) }

        binding.btnBatchOperation.setOnClickListener {
            if (selectedIds.isEmpty()) return@setOnClickListener
            showBatchOperationMenu()
        }

        binding.btnBatchDelete.setOnClickListener {
            showBatchDeleteConfirmDialog()
        }
    }

    private fun showBatchOperationMenu() {
        SuzuActionMenu.show(this, "批量操作", listOf(
            SuzuAction("keywords", "关键词", R.drawable.ic_edit_24) { showBatchKeywordsDialog() },
            SuzuAction("categories", "分组", R.drawable.ic_category_default) { showBatchCategoryDialog() },
            SuzuAction("resize", "调整图片尺寸", R.drawable.ic_resize_24) { showResize(selectedIds.toList()) },
            SuzuAction("export", "导出", R.drawable.ic_export_simple) { handleBatchExport() }
        ))
    }

    private fun showResize(ids: List<Long>, preview: File? = null) {
        val sheet = SuzuSheetDialog(this, if (preview != null) "最大边长" else "最大边长 · ${ids.size} 张", preview)
        val controls = ViewResizeLimitBinding.inflate(sheet.layoutInflater)
        controls.btnApplySide.text = "调整"
        controls.bindLimit(this) { limit ->
            controls.btnApplySide.isEnabled = false
            controls.etMaxSide.isEnabled = false
            val task = lifecycleScope.launch {
                try {
                    val count = LibraryRefurbish(filesDir).resize(database, ids, limit) { done ->
                        controls.root.post { controls.btnApplySide.text = "$done/${ids.size}" }
                    }
                    if (isSelectionMode) setSelectionMode(false)
                    Toast.makeText(this@LibraryActivity, "已调整 $count 张", Toast.LENGTH_SHORT).show()
                } catch (e: IOException) {
                    Toast.makeText(this@LibraryActivity, e.message, Toast.LENGTH_SHORT).show()
                } finally { sheet.dismiss() }
            }
            sheet.setOnDismissListener { task.cancel() }
        }
        sheet.setBody(controls.root)
        sheet.show()
    }

    private fun handleBatchMoveToEdge(front: Boolean) {
        if (selectedIds.isEmpty()) return
        val ids = selectedIds.toSet()
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                database.resourceDao().moveSelectedResourcesToEdge(ids, front)
            }
            val position = if (front) "最前" else "最后"
            Toast.makeText(this@LibraryActivity, "已将 $count 张表情移动到$position", Toast.LENGTH_SHORT).show()
            setSelectionMode(false)
        }
    }

    private fun handleBatchExport() {
        if (selectedIds.isEmpty()) return
        val targetIds = selectedIds.toList()

        lifecycleScope.launch {
            val targets = withContext(Dispatchers.IO) {
                database.resourceDao().getResourcesByIds(targetIds)
            }
            ResourceExportHelper.exportResources(
                context = this@LibraryActivity,
                scope = lifecycleScope,
                resources = targets,
                subFolder = null
            ) { _, _ ->
                setSelectionMode(false)
            }
        }
    }

    private fun showBatchKeywordsDialog() {
        if (selectedIds.isEmpty()) return
        val targetIds = selectedIds.toList()

        val editText = EditText(this).apply {
            hint = "多个关键词用空格分隔"
            setPadding(40, 30, 40, 30)
        }

        AlertDialog.Builder(this)
            .setTitle("批量设置关键词")
            .setMessage("已选择 ${targetIds.size} 张图片，请输入关键词：")
            .setView(editText)
            .setPositiveButton("追加") { _, _ ->
                val input = editText.text.toString()
                if (input.isNotBlank()) {
                    lifecycleScope.launch {
                        val changed = withContext(Dispatchers.IO) {
                            database.resourceDao().batchAppendKeywords(targetIds, input)
                        }
                        Toast.makeText(this@LibraryActivity, "已为 $changed 张表情追加关键词", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNeutralButton("移除") { _, _ ->
                val input = editText.text.toString()
                if (input.isNotBlank()) {
                    lifecycleScope.launch {
                        val changed = withContext(Dispatchers.IO) {
                            database.resourceDao().batchRemoveKeywords(targetIds, input)
                        }
                        Toast.makeText(this@LibraryActivity, "已从 $changed 张表情中移除关键词", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showBatchCategoryDialog() {
        if (selectedIds.isEmpty()) return
        val targetIds = selectedIds.toList()
        val currentSelection = categoryController.currentSelection
        val isSpecificCategory = currentSelection != "ALL"
        val currentCatId = currentSelection.toLongOrNull() ?: 0L

        lifecycleScope.launch {
            val allCats: List<CategoryEntity> = withContext(Dispatchers.IO) {
                database.categoryDao().getAllCategories()
            }
            if (allCats.isEmpty()) {
                Toast.makeText(this@LibraryActivity, "暂无可用分组，请先在分组栏新建分组", Toast.LENGTH_SHORT).show()
                return@launch
            }

            val actions = mutableListOf(
                SuzuAction("add", "添加到分组", R.drawable.ic_library_add_category) {
                    showSelectTargetCategoryDialog(targetIds, allCats)
                }
            )
            if (isSpecificCategory) {
                val catName = withContext(Dispatchers.IO) {
                    database.categoryDao().getCategoryById(currentCatId)?.name ?: "当前分组"
                }
                actions.add(SuzuAction("remove", "从当前分组「$catName」移出", R.drawable.ic_batch_delete, destructive = true) {
                    executeBatchRemoveFromCurrentCategory(targetIds, currentCatId)
                })
            }

            SuzuActionMenu.show(this@LibraryActivity, "批量归类 (${targetIds.size} 项)", actions)
        }
    }

    private fun showSelectTargetCategoryDialog(targetIds: List<Long>, allCats: List<CategoryEntity>) {
        CategoryRows.pickOne(this, lifecycleScope, "选择要添加到的目标分组", allCats) { targetCat ->
            lifecycleScope.launch {
                val addedCount = withContext(Dispatchers.IO) {
                    database.resourceCategoryDao().addResourcesToCategoryBatch(targetIds, targetCat.id)
                }
                Toast.makeText(this@LibraryActivity, "成功将 $addedCount 张表情加入「${targetCat.name}」", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun executeBatchRemoveFromCurrentCategory(targetIds: List<Long>, currentCatId: Long) {
        lifecycleScope.launch {
            val removedCount = withContext(Dispatchers.IO) {
                database.resourceCategoryDao().removeResourcesFromCategoryBatch(currentCatId, targetIds)
            }
            Toast.makeText(this@LibraryActivity, "已从该分组移出 $removedCount 张表情", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showBatchDeleteConfirmDialog() {
        if (selectedIds.isEmpty()) return
        val count = selectedIds.size

        AlertDialog.Builder(this)
            .setTitle("批量删除确认")
            .setMessage("将永久删除 $count 张图片，此操作不可恢复。\n确定继续吗？")
            .setPositiveButton("删除") { _, _ ->
                val targetIds = selectedIds.toList()
                lifecycleScope.launch {
                    val targets = withContext(Dispatchers.IO) {
                        database.resourceDao().getResourcesByIds(targetIds)
                    }
                    ResourceDeleteHelper.deleteResources(
                        context = this@LibraryActivity,
                        scope = lifecycleScope,
                        database = database,
                        resources = targets
                    ) { result ->
                        val message = if (result.isCancelled) {
                            "已删除 ${result.deletedCount} 张图片（已取消，失败 ${result.failedCount} 张）"
                        } else {
                            "已成功删除 ${result.deletedCount} 张图片" +
                                if (result.failedCount > 0) "，失败 ${result.failedCount} 张" else ""
                        }
                        Toast.makeText(this@LibraryActivity, message, Toast.LENGTH_SHORT).show()
                        setSelectionMode(false)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun setupSearchBox() {
        binding.etSearchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchDebounceJob?.cancel()
                searchDebounceJob = lifecycleScope.launch {
                    delay(250)
                    val query = s?.toString()?.trim() ?: ""
                    viewModel.updateSearchQuery(query)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun observeCategories() {
        lifecycleScope.launch {
            database.categoryDao().getAllCategoriesFlow().collectLatest { categories ->
                categoryController.render(categories)
                val selections = categoryController.getOrderedSelections()
                libraryPagerAdapter.setSelections(selections)
                val currentSelection = categoryController.currentSelection
                val pos = libraryPagerAdapter.getPositionForSelection(currentSelection)
                if (pos >= 0 && binding.vpLibraryPager.currentItem != pos) {
                    binding.vpLibraryPager.setCurrentItem(pos, false)
                }
            }
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.filterState.collectLatest { filter ->
                        val count = filter.activeFilterCount
                        if (count > 0) {
                            binding.tvFilterBadge.text = count.toString()
                            binding.tvFilterBadge.visibility = View.VISIBLE
                        } else {
                            binding.tvFilterBadge.visibility = View.GONE
                        }
                    }
                }
            }
        }
    }

    private fun updateTitleAndCount(selection: String, list: List<ResourceEntity>) {
        val title = if (selection == "ALL") {
            "资源库"
        } else {
            val catId = selection.toLongOrNull()
            if (catId != null) {
                categoryController.getCategoryName(catId) ?: "分组"
            } else {
                "分组"
            }
        }
        binding.pageHeading.tvTitle.text = title
        binding.pageHeading.tvSubtitle.text = getString(R.string.suzu_library_count, list.size)
        if (isSelectionMode) {
            updateBatchActionBar()
        }
    }

    private fun switchCategoryView(selection: String) {
        val pos = libraryPagerAdapter.getPositionForSelection(selection)
        if (pos >= 0 && binding.vpLibraryPager.currentItem != pos) {
            binding.vpLibraryPager.setCurrentItem(pos, true)
        }
    }

    private fun showResourceActionDialog(resource: ResourceEntity) {
        lifecycleScope.launch {
            val selection = categoryController.currentSelection
            val catName = if (selection != "ALL") {
                withContext(Dispatchers.IO) { database.categoryDao().getCategoryById(selection.toLongOrNull() ?: 0L)?.name }
            } else null

            val actions = mutableListOf(
                SuzuAction("share", ResourceShareHelper.shareLabel(this@LibraryActivity), R.drawable.ic_share_24,
                    onLongClick = {
                        ResourceShareHelper.toggleFormat(this@LibraryActivity)
                        ResourceShareHelper.shareLabel(this@LibraryActivity)
                    }) { ResourceShareHelper.share(this@LibraryActivity, resource) },
                SuzuAction("detail", "详情", R.drawable.ic_info_24) { openDetailActivity(resource) },
                SuzuAction("keywords", "编辑关键词", R.drawable.ic_edit_24, newGroup = true) { showEditKeywordsDialog(resource) },
                SuzuAction("categories", "分组", R.drawable.ic_category_default) { showCategoryAssignmentDialog(resource) },
                SuzuAction("resize", "调整图片尺寸", R.drawable.ic_resize_24) {
                    showResize(listOf(resource.id), File(resourcesDir, resource.filename))
                },
                SuzuAction("front", "移动到最前", R.drawable.ic_batch_top, newGroup = true) { moveSingleResourceToEdge(resource.id, true) },
                SuzuAction("back", "移动到最后", R.drawable.ic_batch_bottom) { moveSingleResourceToEdge(resource.id, false) },
                SuzuAction("sort", "调整位置", R.drawable.ic_reorder_24) { enterSortingMode() },
                SuzuAction("export", "导出", R.drawable.ic_export_simple, newGroup = true) {
                    ResourceExportHelper.exportResources(this@LibraryActivity, lifecycleScope, listOf(resource), null)
                }
            )
            if (catName != null) {
                actions.add(SuzuAction("cover", "设为「$catName」的图标", R.drawable.ic_home_library) {
                    selection.toLongOrNull()?.let { setResourceAsCategoryIcon(it, resource.id) }
                })
            }
            actions.add(SuzuAction("delete", "删除", R.drawable.ic_batch_delete, destructive = true) { showDeleteConfirmDialog(resource) })
            SuzuActionMenu.show(this@LibraryActivity, resource.filename, actions, File(resourcesDir, resource.filename))
        }
    }

    private fun moveSingleResourceToEdge(id: Long, front: Boolean) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                database.resourceDao().moveSelectedResourcesToEdge(setOf(id), front)
            }
            val position = if (front) "最前" else "最后"
            Toast.makeText(this@LibraryActivity, "已将此表情移动到$position", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showEditKeywordsDialog(resource: ResourceEntity) {
        val editText = EditText(this).apply {
            setText(resource.keywords)
            setSelection(text.length)
            hint = "多个关键词用空格分隔"
            setPadding(40, 30, 40, 30)
        }

        AlertDialog.Builder(this)
            .setTitle("编辑关键词")
            .setMessage("输入关键词（多个词用空格分隔）：")
            .setView(editText)
            .setPositiveButton("保存") { _, _ ->
                val normalized = KeywordUtils.normalize(editText.text.toString())
                lifecycleScope.launch(Dispatchers.IO) {
                    database.resourceDao().updateKeywords(resource.id, normalized)
                    TestLog.i(MODULE, "已更新资源关键词: ID=${resource.id}, keywords='$normalized'")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun setResourceAsCategoryIcon(catId: Long, resId: Long) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val cat = database.categoryDao().getCategoryById(catId)
                if (cat != null) database.categoryDao().updateCategory(cat.copy(iconPath = "res:$resId"))
            }
        }
    }

    private fun showCategoryAssignmentDialog(resource: ResourceEntity) {
        lifecycleScope.launch {
            val allCats: List<CategoryEntity> = withContext(Dispatchers.IO) {
                database.categoryDao().getAllCategories()
            }
            if (allCats.isEmpty()) {
                AlertDialog.Builder(this@LibraryActivity)
                    .setTitle("分组")
                    .setMessage("暂无任何自定义分组，请先在顶部「+」创建分组")
                    .setPositiveButton("确定", null)
                    .show()
                return@launch
            }

            showMultiChoiceCategoryDialog(resource.id, allCats)
        }
    }

    private suspend fun showMultiChoiceCategoryDialog(resourceId: Long, allCats: List<CategoryEntity>) {
        val currentAssignedCatIds = withContext(Dispatchers.IO) {
            database.resourceCategoryDao().getCategoryIdsByResourceId(resourceId).toSet()
        }
        CategoryRows.pickMany(this, lifecycleScope, "归类表情", allCats, currentAssignedCatIds) {
            saveCategoryAssignments(resourceId, allCats, it)
        }
    }

    private fun saveCategoryAssignments(resourceId: Long, allCats: List<CategoryEntity>, chosen: Set<Long>) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val rcDao = database.resourceCategoryDao()
                val currentIds = rcDao.getCategoryIdsByResourceId(resourceId).toSet()
                database.withTransaction {
                    for (category in allCats) {
                        val catId = category.id
                        val isChecked = catId in chosen
                        if (isChecked && !currentIds.contains(catId)) {
                            val maxSort = rcDao.getMaxSortOrderForCategory(catId) ?: 0
                            rcDao.addResourceToCategory(ResourceCategoryEntity(resourceId, catId, maxSort + 1))
                        } else if (!isChecked && currentIds.contains(catId)) {
                            rcDao.removeResourceFromCategory(resourceId, catId)
                        }
                    }
                }
            }
        }
    }

    private fun showDeleteConfirmDialog(resource: ResourceEntity) {
        AlertDialog.Builder(this)
            .setTitle("删除资源")
            .setMessage("确定彻底删除此表情包吗？(将同步清理数据库与本地文件)")
            .setPositiveButton("删除") { _, _ -> deleteResource(resource) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteResource(resource: ResourceEntity) {
        ResourceDeleteHelper.deleteResources(
            context = this,
            scope = lifecycleScope,
            database = database,
            resources = listOf(resource)
        ) { result ->
            if (result.deletedCount > 0) {
                Toast.makeText(this, "已删除此表情", Toast.LENGTH_SHORT).show()
            } else if (result.isCancelled) {
                Toast.makeText(this, "已取消删除", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "删除失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        slideHelper?.cleanup()
    }

    override fun onDestroy() {
        if (::categoryController.isInitialized) categoryController.destroy()
        if (::libraryPagerAdapter.isInitialized) libraryPagerAdapter.clear()
        super.onDestroy()
        slideHelper?.cleanup()
    }
}
