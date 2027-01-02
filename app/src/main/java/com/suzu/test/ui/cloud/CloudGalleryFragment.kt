package com.suzu.test.ui.cloud

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.request.target.DrawableImageViewTarget
import com.google.android.material.tabs.TabLayout
import com.suzu.test.R
import com.suzu.test.databinding.ActivityCloudGalleryBinding
import com.suzu.test.databinding.ItemLibraryGridBinding
import com.suzu.test.resource.KeywordUtils
import com.suzu.test.resource.sync.CloudGallery
import com.suzu.test.resource.sync.SyncLibrary
import com.suzu.test.resource.sync.SyncResource
import com.suzu.test.ui.library.loadThumbnail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class CloudGalleryModel : ViewModel() {
    internal var gallery: CloudGallery? = null
    internal var tab = 0
    internal var enlarged: String? = null
}

class CloudGalleryFragment : Fragment(R.layout.activity_cloud_gallery) {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ui = ActivityCloudGalleryBinding.bind(view)
        val model = ViewModelProvider(this)[CloudGalleryModel::class.java]
        ui.heading.btnBack.setOnClickListener { requireActivity().onBackPressedDispatcher.onBackPressed() }
        ui.heading.tvTitle.text = "云端图库"
        fun open() {
            ui.error.isVisible = false
            ui.progress.isVisible = true
            viewLifecycleOwner.lifecycleScope.launch {
                val gallery = try {
                    model.gallery ?: CloudSession.get(requireActivity().application).browse().also { model.gallery = it }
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
                val grid = CloudGalleryGrid(viewLifecycleOwner, ui, gallery.library, model,
                    gallery::isGif, gallery::local, gallery::loadVisible, gallery::gif, gallery::load)
                requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, grid.detailBack)
            }
        }
        ui.retry.setOnClickListener { open() }
        open()
    }
}

