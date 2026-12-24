package com.suzu.test.ui.tools

import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.suzu.test.R
import com.suzu.test.databinding.ActivityResizeBinding
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.ui.components.CategoryRow
import com.suzu.test.ui.components.CategoryRowAdapter
import com.suzu.test.ui.components.bindLimit
import com.suzu.test.ui.library.LibraryAdapter
import com.suzu.test.ui.picker.SlideSelectionHelper
import kotlinx.coroutines.launch
import java.io.File

class ResizeActivity : AppCompatActivity() {
    private lateinit var binding: ActivityResizeBinding
    private val model: ResizeViewModel by viewModels()
    private lateinit var adapter: LibraryAdapter
    private lateinit var slide: SlideSelectionHelper
    private var images: List<ResourceEntity>? = null
    private var filtering = true
    private val editable get() = !filtering && model.progress.value == null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityResizeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.header.onBack { finish() }
        setupGrid()
        setupFilters()
        binding.btnSelectAll.setOnClickListener {
            if (model.selected.size == adapter.itemCount) model.selected.clear()
            else adapter.currentList.mapTo(model.selected) { it.id }
            updateActions()
        }
        binding.target.bindLimit(this) { limit ->
            if (editable && model.selected.isNotEmpty()) model.resize(limit)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.images.collect { images = it; filter() } }
                launch { model.progress.collect { done ->
                    binding.spinnerScope.isEnabled = done == null
                    binding.minSide.isEnabled = done == null
                    binding.maxSide.isEnabled = done == null
                    binding.btnReset.isEnabled = done == null
                    binding.target.etMaxSide.isEnabled = done == null
                    updateActions()
                } }
            }
        }
    }

    private fun setupGrid() {
        adapter = LibraryAdapter(File(filesDir, "resources"), showDimensions = true, onItemSelectToggle = { item ->
            if (editable) {
                if (!model.selected.add(item.id)) model.selected.remove(item.id)
                updateActions()
            }
        })
        val grid = binding.grid
        grid.adapter = adapter
        grid.layoutManager = GridLayoutManager(this, (resources.configuration.screenWidthDp / 110).coerceIn(3, 6))
        slide = SlideSelectionHelper(this, grid, { editable }) { start, end, selecting ->
            var changed = false
            for (pos in start..end) {
                val id = adapter.currentList.getOrNull(pos)?.id ?: continue
                val updated = if (selecting) model.selected.add(id) else model.selected.remove(id)
                if (updated) changed = true
            }
            if (changed) updateActions()
        }
        slide.setItemStateProvider { adapter.currentList.getOrNull(it)?.id in model.selected }
        grid.addOnItemTouchListener(slide)
    }

    private fun setupFilters() {
        lifecycleScope.launch {
            val categories = model.categories()
            val ids = listOf(0L, -1L) + categories.map { it.id }
            binding.spinnerScope.adapter = CategoryRowAdapter(lifecycleScope, listOf(
                CategoryRow("全部资源", symbol = R.drawable.ic_home_library),
                CategoryRow("未分类", symbol = R.drawable.ic_category_default)
            ) + categories.map(::CategoryRow))
            binding.spinnerScope.setSelection(ids.indexOf(model.category.value).coerceAtLeast(0))
            binding.spinnerScope.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (model.category.value == ids[position]) return
                    images = null
                    filtering = true
                    updateActions()
                    model.category.value = ids[position]
                }
            }
        }
        binding.minSide.doAfterTextChanged { filter() }
        binding.maxSide.doAfterTextChanged { filter() }
        binding.btnReset.setOnClickListener {
            binding.spinnerScope.setSelection(0)
            binding.minSide.text.clear()
            binding.maxSide.text.clear()
        }
    }

    private fun filter() {
        val items = images ?: return
        val min = binding.minSide.text.toString().ifEmpty { "1" }.toIntOrNull() ?: 0
        val max = binding.maxSide.text.toString().ifEmpty { Int.MAX_VALUE.toString() }.toIntOrNull() ?: 0
        val matches = if (min in 1..max) items.filter { maxOf(it.width, it.height) in min..max } else emptyList()
        filtering = true
        updateActions()
        adapter.submitList(matches) {
            if (images !== items || model.progress.value != null) return@submitList
            filtering = false
            if (model.selected.isNotEmpty()) model.selected.retainAll(matches.mapTo(hashSetOf()) { it.id })
            binding.empty.isVisible = matches.isEmpty()
            updateActions()
        }
    }

    private fun updateActions() {
        val count = adapter.itemCount
        val selected = model.selected.size
        val done = model.progress.value
        binding.status.text = "共 $count 张，已选 $selected 张"
        binding.btnSelectAll.text = if (selected == count && count > 0) "取消全选" else "全选"
        binding.btnSelectAll.isEnabled = editable && count > 0
        binding.target.btnApplySide.apply {
            text = if (done == null) "调整" else "$done/$selected"
            isEnabled = editable && selected > 0
            alpha = if (isEnabled || done != null) 1f else 0.45f
        }
        if (done == null && !filtering) adapter.setSelectionState(true, model.selected)
    }

    override fun onDestroy() {
        slide.cleanup()
        super.onDestroy()
    }
}
