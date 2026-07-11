package app.telegramedia.data

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.telegramedia.telegram.MediaKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val Context.offlineDataStore by preferencesDataStore(name = "offline")

/** One offline-downloaded media file, persisted so the list survives restarts and
 *  renders with no network. Keyed by [key] = "sourceId:messageId". */
@Serializable
data class OfflineEntry(
    val key: String,
    val remoteUniqueId: String,
    val sourceId: Long,
    val messageId: Long,
    val title: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val kind: MediaKind,
    val mimeType: String?,
    val thumbnailFileId: Int?,
    val localPath: String,
)

/** Stable key for a library item, matching the grid key used in the UI. */
fun offlineKey(sourceId: Long, messageId: Long) = "$sourceId:$messageId"

/**
 * Persistent registry of offline downloads. The files themselves live under
 * `filesDir/offline/` (written by the TelegramService); this store only tracks metadata.
 */
class OfflineStore(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true }
    private val entriesKey = stringPreferencesKey("entries")

    private fun decode(prefs: Preferences): List<OfflineEntry> =
        prefs[entriesKey]?.let { runCatching { json.decodeFromString<List<OfflineEntry>>(it) }.getOrNull() }
            .orEmpty()

    private fun MutablePreferences.write(entries: List<OfflineEntry>) {
        this[entriesKey] = json.encodeToString(entries)
    }

    val entries: Flow<List<OfflineEntry>> =
        context.offlineDataStore.data.map(::decode).distinctUntilChanged()

    suspend fun add(entry: OfflineEntry) {
        context.offlineDataStore.edit { prefs ->
            // Replace any existing entry with the same key (re-download) instead of duplicating.
            prefs.write(decode(prefs).filterNot { it.key == entry.key } + entry)
        }
    }

    suspend fun remove(key: String) {
        context.offlineDataStore.edit { prefs ->
            prefs.write(decode(prefs).filterNot { it.key == key })
        }
    }
}
