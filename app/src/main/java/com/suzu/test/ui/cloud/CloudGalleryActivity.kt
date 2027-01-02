package com.suzu.test.ui.cloud

import android.graphics.Bitmap
import android.os.Bundle
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.suzu.test.R
import com.suzu.test.databinding.ActivityCloudGalleryBinding
import com.suzu.test.databinding.ItemHomeRecentThumbBinding
import com.suzu.test.resource.KeywordUtils
import com.suzu.test.resource.sync.SyncLibrary
import com.suzu.test.resource.sync.SyncResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class CloudGalleryActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ui = ActivityCloudGalleryBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ui.heading.btnBack.setOnClickListener { finish() }
        ui.heading.tvTitle.text = "云端图库"
        fun open() {
            ui.error.isVisible = false
            ui.progress.isVisible = true
            lifecycleScope.launch {
                val gallery = try {
                    CloudSession.get(application).browse()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ui.progress.visibility = View.INVISIBLE
                    ui.error.isVisible = true
                    ui.reason.text = if (e is IOException && e !is java.net.SocketException &&
                        e !is java.net.UnknownHostException && e !is java.net.SocketTimeoutException)
                        e.message else "无法读取云端图库。"
                    return@launch
                }
                CloudGalleryGrid(this@CloudGalleryActivity, ui, gallery.library, gallery::load)
            }
        }
        ui.retry.setOnClickListener { open() }
        open()
    }
}

