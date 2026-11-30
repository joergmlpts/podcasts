package org.joergmlpts.podcasts.ui.screens.grid

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import org.joergmlpts.podcasts.data.api.PodcastSearchResult
import org.joergmlpts.podcasts.data.local.PodcastEntity
import org.joergmlpts.podcasts.data.repository.PodcastRepository
import org.joergmlpts.podcasts.ui.filterByTitle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

const val launchRefreshDelayMs = 2_000L // how long the app waits after launch before re-reading every feed

data class AddFeedDialogState(
    val isOpen: Boolean = false,
    val searchQuery: String = "",
    val isSearching: Boolean = false,
    val searchResults: List<PodcastSearchResult> = emptyList(),
    val subscribingFeedUrl: String? = null,
    val error: String? = null,
)

class PodcastGridViewModel(
    private val repository: PodcastRepository
) : ViewModel() {

    // The title filter this screen is showing. Blank means "no filter": the grid shows every
    // subscription. It is deliberately this screen's own - a podcast's episode screen keeps a
    // separate filter, and this one is dropped as soon as the listener leaves the grid for one.
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    // Subscriptions whose title contains the filter, in the database's alphabetical order. The
    // Room query is untouched: the rows are already delivered as a complete list, so filtering is
    // a pass over data that is in memory anyway, and it re-runs on every keystroke without another
    // read of the database.
    val podcasts: StateFlow<List<PodcastEntity>> = combine(
        repository.allPodcasts,
        _searchQuery,
    ) { all, query ->
        all.filterByTitle(query, PodcastEntity::title)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = emptyList()
    )

    val downloadedPodcastIds: StateFlow<Set<String>> = repository.downloadedPodcastIds
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptySet()
        )

    private val _isRefreshing = MutableStateFlow(value = false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _addDialogState = MutableStateFlow(AddFeedDialogState())
    val addDialogState: StateFlow<AddFeedDialogState> = _addDialogState.asStateFlow()

    private var searchJob: Job? = null

    init {
        // Implicit Launch Refresh: on app launch, after a 2 second delay, every subscribed feed is
        // re-read, so new episodes appear without the listener pressing the refresh button. The delay
        // is what keeps the grid painting first and the network work after it.
        viewModelScope.launch {
            delay(launchRefreshDelayMs.milliseconds)
            _isRefreshing.value = true
            try {
                repository.refreshAllFeeds()
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun manualRefresh() {
        viewModelScope.launch {
            if (_isRefreshing.value) return@launch
            _isRefreshing.value = true
            try {
                repository.refreshAllFeeds()
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    /**
     * Drops the title filter when the listener taps into a podcast's episode screen.
     *
     * Done on the way out rather than on the way back: the in-bar arrow, the predictive back
     * gesture and the three-button back key all return to the grid, but only the first of them
     * runs a callback this app owns. Clearing when the grid is left covers all three, so coming
     * back always shows every subscription again.
     */
    fun clearSearchQuery() {
        _searchQuery.value = ""
    }

    fun openAddDialog() {
        _addDialogState.value = AddFeedDialogState(isOpen = true)
    }

    fun closeAddDialog() {
        searchJob?.cancel()
        _addDialogState.value = AddFeedDialogState(isOpen = false)
    }

    fun onSearchQueryChange(query: String) {
        _addDialogState.value = _addDialogState.value.copy(
            searchQuery = query,
            error = null
        )

        searchJob?.cancel()
        if (query.trim().isBlank()) {
            _addDialogState.value = _addDialogState.value.copy(
                isSearching = false,
                searchResults = emptyList()
            )
            return
        }

        // Debounce search by 400ms
        searchJob = viewModelScope.launch {
            delay(400.milliseconds)
            executeSearch(query)
        }
    }

    fun executeSearch(query: String) {
        viewModelScope.launch {
            _addDialogState.value = _addDialogState.value.copy(isSearching = true, error = null)
            val result = repository.searchPodcasts(query)
            if (result.isSuccess) {
                _addDialogState.value = _addDialogState.value.copy(
                    isSearching = false,
                    searchResults = result.getOrDefault(emptyList())
                )
            } else {
                _addDialogState.value = _addDialogState.value.copy(
                    isSearching = false,
                    error = "Could not find podcasts for \"$query\". You can also paste an RSS link."
                )
            }
        }
    }

    fun subscribeToFeed(url: String) {
        viewModelScope.launch {
            _addDialogState.value = _addDialogState.value.copy(
                subscribingFeedUrl = url,
                error = null
            )
            val result = repository.syncFeedUrl(url, isInitialSeed = false)
            if (result.isSuccess) {
                _addDialogState.value = AddFeedDialogState(isOpen = false)
            } else {
                _addDialogState.value = _addDialogState.value.copy(
                    subscribingFeedUrl = null,
                    error = result.exceptionOrNull()?.localizedMessage ?: "Failed to subscribe to podcast. Please check connection."
                )
            }
        }
    }

    fun onPodcastClicked(podcastId: String) {
        viewModelScope.launch {
            repository.markPodcastAsRead(podcastId)
        }
    }

    class Factory(private val repository: PodcastRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return PodcastGridViewModel(repository) as T
        }
    }
}
