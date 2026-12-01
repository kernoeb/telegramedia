package app.telegramedia.feature.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.telegramedia.data.OfflineEntry
import app.telegramedia.data.OfflineStore
import app.telegramedia.data.SettingsStore
import app.telegramedia.telegram.TelegramService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

class DownloadsViewModel(
    private val telegram: TelegramService,
    private val settings: SettingsStore,
    private val offlineStore: OfflineStore,
) : ViewModel() {

    val entries: StateFlow<List<OfflineEntry>> =
        offlineStore.entries.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _cacheBytes = MutableStateFlow(0L)
    /** Bytes used by TDLib's streamed-file cache (refreshed on open / after clear). */
    val cacheBytes: StateFlow<Long> = _cacheBytes.asStateFlow()

    val prebufferSecs: StateFlow<Int> =
        settings.prebufferSecs.stateIn(viewModelScope, SharingStarted.Eagerly, SettingsStore.DEFAULT_PREBUFFER_SECS)

    val subtitleLanguage: StateFlow<String> =
        settings.subtitleLanguage.stateIn(viewModelScope, SharingStarted.Eagerly, SettingsStore.DEFAULT_SUBTITLE_LANGUAGE)

    init {
        refreshCache()
    }

    fun refreshCache() {
        viewModelScope.launch { _cacheBytes.value = telegram.cacheStorageBytes() }
    }

    fun deleteOffline(entry: OfflineEntry) {
        viewModelScope.launch {
            runCatching { File(entry.localPath).delete() }
            offlineStore.remove(entry.key)
        }
    }

    fun clearCache() {
        telegram.clearCache()
        // OptimizeStorage is fire-and-forget; give it a moment before re-reading the size.
        viewModelScope.launch {
            delay(800)
            _cacheBytes.value = telegram.cacheStorageBytes()
        }
    }

    fun setPrebufferSecs(value: Int) {
        viewModelScope.launch { settings.setPrebufferSecs(value) }
    }

    fun setSubtitleLanguage(id: String) {
        viewModelScope.launch { settings.setSubtitleLanguage(id) }
    }
}
