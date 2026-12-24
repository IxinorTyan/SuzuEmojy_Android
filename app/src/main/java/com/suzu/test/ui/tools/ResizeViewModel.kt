package com.suzu.test.ui.tools

import android.app.Application
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.resource.LibraryRefurbish
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import java.io.IOException

class ResizeViewModel(application: Application) : AndroidViewModel(application) {
    private val database = DatabaseProvider.getDatabase(application)
    val category = MutableStateFlow(0L)
    val selected = mutableSetOf<Long>()
    val progress = MutableStateFlow<Int?>(null)

    suspend fun categories() = database.categoryDao().getAllCategories()

    // Suspend the gallery query during a batch instead of reloading it after each row.
    @OptIn(ExperimentalCoroutinesApi::class)
    val images = combine(category, progress) { id, done -> id.takeIf { done == null } }
        .distinctUntilChanged().flatMapLatest { id ->
            if (id == null) emptyFlow()
            else database.resourceDao().getFilteredResourcesFlow(
                noKw = 0, noCat = if (id == -1L) 1 else 0, anim = 0, catId = id.coerceAtLeast(0))
        }

    fun resize(limit: Int) {
        val app = getApplication<Application>()
        val ids = selected.toList()
        progress.value = 0
        viewModelScope.launch {
            try {
                val count = LibraryRefurbish(app.filesDir).resize(database, ids, limit) { progress.value = it }
                selected.clear()
                Toast.makeText(app, "已调整 $count 张", Toast.LENGTH_SHORT).show()
            } catch (e: IOException) {
                Toast.makeText(app, e.message, Toast.LENGTH_SHORT).show()
            } finally {
                progress.value = null
            }
        }
    }
}
