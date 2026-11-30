package org.joergmlpts.podcasts.ui.screens.episode

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import org.joergmlpts.podcasts.data.local.EpisodeEntity
import org.joergmlpts.podcasts.data.local.PodcastEntity
import org.joergmlpts.podcasts.data.repository.PodcastRepository
import org.joergmlpts.podcasts.ui.filterByTitle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class EpisodeViewModel(
    private val podcastId: String,
    private val repository: PodcastRepository,
) : ViewModel() {

    val podcast: StateFlow<PodcastEntity?> = repository.getPodcastByIdFlow(podcastId)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = null
        )

    // The title filter this screen is showing, and it starts empty: this view model is built anew
    // for every visit to a podcast, so a search typed into the grid never leaks in here.
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    // Episodes whose title contains the filter. The database still returns the whole list newest
    // first; filtering keeps that order, so the list reads the same with a search on as it does
    // without one.
    val episodes: StateFlow<List<EpisodeEntity>> = combine(
        repository.getEpisodesForPodcast(podcastId),
        _searchQuery,
    ) { all, query ->
        all.filterByTitle(query, EpisodeEntity::title)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = emptyList()
    )

    private val _downloadingIds = MutableStateFlow<Map<String, Int>>(emptyMap())
    val downloadingIds: StateFlow<Map<String, Int>> = _downloadingIds.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _showDeleteDialog = MutableStateFlow(false)
    val showDeleteDialog: StateFlow<Boolean> = _showDeleteDialog.asStateFlow()

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun refreshPodcast() {
        viewModelScope.launch {
            if (_isRefreshing.value) return@launch
            _isRefreshing.value = true
            try {
                repository.refreshPodcast(podcastId)
                // The listener is looking at this podcast's episode list right now, so whatever the
                // feed has to offer is already on screen - and if this refresh could not reach the
                // feed, nothing new appeared either way. Consume the flag that makes the podcast's
                // card pulse in the grid, so going back there does not announce episodes the listener
                // has already seen.
                //
                // Unconditional, deliberately: an indicator left by an earlier update is answered by
                // reading this podcast's episodes now, whether or not this particular refresh found
                // anything. The refresh button is the only way to re-read a podcast from this screen,
                // so a pulse that survives it has nothing left to clear it.
                repository.markPodcastAsRead(podcastId)
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun openDeleteDialog() {
        _showDeleteDialog.value = true
    }

    fun closeDeleteDialog() {
        _showDeleteDialog.value = false
    }

    fun confirmDeletePodcast(onDeleted: () -> Unit) {
        viewModelScope.launch {
            repository.deletePodcast(podcastId)
            _showDeleteDialog.value = false
            onDeleted()
        }
    }

    fun downloadEpisode(episode: EpisodeEntity) {
        viewModelScope.launch {
            _downloadingIds.value += (episode.id to 0)
            repository.downloadEpisode(episode) { progress ->
                _downloadingIds.value += (episode.id to progress)
            }
            _downloadingIds.value -= episode.id
        }
    }

    fun deleteDownloadedEpisode(episode: EpisodeEntity) {
        viewModelScope.launch {
            repository.deleteLocalDownload(episode)
        }
    }

    class Factory(
        private val podcastId: String,
        private val repository: PodcastRepository,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return EpisodeViewModel(podcastId, repository) as T
        }
    }
}
