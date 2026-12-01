package app.telegramedia.telegram

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The single seam between the UI and Telegram. The current implementation is a
 * [FakeTelegramService] so the whole app can be built and previewed; it will be
 * replaced by a TDLib-backed implementation in the `:tdlib` module without any
 * change to callers.
 */
interface TelegramService {

    val authState: StateFlow<AuthState>

    /** Kick off the client. Idempotent. */
    fun start()

    // --- Authorization ---------------------------------------------------

    suspend fun setPhoneNumber(phoneNumber: String)

    suspend fun checkCode(code: String)

    suspend fun checkPassword(password: String)

    suspend fun logOut()

    // --- Data ------------------------------------------------------------

    val chats: StateFlow<List<TgChat>>

    /** Load (or refresh) the main chat list. */
    suspend fun loadChats()

    /** Find the playable video/audio files posted in a chat. */
    suspend fun loadChatMedia(chatId: Long): List<MediaItem>

    /** Prepare [streamId] for playback, emitting a playable URL/path (progressive).
     *  [sizeBytes] (known from the media list) lets the stream server answer
     *  instantly without querying TDLib for the size. */
    fun streamFile(streamId: Int, sizeBytes: Long): Flow<FileStreamState>

    /** The player is done with [streamId]: stop its stream and its download, unless an offline copy needs it. */
    fun stopStreaming(streamId: Int)

    /** Download a small file (media thumbnail or chat photo) and return its local path (null if none). */
    suspend fun smallFilePath(fileId: Int): String?

    /** A frame grabbed from a video that has no thumbnail, saved as a JPEG. Null if it fails. */
    suspend fun videoFramePath(item: MediaItem, sourceId: Long): String?

    /** The frame [videoFramePath] already saved for this video, without making one. */
    suspend fun savedVideoFramePath(item: MediaItem, sourceId: Long): String?

    /** Duration of [item]: from Telegram when known, else read from the file header (documents). */
    suspend fun durationMs(item: MediaItem, sourceId: Long): Long?

    /** Trim TDLib's on-disk file cache down to a bounded size (fire-and-forget). */
    fun trimCache()

    // --- Offline downloads & storage ------------------------------------

    /** Fully download [item] and copy it into app-managed offline storage (safe from
     *  cache trimming), emitting progress. Completes with the saved file's local path. */
    fun downloadForOffline(item: MediaItem, sourceId: Long): Flow<DownloadState>

    /** Cancel an in-progress offline download of [item]. */
    fun cancelDownload(item: MediaItem)

    /** Total bytes currently used by TDLib's on-disk file cache. */
    suspend fun cacheStorageBytes(): Long

    /** Aggressively clear TDLib's streamed-file cache (offline downloads live elsewhere and are kept). */
    fun clearCache()
}
