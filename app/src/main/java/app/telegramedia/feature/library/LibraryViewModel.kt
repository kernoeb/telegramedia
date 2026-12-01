package app.telegramedia.feature.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.telegramedia.data.OfflineEntry
import app.telegramedia.data.OfflineStore
import app.telegramedia.data.SettingsStore
import app.telegramedia.data.offlineKey
import app.telegramedia.telegram.DownloadState
import app.telegramedia.telegram.MediaAuthor
import app.telegramedia.telegram.MediaItem
import app.telegramedia.telegram.MediaKind
import app.telegramedia.telegram.TelegramService
import app.telegramedia.telegram.TgChat
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A media item plus the source chat it came from. */
data class LibraryEntry(val item: MediaItem, val sourceId: Long, val sourceTitle: String)

/** The filtered list, with a counter that goes up each time a filter or the search changes. */
data class LibraryView(val entries: List<LibraryEntry> = emptyList(), val filtersVersion: Int = 0)

class LibraryViewModel(
    private val telegram: TelegramService,
    private val settings: SettingsStore,
    private val offlineStore: OfflineStore,
) : ViewModel() {

    private val _all = MutableStateFlow<List<LibraryEntry>>(emptyList())
    private val _sources = MutableStateFlow<List<TgChat>>(emptyList())
    // Starts `true`: on cold start `_all` is empty and the selectedChatIds DataStore
    // flow hasn't emitted yet, so a `false` here would briefly render the "no videos"
    // empty state before the first reload begins. Seed it loading so we show the spinner
    // (or nothing) until the first load actually resolves.
    private val _loading = MutableStateFlow(true)
    // Distinct from _loading: drives ONLY the pull-to-refresh spinner. A reload that
    // resolves from TDLib's local cache flips _loading true→false within one frame, so
    // (StateFlow being conflated + Compose batching recompositions) the pull indicator
    // would never observe `true` and would snap back with no feedback. This flag is held
    // for at least MIN_REFRESH_INDICATOR_MS so the spinner is always visible.
    private val _refreshing = MutableStateFlow(false)
    private val _hasSelection = MutableStateFlow(true)

    private val _query = MutableStateFlow("")
    private val _sourceFilter = MutableStateFlow<Long?>(null)
    private val _authorFilter = MutableStateFlow<String?>(null)

    // Offline downloads (persisted) keyed by "sourceId:messageId", and in-flight
    // download progress keyed the same way. The card renders from these.
    private val _downloads = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    private val downloadJobs = mutableMapOf<String, Job>()

    val sources: StateFlow<List<TgChat>> = _sources.asStateFlow()
    val loading: StateFlow<Boolean> = _loading.asStateFlow()
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()
    val hasSelection: StateFlow<Boolean> = _hasSelection.asStateFlow()
    val query: StateFlow<String> = _query.asStateFlow()
    val sourceFilter: StateFlow<Long?> = _sourceFilter.asStateFlow()
    val authorFilter: StateFlow<String?> = _authorFilter.asStateFlow()

    val downloads: StateFlow<Map<String, DownloadState>> = _downloads.asStateFlow()
    val offline: StateFlow<Map<String, OfflineEntry>> =
        offlineStore.entries
            .map { list -> list.associateBy { it.key } }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val kindFilter: StateFlow<MediaKind?> =
        settings.kindFilter.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private var lastFilters: List<Any?>? = null
    private var filtersVersion = 0

    val view: StateFlow<LibraryView> =
        combine(_all, _query, _sourceFilter, kindFilter, _authorFilter) { all, q, filter, kind, author ->
            val filters = listOf(q, filter, kind, author)
            if (lastFilters != null && filters != lastFilters) filtersVersion++
            lastFilters = filters
            val entries = all.filter { entry ->
                (filter == null || entry.sourceId == filter) &&
                    (kind == null || entry.item.kind == kind) &&
                    (author == null || entry.item.author?.key == author) &&
                    (q.isBlank() || entry.item.title.contains(q, ignoreCase = true))
            }
            LibraryView(entries, filtersVersion)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, LibraryView())

    /** Who posted the media in the current source and type, most active first. */
    val authors: StateFlow<List<Pair<MediaAuthor, Int>>> =
        combine(_all, _sourceFilter, kindFilter) { all, filter, kind ->
            all.asSequence()
                .filter { (filter == null || it.sourceId == filter) && (kind == null || it.item.kind == kind) }
                .mapNotNull { it.item.author }
                .groupingBy { it }.eachCount()
                .toList().sortedByDescending { it.second }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // Last selection we were asked to load. `selectedChatIds` is a plain Flow (not a
    // StateFlow), so refresh() can't read it back — track the latest emission here.
    private var latestIds: Set<Long> = emptySet()
    private var reloadJob: Job? = null

    init {
        viewModelScope.launch {
            settings.selectedChatIds.collect { ids ->
                latestIds = ids
                // A selection change is authoritative: cancel any in-flight reload and
                // wait for it to unwind (its finally clears _loading) before starting the
                // new one, so the spinner state can't be left flipped by a lost race.
                reloadJob?.cancelAndJoin()
                reloadJob = viewModelScope.launch { reload(ids) }
            }
        }
    }

    /**
     * Re-fetch chats + media for the current selection (resume / pull-to-refresh).
     * Best-effort: skips if a reload is already running so overlapping resume + pull
     * gestures coalesce, and so the ON_RESUME on first launch doesn't duplicate the
     * init load already in flight.
     *
     * [indicate] raises the pull-to-refresh spinner (with a minimum visible duration).
     * Pass `false` for the on-resume refresh so returning to the screen doesn't flash a
     * spinner on every navigation back.
     */
    fun refresh(indicate: Boolean = false) {
        if (reloadJob?.isActive == true) return
        reloadJob = viewModelScope.launch {
            if (indicate) _refreshing.value = true
            try {
                coroutineScope {
                    // Floor the spinner's on-screen time so a cache-served reload that
                    // finishes in <1 frame is still perceptible as a refresh.
                    if (indicate) launch { delay(MIN_REFRESH_INDICATOR_MS) }
                    reload(latestIds)
                }
            } finally {
                if (indicate) _refreshing.value = false
            }
        }
    }

    private suspend fun reload(ids: Set<Long>) {
        _hasSelection.value = ids.isNotEmpty()
        if (ids.isEmpty()) {
            _all.value = emptyList()
            _sources.value = emptyList()
            _loading.value = false // clear the seeded-loading state (no work to do here)
            return
        }
        _loading.value = true
        try {
            telegram.loadChats()
            val byId = telegram.chats.value.associateBy { it.id }
            val srcs = ids.mapNotNull { byId[it] }
            _sources.value = srcs
            // Drop a source filter that no longer exists.
            if (_sourceFilter.value !in srcs.map { it.id }) _sourceFilter.value = null
            val entries = coroutineScope {
                srcs.map { chat ->
                    async {
                        runCatching { telegram.loadChatMedia(chat.id) }.getOrDefault(emptyList())
                            .map { LibraryEntry(it, chat.id, chat.title) }
                    }
                }.awaitAll().flatten()
            }
            // Channel/posting order (oldest first). messageId increases with time
            // within a chat, so ascending = the order items were posted.
            _all.value = entries.sortedBy { it.item.messageId }
        } finally {
            // Always clear the spinner — a thrown loadChats() must not pin it forever.
            _loading.value = false
        }
    }

    fun setQuery(q: String) { _query.value = q }
    fun setSourceFilter(id: Long?) {
        _sourceFilter.value = id
        _authorFilter.value = null // authors differ between sources
    }
    fun setAuthorFilter(key: String?) { _authorFilter.value = key }
    fun setKindFilter(kind: MediaKind?) {
        _authorFilter.value = null // authors differ between types
        viewModelScope.launch { settings.setKindFilter(kind) }
    }

    /** Start a full offline download of [entry], tracking progress under its key. */
    fun download(entry: LibraryEntry) {
        val key = offlineKey(entry.sourceId, entry.item.messageId)
        if (downloadJobs.containsKey(key) || offline.value.containsKey(key)) return
        downloadJobs[key] = viewModelScope.launch {
            telegram.downloadForOffline(entry.item, entry.sourceId).collect { state ->
                _downloads.update { it + (key to state) }
                if (state is DownloadState.Completed) {
                    offlineStore.add(
                        OfflineEntry(
                            key = key,
                            remoteUniqueId = state.remoteUniqueId,
                            sourceId = entry.sourceId,
                            messageId = entry.item.messageId,
                            title = entry.item.title,
                            sizeBytes = state.sizeBytes,
                            // Documents carry no duration; the card's probe has usually saved one by now.
                            durationMs = runCatching { telegram.durationMs(entry.item, entry.sourceId) }
                                .getOrNull() ?: 0L,
                            kind = entry.item.kind,
                            mimeType = entry.item.mimeType,
                            thumbnailFileId = entry.item.thumbnailFileId,
                            localPath = state.localPath,
                        ),
                    )
                }
            }
            // Clear terminal state once the flow ends (completed or failed).
            downloadJobs.remove(key)
            _downloads.update { it - key }
        }
    }

    fun cancelDownload(entry: LibraryEntry) {
        val key = offlineKey(entry.sourceId, entry.item.messageId)
        downloadJobs.remove(key)?.cancel()
        telegram.cancelDownload(entry.item)
        _downloads.update { it - key }
    }

    private companion object {
        const val MIN_REFRESH_INDICATOR_MS = 600L
    }
}
