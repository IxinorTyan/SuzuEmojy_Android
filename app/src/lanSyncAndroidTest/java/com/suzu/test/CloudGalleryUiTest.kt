package com.suzu.test

import android.graphics.Bitmap
import android.view.View
import com.bumptech.glide.load.resource.gif.GifDrawable
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.suzu.test.databinding.ActivityCloudGalleryBinding
import com.suzu.test.resource.sync.SyncCategory
import com.suzu.test.resource.sync.SyncLibrary
import com.suzu.test.resource.sync.SyncResource
import com.suzu.test.ui.cloud.CloudGalleryGrid
import com.suzu.test.ui.cloud.CloudGalleryModel
import com.suzu.test.ui.exchange.ExchangeActivity
import kotlinx.coroutines.delay
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CloudGalleryUiTest {
    companion object {
        const val ANIMATED = "R0lGODlhBgAFAIEAAMg8tAAAAAAAAAAAACH/C05FVFNDQVBFMi4wAwEAAAAh+QQACQAAACwAAAAABgAFAAAIDAABCBxIsKDBgwIDAgAh+QQBDwABACwAAAAABgAFAIEoZCgAAAAAAAAAAAAIDAABCBxIsKDBgwIDAgA7"
    }

    @Test fun loadsOnlyVisibleRowsAndFiltersInCloudOrder() {
        val rows = List(500) { i ->
            SyncResource("image$i", listOf("Cat", "tag$i"), if (i % 2 == 0) listOf("g") else emptyList())
        }
        val library = SyncLibrary(listOf(SyncCategory("g", "收藏", null)), rows)
        val requests = mutableListOf<List<String>>()
        val large = mutableListOf<String>()
        val sample = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        var running = false
        var failFirst = true
        ActivityScenario.launch(ExchangeActivity::class.java).use { screen ->
            lateinit var ui: ActivityCloudGalleryBinding
            screen.onActivity {
                ui = ActivityCloudGalleryBinding.inflate(it.layoutInflater)
                it.setContentView(ui.root)
                val grid = CloudGalleryGrid(it, ui, library, CloudGalleryModel(),
                    isGif = { key -> key == "image0" }, local = { emptyMap() },
                    loadVisible = { keys, _, show ->
                        assertFalse("Overlapping batches", running)
                        running = true
                        try {
                            delay(10)
                            if (failFirst) {
                                failFirst = false
                                throw java.io.IOException()
                            }
                            requests.add(keys)
                            for (key in keys) show(key, sample)
                        } finally {
                            running = false
                        }
                    }, gif = { android.util.Base64.decode(ANIMATED, 0) }) { keys, _ ->
                    large.addAll(keys)
                    keys.associateWith { sample }
                }
                it.onBackPressedDispatcher.addCallback(it, grid.detailBack)
            }
            fun await(label: String, done: () -> Boolean) {
                for (i in 1..150) {
                    var ready = false
                    screen.onActivity { ready = done() }
                    if (ready) return
                    Thread.sleep(25)
                }
                fail(label)
            }
            await("Missing load error") { ui.retry.isShown }
            screen.onActivity { ui.retry.performClick() }
            await("Grid did not load") { requests.isNotEmpty() && !ui.progress.isShown }
            screen.onActivity {
                assertTrue(requests.flatten().size < 100)
                assertEquals("image0", requests.first().first())
                assertTrue(ui.grid.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<View>(R.id.tvBadge).isShown)
                assertFalse(ui.grid.findViewHolderForAdapterPosition(1)!!.itemView.findViewById<View>(R.id.tvBadge).isShown)
                ui.grid.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
            }
            val frames = mutableSetOf<Int>()
            await("GIF never advanced") {
                val gif = ui.large.drawable as? GifDrawable
                if (gif != null && gif.frameIndex >= 0) frames.add(gif.frameIndex)
                frames.size > 1
            }
            screen.onActivity {
                val gif = ui.large.drawable as GifDrawable
                it.onBackPressedDispatcher.onBackPressed()
                assertFalse(gif.isRunning)
                assertNull(ui.large.drawable)
                ui.grid.scrollToPosition(499)
            }
            await("Last row did not load") { "image499" in requests.flatten() }
            screen.onActivity {
                ui.tabs.getTabAt(1)!!.select()
                ui.search.setText("cat TAG497")
            }
            await("Empty category did not render") { ui.empty.isShown }
            screen.onActivity { ui.tabs.getTabAt(2)!!.select() }
            await("Uncategorized filter") { ui.grid.adapter?.itemCount == 1 && ui.grid.findViewHolderForAdapterPosition(0) != null }
            screen.onActivity {
                assertEquals("共 1 张", ui.heading.tvSubtitle.text.toString())
                ui.grid.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
            }
            await("No detail request") { large.isNotEmpty() }
            screen.onActivity {
                assertEquals(listOf("image497"), large)
                assertTrue(ui.detail.isShown)
                assertTrue(ui.metadata.text.contains("tag497"))
                it.onBackPressedDispatcher.onBackPressed()
                assertFalse(ui.detail.isShown)
                assertEquals(2, ui.tabs.selectedTabPosition)
                assertEquals("cat TAG497", ui.search.text.toString())
            }
        }
    }
}
