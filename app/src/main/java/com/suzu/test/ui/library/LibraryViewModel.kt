package com.suzu.test.ui.library

import androidx.lifecycle.ViewModel
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.resource.KeywordUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModel(
    private val database: SuzuDatabase
) : ViewModel() {

    private val _filterState = MutableStateFlow(FilterState())
    val filterState: StateFlow<FilterState> = _filterState.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    fun updateFilterState(state: FilterState) {
        _filterState.value = state
    }

    fun clearFilterState() {
        _filterState.value = FilterState()
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun getCategoryFlow(selection: String): Flow<List<ResourceEntity>> {
        val catId = if (selection == "ALL") 0L else (selection.toLongOrNull() ?: 0L)
        val filteredDbFlow = _filterState.flatMapLatest { filter ->
            database.resourceDao().getFilteredResourcesFlow(
                noKw = filter.noKwParam,
                noCat = filter.noCatParam,
                anim = filter.animParam,
                catId = catId
            )
        }
        return combine(filteredDbFlow, _searchQuery) { list, query ->
            if (query.isBlank()) {
                list
            } else {
                KeywordUtils.filterAndSort(list, query)
            }
        }.flowOn(Dispatchers.Default)
    }
}
