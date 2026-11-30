package com.saurav.pixelmusic.presentation.viewmodel

import android.util.LruCache
import com.saurav.pixelmusic.data.model.Album
import com.saurav.pixelmusic.data.model.Artist
import com.saurav.pixelmusic.data.model.Playlist
import com.saurav.pixelmusic.data.model.SearchFilterType
import com.saurav.pixelmusic.data.model.SearchHistoryItem
import com.saurav.pixelmusic.data.model.SearchResultItem
import com.saurav.pixelmusic.data.preferences.SearchSource
import com.saurav.pixelmusic.data.preferences.UserPreferencesRepository
import com.saurav.pixelmusic.data.repository.MusicRepository
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import timber.log.Timber

@Singleton
class SearchStateHolder @Inject constructor(
    @param:dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val musicRepository: MusicRepository
) {
    companion object {
        const val SEARCH_DEBOUNCE_MS = 240L
        const val SEARCH_CACHE_SIZE = 120
        val albumIdMap = java.util.concurrent.ConcurrentHashMap<Long, String>()
        val albumNameMap = java.util.concurrent.ConcurrentHashMap<Long, Pair<String, String>>()
        val artistIdMap = java.util.concurrent.ConcurrentHashMap<Long, String>()
        val artistNameMap = java.util.concurrent.ConcurrentHashMap<Long, String>()
    }

    private val searchResultCache = LruCache<String, ImmutableList<SearchResultItem>>(SEARCH_CACHE_SIZE)

    private data class SearchRequest(
        val query: String,
        val filter: SearchFilterType,
        val requestId: Long
    )

    private val _searchResults = MutableStateFlow<ImmutableList<SearchResultItem>>(persistentListOf())
    val searchResults = _searchResults.asStateFlow()

    private val _selectedSearchFilter = MutableStateFlow(SearchFilterType.ALL)
    val selectedSearchFilter = _selectedSearchFilter.asStateFlow()

    private val _searchHistory = MutableStateFlow<ImmutableList<SearchHistoryItem>>(persistentListOf())
    val searchHistory = _searchHistory.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching = _isSearching.asStateFlow()

    private val _searchSuggestions = MutableStateFlow<ImmutableList<String>>(persistentListOf())
    val searchSuggestions = _searchSuggestions.asStateFlow()

    private val searchRequests = MutableSharedFlow<SearchRequest>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val latestSearchRequestId = AtomicLong(0L)

    private var scope: CoroutineScope? = null
    private var searchJob: Job? = null

    private var lastContinuationToken: String? = null
    private var activeSearchQuery: String? = null
    private var activeFilterType: SearchFilterType = SearchFilterType.ALL
    private var isLoadingMore = false

    private fun buildCacheKey(
        source: SearchSource,
        filter: SearchFilterType,
        query: String
    ): String = "${source.name}:${filter.name}:${query.trim().lowercase()}"

    fun initialize(scope: CoroutineScope) {
        this.scope = scope
        observeSearchRequests()
    }

    @OptIn(FlowPreview::class)
    private fun observeSearchRequests() {
        searchJob?.cancel()
        searchJob = scope?.launch {
            searchRequests
                .debounce(SEARCH_DEBOUNCE_MS)
                .collectLatest { request ->
                    val query = request.query.trim()
                    val filter = request.filter
                    if (query.isBlank()) {
                        _isSearching.value = false
                        _searchResults.value = persistentListOf()
                        _searchSuggestions.value = persistentListOf()
                        return@collectLatest
                    }

                    val cacheKey = buildCacheKey(SearchSource.LOCAL, filter, query)
                    _searchSuggestions.value = persistentListOf()
                    lastContinuationToken = null
                    val cachedLocal = searchResultCache.get(cacheKey)
                    if (cachedLocal != null) {
                        _searchResults.value = cachedLocal
                    }
                    try {
                        val results = musicRepository.searchLocalOnce(query, filter)
                        if (request.requestId == latestSearchRequestId.get()) {
                            val immutable = results.toImmutableList()
                            _searchResults.value = immutable
                            searchResultCache.put(cacheKey, immutable)
                        }
                    } catch (_: CancellationException) {
                        throw CancellationException()
                    } catch (e: Exception) {
                        Timber.e(e, "Local search error: $query")
                    } finally {
                        if (request.requestId == latestSearchRequestId.get()) {
                            _isSearching.value = false
                        }
                    }
                }
        }
    }

    fun loadMoreSearch() {}

    fun updateSearchFilter(filterType: SearchFilterType) {
        if (_selectedSearchFilter.value != filterType) {
            _selectedSearchFilter.value = filterType
        }
    }

    fun performSearch(query: String) {
        val trimmed = query.trim()
        val filter = _selectedSearchFilter.value
        val requestId = latestSearchRequestId.incrementAndGet()
        if (trimmed.isBlank()) {
            _isSearching.value = false
            _searchResults.value = persistentListOf()
            _searchSuggestions.value = persistentListOf()
        } else {
            _isSearching.value = true
        }
        searchRequests.tryEmit(SearchRequest(trimmed, filter, requestId))
    }

    fun loadSearchHistory(limit: Int = 15) {
        scope?.launch {
            val history = musicRepository.getRecentSearchHistory(limit)
            _searchHistory.value = history.toImmutableList()
        }
    }

    fun onSearchQuerySubmitted(query: String) {
        scope?.launch {
            if (query.isNotBlank()) {
                musicRepository.addSearchHistoryItem(query.trim())
                loadSearchHistory()
            }
        }
    }

    fun deleteSearchHistoryItem(query: String) {
        scope?.launch {
            musicRepository.deleteSearchHistoryItemByQuery(query)
            loadSearchHistory()
        }
    }

    fun clearSearchHistory() {
        scope?.launch {
            musicRepository.clearSearchHistory()
            _searchHistory.value = persistentListOf()
        }
    }

    fun onCleared() {
        searchJob?.cancel()
        scope = null
    }

    private fun ytArtistId(name: String): Long =
        -(17_000_000_000_000L + kotlin.math.abs(name.lowercase().hashCode().toLong()))

    private fun ytAlbumId(name: String): Long =
        -(16_000_000_000_000L + kotlin.math.abs(name.lowercase().hashCode().toLong()))
}