/** Keep just the current snapshot, a small thumbnail cache and one active request. */
internal class CloudGalleryGrid(
    private val activity: AppCompatActivity,
    private val ui: ActivityCloudGalleryBinding,
    private val library: SyncLibrary,
    private val load: suspend (List<String>, Int) -> Map<String, Bitmap>
) : RecyclerView.Adapter<CloudGalleryGrid.Tile>() {
    internal class Tile(val view: ItemHomeRecentThumbBinding) : RecyclerView.ViewHolder(view.root)

    private val layout = GridLayoutManager(activity, 4)
    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val requests = MutableStateFlow(0)
    private var filtering: Job? = null
    private var rows = emptyList<SyncResource>()
    private var preview: Pair<String, ImageView>? = null
    private var dialog: AlertDialog? = null

    init {
        ui.progress.visibility = View.INVISIBLE
        ui.grid.layoutManager = layout
        ui.grid.adapter = this
        ui.search.isVisible = true
        ui.tabs.isVisible = true
        ui.tabs.addTab(ui.tabs.newTab().setText("全部"))
        library.categories.forEach { ui.tabs.addTab(ui.tabs.newTab().setText(it.name)) }
        ui.tabs.addTab(ui.tabs.newTab().setText("未分类"))
        ui.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = filter()
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        ui.search.doAfterTextChanged { filter() }
        ui.retry.setOnClickListener {
            ui.error.isVisible = false
            ui.grid.doOnNextLayout { requests.value++ }
        }
        ui.grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            private var first = RecyclerView.NO_POSITION
            override fun onScrollStateChanged(view: RecyclerView, newState: Int) { requests.value++ }
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
                val position = layout.findFirstVisibleItemPosition()
                if (position != first && view.scrollState == RecyclerView.SCROLL_STATE_IDLE) requests.value++
                first = position
            }
        })
        activity.lifecycleScope.launch {
            try {
                activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    requests.collectLatest { render() }
                }
            } finally {
                dialog?.dismiss()
                cache.evictAll()
            }
        }
        filter()
    }

    private fun filter() {
        filtering?.cancel()
        ui.error.isVisible = false
        ui.grid.stopScroll()
        val tab = ui.tabs.selectedTabPosition
        val group = library.categories.getOrNull(tab - 1)
        val terms = KeywordUtils.parse(ui.search.text.toString())
        filtering = activity.lifecycleScope.launch {
            rows = withContext(Dispatchers.Default) {
                library.resources.filter { item ->
                    val matches = when {
                        tab == 0 -> true
                        group == null -> item.categories.isEmpty()
                        else -> group.id in item.categories
                    }
                    matches && terms.all { term -> item.keywords.any { it.contains(term, ignoreCase = true) } }
                }
            }
            ui.heading.tvSubtitle.isVisible = true
            ui.heading.tvSubtitle.text = activity.getString(R.string.suzu_library_count, rows.size)
            ui.empty.isVisible = rows.isEmpty()
            ui.empty.text = if (library.resources.isEmpty()) "云端图库为空" else "没有符合条件的表情"
            notifyDataSetChanged()
            ui.grid.scrollToPosition(0)
            ui.grid.doOnNextLayout { requests.value++ }
        }
    }

    override fun getItemCount() = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Tile =
        Tile(ItemHomeRecentThumbBinding.inflate(LayoutInflater.from(activity), parent, false).apply {
            ivRecentThumb.scaleType = ImageView.ScaleType.FIT_CENTER
        })

    override fun onBindViewHolder(holder: Tile, position: Int) {
        val item = rows[position]
        holder.view.ivRecentThumb.setImageBitmap(cache.get(item.key))
        holder.view.ivRecentThumb.contentDescription = item.keywords.joinToString("、").ifEmpty { "表情" }
        holder.view.root.setOnClickListener { enlarge(item) }
    }

    private suspend fun render() {
        val detail = preview
        if (detail == null && ui.grid.scrollState != RecyclerView.SCROLL_STATE_IDLE) return
        try {
            if (detail != null) {
                val (key, image) = detail
                val bitmap = load(listOf(key), 960)[key] ?: throw IOException()
                image.setImageBitmap(bitmap)
                dialog?.setTitle("表情预览")
                return
            }
            val first = layout.findFirstVisibleItemPosition()
            val last = layout.findLastVisibleItemPosition()
            if (first < 0 || last !in rows.indices) return
            val snapshot = rows
            val missing = mutableListOf<String>()
            for (position in first..last) {
                val key = snapshot[position].key
                val bitmap = cache.get(key)
                if (bitmap == null) missing.add(key)
                else (ui.grid.findViewHolderForAdapterPosition(position) as? Tile)?.view?.ivRecentThumb?.setImageBitmap(bitmap)
            }
            if (missing.isEmpty()) return
            ui.progress.isVisible = true
            for (batch in missing.chunked(10)) {
                val results = load(batch, 192)
                if (rows !== snapshot) return
                results.forEach { (key, bitmap) -> cache.put(key, bitmap) }
                for (position in first..last) {
                    val tile = ui.grid.findViewHolderForAdapterPosition(position) as? Tile ?: continue
                    val bitmap = results[snapshot[position].key] ?: continue
                    tile.view.ivRecentThumb.setImageBitmap(bitmap)
                }
                if (results.size != batch.size) showError()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (detail == null) showError() else dialog?.setTitle("无法加载大图")
        } finally {
            ui.progress.visibility = View.INVISIBLE
        }
    }

    private fun showError() {
        ui.error.isVisible = true
        ui.reason.text = "部分图片无法加载。"
    }

    private fun enlarge(item: SyncResource) {
        val image = ImageView(activity).apply {
            adjustViewBounds = true
            minimumHeight = (160 * resources.displayMetrics.density).toInt()
            maxHeight = resources.displayMetrics.heightPixels / 2
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(cache.get(item.key))
        }
        val groups = library.categories.filter { it.id in item.categories }.joinToString("、") { it.name }
        val keywords = item.keywords.joinToString("、")
        preview = item.key to image
        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("正在加载大图…")
            .setMessage("分组：${groups.ifEmpty { "未分类" }}\n关键词：${keywords.ifEmpty { "无" }}")
            .setView(image)
            .setPositiveButton("关闭", null)
            .setOnDismissListener {
                dialog = null
                preview = null
                requests.value++
            }.show()
        requests.value++
    }
}