internal class CloudGalleryGrid(
    private val owner: LifecycleOwner,
    private val ui: ActivityCloudGalleryBinding,
    private val library: SyncLibrary,
    private val model: CloudGalleryModel,
    private val isGif: (String) -> Boolean,
    private val local: suspend (List<String>) -> Map<String, File>,
    private val loadVisible: suspend (List<String>, Int, suspend (String, Bitmap) -> Unit) -> Unit,
    private val gif: suspend (String) -> ByteArray,
    private val load: suspend (List<String>, Int) -> Map<String, Bitmap>
) : RecyclerView.Adapter<CloudGalleryGrid.Tile>() {
    internal class Tile(val view: ItemLibraryGridBinding) : RecyclerView.ViewHolder(view.root)

    private val layout = GridLayoutManager(ui.root.context, 4)
    private val requests = MutableStateFlow(0)
    private val localFiles = mutableMapOf<String, File>()
    private var filtering: Job? = null
    private var rows = emptyList<SyncResource>()
    private var firstFilter = true

    // Remote thumbnails only. Local files use the library's Glide pipeline.
    private companion object {
        val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
        }
    }

    val detailBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            isEnabled = false
            model.enlarged = null
            ui.error.isVisible = false
            ui.detail.isVisible = false
            ui.grid.visibility = View.VISIBLE
            Glide.with(ui.large).clear(ui.large)
            ui.large.setImageDrawable(null)
            ui.search.isVisible = true
            ui.tabs.isVisible = true
            ui.heading.tvTitle.text = "云端图库"
            ui.heading.tvSubtitle.isVisible = true
            ui.grid.doOnNextLayout { requests.value++ }
        }
    }

    init {
        ui.progress.visibility = View.INVISIBLE
        ui.grid.layoutManager = layout
        stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
        ui.grid.adapter = this
        ui.search.isVisible = true
        ui.tabs.isVisible = true
        ui.tabs.addTab(ui.tabs.newTab().setText("全部"))
        library.categories.forEach { ui.tabs.addTab(ui.tabs.newTab().setText(it.name)) }
        ui.tabs.addTab(ui.tabs.newTab().setText("未分类"))
        ui.tabs.getTabAt(model.tab)?.select()
        ui.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                model.tab = tab.position
                filter()
            }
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
            override fun onScrollStateChanged(view: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE && model.enlarged == null) requests.value++
            }
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
                val position = layout.findFirstVisibleItemPosition()
                if (position != first && model.enlarged == null) requests.value++
                first = position
            }
        })
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // A blocking HTTP read for the old viewport must not delay local tiles in the new one.
                var active: Job? = null
                requests.collect { sequence ->
                    active?.cancel()
                    ui.progress.visibility = View.INVISIBLE
                    active = launch { render(sequence) }
                }
            }
        }
        filter()
        model.enlarged?.let { key -> library.resources.find { it.key == key }?.let(::enlarge) }
    }

    private fun filter() {
        filtering?.cancel()
        ui.grid.stopScroll()
        val tab = ui.tabs.selectedTabPosition
        val group = library.categories.getOrNull(tab - 1)
        val terms = KeywordUtils.parse(ui.search.text.toString())
        filtering = owner.lifecycleScope.launch {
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
            ui.heading.tvSubtitle.isVisible = model.enlarged == null
            ui.heading.tvSubtitle.text = ui.root.context.getString(R.string.suzu_library_count, rows.size)
            ui.empty.isVisible = rows.isEmpty()
            ui.empty.text = if (library.resources.isEmpty()) "云端图库为空" else "没有符合条件的表情"
            notifyDataSetChanged()
            if (!firstFilter) ui.grid.scrollToPosition(0)
            firstFilter = false
            if (model.enlarged == null) ui.grid.doOnNextLayout { requests.value++ }
        }
    }

    override fun getItemCount() = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Tile =
        Tile(ItemLibraryGridBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Tile, position: Int) {
        val item = rows[position]
        val tile = holder.view
        Glide.with(tile.root.context).clear(tile.ivThumbnail)
        val file = localFiles[item.key]
        if (file != null) tile.loadThumbnail(file) else tile.ivThumbnail.setImageBitmap(cache.get(item.key))
        tile.ivThumbnail.contentDescription = item.keywords.joinToString("、").ifEmpty { "表情" }
        tile.tvBadge.isVisible = isGif(item.key)
        tile.root.setOnClickListener { enlarge(item) }
    }

    override fun onViewRecycled(holder: Tile) {
        Glide.with(holder.itemView.context).clear(holder.view.ivThumbnail)
    }

    private suspend fun render(sequence: Int) {
        val detail = model.enlarged
        try {
            if (detail != null) {
                ui.progress.isVisible = true
                if (isGif(detail)) {
                    val data = gif(detail)
                    if (model.enlarged != detail) return
                    Glide.with(ui.large).asDrawable().load(data).fitCenter().override(960)
                        .diskCacheStrategy(DiskCacheStrategy.NONE).skipMemoryCache(true)
                        .placeholder(ui.large.drawable)
                        .into(object : DrawableImageViewTarget(ui.large) {
                            override fun onLoadFailed(errorDrawable: Drawable?) {
                                super.onLoadFailed(errorDrawable)
                                showError()
                            }
                        })
                    return
                }
                val bitmap = load(listOf(detail), 960)[detail] ?: throw IOException()
                ui.large.setImageBitmap(bitmap)
                return
            }
            val first = layout.findFirstVisibleItemPosition()
            val last = layout.findLastVisibleItemPosition()
            if (first < 0 || last !in rows.indices) return
            val snapshot = rows
            val positions = (first..last).associateBy { snapshot[it].key }
            fun tile(key: String): ItemLibraryGridBinding? {
                if (rows !== snapshot) return null
                val position = positions.getValue(key)
                return (ui.grid.findViewHolderForAdapterPosition(position) as? Tile)?.view
            }
            val missing = positions.keys.filter { it !in localFiles && cache.get(it) == null }
            if (missing.isEmpty()) return
            val files = local(missing)
            localFiles.putAll(files)
            for ((key, file) in files) tile(key)?.loadThumbnail(file)
            val remote = missing - files.keys
            if (remote.isEmpty() || ui.grid.scrollState != RecyclerView.SCROLL_STATE_IDLE) return
            ui.progress.isVisible = true
            var delivered = 0
            loadVisible(remote, 250) { key, image ->
                cache.put(key, image)
                tile(key)?.ivThumbnail?.setImageBitmap(image)
                delivered++
            }
            if (delivered < remote.size) showError()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            showError()
        } finally {
            if (sequence == requests.value) ui.progress.visibility = View.INVISIBLE
        }
    }

    private fun showError() {
        ui.error.isVisible = true
        ui.reason.text = if (model.enlarged == null) "部分图片无法加载。" else "无法加载大图。"
    }

    private fun enlarge(item: SyncResource) {
        ui.grid.stopScroll()
        ui.search.clearFocus()
        androidx.core.view.SoftwareKeyboardControllerCompat(ui.search).hide()
        ui.error.isVisible = false
        ui.search.isVisible = false
        ui.tabs.isVisible = false
        ui.heading.tvSubtitle.isVisible = false
        ui.heading.tvTitle.text = if (isGif(item.key)) "表情预览 · GIF" else "表情预览"
        ui.large.setImageBitmap(cache.get(item.key))
        val groups = library.categories.filter { it.id in item.categories }.joinToString("、") { it.name }
        val keywords = item.keywords.joinToString("、")
        ui.metadata.text = "分组：${groups.ifEmpty { "未分类" }}\n关键词：${keywords.ifEmpty { "无" }}"
        model.enlarged = item.key
        ui.grid.visibility = View.INVISIBLE
        ui.detail.isVisible = true
        detailBack.isEnabled = true
        requests.value++
    }
}
