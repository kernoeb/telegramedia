package app.telegramedia.telegram

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import app.telegramedia.data.SettingsStore
import app.telegramedia.tdlib.TdlibClient
import app.telegramedia.util.averageLuma
import app.telegramedia.tdlib.TdlibException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import app.telegramedia.stream.HttpStreamServer
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi
import java.io.File

/**
 * Real [TelegramService] backed by TDLib. Drives the TDLib authorization state
 * machine and maps `TdApi.AuthorizationState*` onto our [AuthState].
 */
class TdLibTelegramService(
    private val context: Context,
    private val apiId: Int,
    private val apiHash: String,
    private val settings: SettingsStore,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : TelegramService {

    private var client = TdlibClient()
    private var collectorJob: Job? = null
    private val fileServer = HttpStreamServer()
    private val dbKeyStore = app.telegramedia.security.DatabaseKeyStore(context)

    private val _authState = MutableStateFlow<AuthState>(AuthState.Initializing)
    override val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private val _chats = MutableStateFlow<List<TgChat>>(emptyList())
    override val chats: StateFlow<List<TgChat>> = _chats.asStateFlow()

    private var pendingPhone: String? = null
    private var started = false
    private var intentionalLogout = false
    private var lastRecreateAtMs = 0L
    // The initial WaitTdlibParameters is delivered by BOTH the update collector and
    // the reconcile query, so guard against sending parameters twice (TDLib rejects
    // the second as "Unexpected setTdlibParameters").
    private val parametersSent = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        TdlibClient.setLogVerbosity(1)
        subscribeUpdates()
    }

    private fun subscribeUpdates() {
        collectorJob = scope.launch {
            client.updates.collect { update ->
                if (update is TdApi.UpdateAuthorizationState) {
                    onAuthorizationState(update.authorizationState)
                }
            }
        }
    }

    override fun start() {
        if (started) return
        started = true
        reconcileAuthState()
    }

    /** Reconcile the auth state via a query, in case the initial update was emitted
     *  before the collector subscribed (replay window). */
    private fun reconcileAuthState() {
        scope.launch {
            runCatching { client.send(TdApi.GetAuthorizationState()) }
                .getOrNull()?.let { onAuthorizationState(it) }
        }
    }

    /** After LogOut, TDLib reaches Closed and the native client is dead; spin up a
     *  fresh one so the user can log back in without restarting the app. */
    private fun recreateClient() {
        val now = System.currentTimeMillis()
        if (now - lastRecreateAtMs < 5_000) {
            Log.w(TAG, "recreateClient skipped (too soon — possible loop)")
            return
        }
        lastRecreateAtMs = now
        Log.w(TAG, "recreateClient (intentionalLogout=$intentionalLogout)")
        intentionalLogout = false
        collectorJob?.cancel()
        pendingPhone = null
        parametersSent.set(false) // the fresh client negotiates parameters again
        smallFileCache.clear()
        // The next account may differ: forget who "You" is and the per-message probe results.
        selfUserId = 0L
        authorNames.clear()
        failedProbes.clear()
        scope.launch { File(context.cacheDir, "thumbs").deleteRecursively() }
        // Drop stream sources bound to the dead client; otherwise they keep polling
        // (and pin) the old native client after a logout/relogin.
        fileServer.clearSources()
        synchronized(streamKeys) { streamKeys.clear() }
        offlineFileIds.clear()
        client = TdlibClient()
        subscribeUpdates()
        reconcileAuthState()
    }

    // --- Authorization --------------------------------------------------

    private suspend fun onAuthorizationState(state: TdApi.AuthorizationState) {
        Log.i(TAG, "authState=${state.javaClass.simpleName} (intentionalLogout=$intentionalLogout)")
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters ->
                if (parametersSent.compareAndSet(false, true)) sendParameters()
            is TdApi.AuthorizationStateWaitPhoneNumber -> _authState.value = AuthState.WaitPhoneNumber
            is TdApi.AuthorizationStateWaitOtherDeviceConfirmation ->
                // QR login was removed, but a session persisted mid-QR (from an older
                // build) would otherwise be stuck here forever — TDLib rejects a phone
                // number while a QR attempt is pending. Show phone entry; submitting a
                // number switches TDLib out of the QR flow.
                _authState.value = AuthState.WaitPhoneNumber
            is TdApi.AuthorizationStateWaitCode ->
                // In-memory `pendingPhone` is null after a cold start that resumes
                // directly into WaitCode; fall back to the persisted number.
                _authState.value = AuthState.WaitCode(pendingPhone ?: settings.loadPendingPhone().orEmpty())
            is TdApi.AuthorizationStateWaitPassword ->
                _authState.value = AuthState.WaitPassword(state.passwordHint.ifBlank { null })
            is TdApi.AuthorizationStateReady -> {
                _authState.value = AuthState.Ready
                // The persisted phone is only needed to repopulate the WaitCode screen
                // mid-login; drop it now so a logged-in session keeps no plaintext copy.
                runCatching { settings.clearPendingPhone() }
                trimCache() // clean up any large accumulated download cache on startup
            }
            is TdApi.AuthorizationStateClosed -> {
                _authState.value = AuthState.LoggedOut
                recreateClient()
            }
            is TdApi.AuthorizationStateWaitRegistration ->
                _authState.value = AuthState.Error("This number isn't registered. Sign up in the official Telegram app first.")
            is TdApi.AuthorizationStateWaitEmailAddress,
            is TdApi.AuthorizationStateWaitEmailCode ->
                _authState.value = AuthState.Error("Email-based login isn't supported yet.")
            else -> Unit // LoggingOut, Closing — transient
        }
    }

    private suspend fun sendParameters() {
        // getOrCreateKey() touches the Keystore and can fail on a broken provider, so it
        // lives inside the guarded block alongside client.send — a failure surfaces as an
        // error the user can retry, rather than escaping and stalling the update collector.
        runCatching {
            val params = TdApi.SetTdlibParameters().apply {
                databaseDirectory = File(context.filesDir, "tdlib").absolutePath
                // Encrypt the TDLib database at rest with a hardware-backed key (see
                // DatabaseKeyStore). Protects the session on a rooted/compromised device.
                databaseEncryptionKey = dbKeyStore.getOrCreateKey()
                useMessageDatabase = true
                useSecretChats = false
                apiId = this@TdLibTelegramService.apiId
                apiHash = this@TdLibTelegramService.apiHash
                systemLanguageCode = "en"
                deviceModel = Build.MODEL ?: "Android"
                systemVersion = Build.VERSION.RELEASE ?: "Android"
                applicationVersion = "0.1.0"
            }
            client.send(params)
        }.onFailure {
            // Allow a genuine failure to be retried when TDLib re-emits the state.
            parametersSent.set(false)
            _authState.value = AuthState.Error(it.message ?: "Failed to initialize TDLib")
        }
    }

    override suspend fun setPhoneNumber(phoneNumber: String) {
        pendingPhone = phoneNumber
        runCatching { settings.setPendingPhone(phoneNumber) }
        guarded {
            client.send(TdApi.SetAuthenticationPhoneNumber(phoneNumber, TdApi.PhoneNumberAuthenticationSettings()))
        }
    }

    override suspend fun checkCode(code: String) = guarded {
        client.send(TdApi.CheckAuthenticationCode(code))
    }

    override suspend fun checkPassword(password: String) = guarded {
        client.send(TdApi.CheckAuthenticationPassword(password))
    }

    override suspend fun logOut() {
        intentionalLogout = true
        _chats.value = emptyList()
        runCatching { settings.clearPendingPhone() }
        guarded { client.send(TdApi.LogOut()) }
    }

    /** Runs a TDLib auth call, surfacing its error into [authState] instead of throwing. */
    private suspend inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: TdlibException) {
            _authState.value = AuthState.Error(e.message)
        } catch (e: Exception) {
            _authState.value = AuthState.Error(e.message ?: "Telegram error")
        }
    }

    // --- Data -----------------------------------------------------------

    override suspend fun loadChats() {
        // Ask TDLib to populate the in-memory main list (404 = nothing more to load).
        runCatching { client.send(TdApi.LoadChats(TdApi.ChatListMain(), 100)) }
        val chatsResult = runCatching { client.send(TdApi.GetChats(TdApi.ChatListMain(), 200)) }
            .getOrNull() ?: return
        // Fetch the chats concurrently: GetChat is a per-id round-trip and doing
        // them serially blocks on up to 200 sequential latencies before any media loads.
        val mapped = coroutineScope {
            chatsResult.chatIds.map { id ->
                async { runCatching { client.send(TdApi.GetChat(id)) }.getOrNull()?.let(::mapChat) }
            }.awaitAll().filterNotNull()
        }
        _chats.value = mapped
    }

    override suspend fun loadChatMedia(chatId: Long): List<MediaItem> {
        // Videos sent "as a file" (MKV with subtitles, uncompressed MP4) arrive as
        // documents, so search those too and keep the ones that are media.
        val filters = listOf(
            TdApi.SearchMessagesFilterVideo(),
            TdApi.SearchMessagesFilterAudio(),
            TdApi.SearchMessagesFilterDocument(),
        )
        val pages = coroutineScope {
            filters.map { filter -> async { searchAll(chatId, filter) } }.awaitAll()
        }
        val selfId = myUserId()
        val items = LinkedHashMap<Long, Pair<MediaItem, AuthorRef?>>()
        for (message in pages.flatten()) {
            val item = message.toMediaItem() ?: continue
            items[item.messageId] = item to message.authorRef(savedMessages = chatId == selfId)
        }
        val names = coroutineScope {
            items.values.mapNotNull { it.second }.distinct()
                .map { ref -> async { ref to authorName(ref, selfId) } }
                .awaitAll().toMap()
        }
        return items.values
            .map { (item, ref) -> item.copy(author = ref?.let { r -> names[r]?.let { MediaAuthor(r.key, it) } }) }
            .sortedBy { it.messageId } // channel/posting order (oldest first)
    }

    /** A user, a chat, or a hidden forward name (no id). */
    private data class AuthorRef(val userId: Long = 0, val chatId: Long = 0, val hiddenName: String? = null) {
        val key get() = when {
            userId != 0L -> "u$userId"
            chatId != 0L -> "c$chatId"
            else -> "h:$hiddenName"
        }
    }

    /** In Saved Messages every message is ours, so the original author of a forward is more useful. */
    private fun TdApi.Message.authorRef(savedMessages: Boolean): AuthorRef? {
        if (savedMessages) {
            when (val origin = forwardInfo?.origin) {
                is TdApi.MessageOriginUser -> return AuthorRef(userId = origin.senderUserId)
                is TdApi.MessageOriginChat -> return AuthorRef(chatId = origin.senderChatId)
                is TdApi.MessageOriginChannel -> return AuthorRef(chatId = origin.chatId)
                is TdApi.MessageOriginHiddenUser -> return AuthorRef(hiddenName = origin.senderName)
                else -> {}
            }
        }
        return when (val sender = senderId) {
            is TdApi.MessageSenderUser -> AuthorRef(userId = sender.userId)
            is TdApi.MessageSenderChat -> AuthorRef(chatId = sender.chatId)
            else -> null
        }
    }

    private val authorNames = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var selfUserId = 0L

    private suspend fun myUserId(): Long {
        if (selfUserId == 0L) selfUserId = runCatching { client.send(TdApi.GetMe()).id }.getOrDefault(0L)
        return selfUserId
    }

    private suspend fun authorName(ref: AuthorRef, selfId: Long): String? {
        authorNames[ref.key]?.let { return it }
        val name = when {
            ref.userId != 0L && ref.userId == selfId -> "You"
            ref.userId != 0L -> runCatching { client.send(TdApi.GetUser(ref.userId)) }.getOrNull()
                ?.let { listOf(it.firstName, it.lastName).filter(String::isNotBlank).joinToString(" ") }
            ref.chatId != 0L -> runCatching { client.send(TdApi.GetChat(ref.chatId)) }.getOrNull()?.title
            else -> ref.hiddenName
        }?.ifBlank { null } ?: return null
        authorNames[ref.key] = name
        return name
    }

    /** Page through a chat search, up to [MAX_SEARCH_RESULTS] messages. */
    private suspend fun searchAll(chatId: Long, filter: TdApi.SearchMessagesFilter): List<TdApi.Message> {
        val out = ArrayList<TdApi.Message>()
        var from = 0L
        while (out.size < MAX_SEARCH_RESULTS) {
            val found = runCatching {
                client.send(TdApi.SearchChatMessages(chatId, null, "", null, from, 0, 100, filter))
            }.getOrNull() ?: break
            out += found.messages
            if (found.messages.isEmpty() || found.nextFromMessageId == 0L) break
            from = found.nextFromMessageId
        }
        return out
    }

    private fun TdApi.Message.toMediaItem(): MediaItem? = when (val c = content) {
        is TdApi.MessageVideo -> MediaItem(
            messageId = id,
            streamId = c.video.video.id,
            title = c.video.fileName.ifBlank { c.caption.text.ifBlank { "Video" } },
            durationMs = c.video.duration * 1000L,
            sizeBytes = c.video.video.size,
            kind = MediaKind.VIDEO,
            mimeType = c.video.mimeType,
            thumbnailFileId = c.video.thumbnail?.file?.id,
        )
        is TdApi.MessageAudio -> MediaItem(
            messageId = id,
            streamId = c.audio.audio.id,
            title = listOf(c.audio.performer, c.audio.title).filter { it.isNotBlank() }
                .joinToString(" — ").ifBlank { c.audio.fileName.ifBlank { "Audio" } },
            durationMs = c.audio.duration * 1000L,
            sizeBytes = c.audio.audio.size,
            kind = MediaKind.AUDIO,
            mimeType = c.audio.mimeType,
            thumbnailFileId = c.audio.albumCoverThumbnail?.file?.id,
        )
        is TdApi.MessageDocument -> c.document.mediaKind()?.let { kind ->
            MediaItem(
                messageId = id,
                streamId = c.document.document.id,
                title = c.document.fileName.ifBlank {
                    c.caption.text.ifBlank { if (kind == MediaKind.AUDIO) "Audio" else "Video" }
                },
                durationMs = 0L, // documents carry no duration; mpv reads it on open
                sizeBytes = c.document.document.size,
                kind = kind,
                mimeType = c.document.mimeType,
                thumbnailFileId = c.document.thumbnail?.file?.id,
            )
        }
        else -> null
    }

    /** Media kind of a document by MIME type, then by extension (often sent as octet-stream). */
    private fun TdApi.Document.mediaKind(): MediaKind? {
        val mime = mimeType.lowercase()
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when {
            mime.startsWith("video/") -> MediaKind.VIDEO
            mime.startsWith("audio/") -> MediaKind.AUDIO
            ext in VIDEO_EXTENSIONS -> MediaKind.VIDEO
            ext in AUDIO_EXTENSIONS -> MediaKind.AUDIO
            else -> null
        }
    }

    override fun streamFile(streamId: Int, sizeBytes: Long): Flow<FileStreamState> = flow {
        if (streamId == 0) {
            emit(FileStreamState.Failed("No file"))
            return@flow
        }
        // Progressive: serve the file over localhost and let mpv stream/seek it.
        // Use a random route token (not the raw file id, which is small and sequential)
        // so another app on the device can't guess the URL and read what's streaming.
        val key = java.util.UUID.randomUUID().toString()
        val url = fileServer.register(key, TdlibStreamSource(client, streamId, sizeBytes))
        synchronized(streamKeys) { streamKeys.getOrPut(streamId) { ArrayDeque() }.addLast(key) }
        emit(FileStreamState.Ready(url))
    }

    // Keys per file, oldest first: a double tap can open the same video in 2 players for a moment.
    private val streamKeys = HashMap<Int, ArrayDeque<String>>()
    // Running offline downloads per file id: 2 messages can share one file.
    private val offlineFileIds = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    override fun stopStreaming(streamId: Int) {
        if (streamId == 0) return
        val lastPlayer = synchronized(streamKeys) {
            val keys = streamKeys[streamId] ?: return
            // Unregister first, so a late mpv request can't restart the download.
            fileServer.unregister(keys.removeFirst())
            keys.isEmpty().also { if (it) streamKeys.remove(streamId) }
        }
        if (!lastPlayer) return
        // The stream downloads to the end of the file; stop it, but keep what is already on disk.
        if (!offlineFileIds.containsKey(streamId)) client.sendOneWay(TdApi.CancelDownloadFile(streamId, false))
    }

    private val smallFileCache = java.util.concurrent.ConcurrentHashMap<Int, String>()

    override suspend fun smallFilePath(fileId: Int): String? {
        if (fileId == 0) return null
        smallFileCache[fileId]?.let { return it }
        val file = runCatching {
            client.send(TdApi.DownloadFile(fileId, 1, 0, 0, true)) // synchronous: small file
        }.getOrNull() ?: return null
        return file.local.path.ifEmpty { null }?.also { smallFileCache[fileId] = it }
    }

    // One probe at a time: each one may download a few MB.
    private val probeLock = Mutex()
    private val failedProbes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override suspend fun videoFramePath(item: MediaItem, sourceId: Long): String? {
        if (item.streamId == 0 || item.kind != MediaKind.VIDEO) return null
        val out = probeFile(item, sourceId, "jpg")
        if (out.exists()) return out.path
        val key = "frame:${sourceId}_${item.messageId}"
        if (key in failedProbes) return null
        return probeLock.withLock {
            if (out.exists()) return@withLock out.path
            val frame = probe(item, maxDownloads = 64) { retriever ->
                val durationMs = durationOf(retriever)
                if (durationMs != null) saveDuration(item, sourceId, durationMs)
                bestFrame(retriever, durationMs ?: 0L)
            }
            if (frame == null) {
                if (currentCoroutineContext().isActive) failedProbes += key
                return@withLock null
            }
            withContext(Dispatchers.IO) {
                out.parentFile?.mkdirs()
                val tmp = File(out.path + ".tmp")
                tmp.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 80, it) }
                frame.recycle()
                tmp.renameTo(out)
            }
            out.path
        }
    }

    override suspend fun savedVideoFramePath(item: MediaItem, sourceId: Long): String? =
        withContext(Dispatchers.IO) { probeFile(item, sourceId, "jpg").takeIf { it.exists() }?.path }

    override suspend fun durationMs(item: MediaItem, sourceId: Long): Long? {
        if (item.durationMs > 0) return item.durationMs
        if (item.streamId == 0) return null
        savedDuration(item, sourceId)?.let { return it }
        val key = "duration:${sourceId}_${item.messageId}"
        if (key in failedProbes) return null
        return probeLock.withLock {
            savedDuration(item, sourceId)?.let { return@withLock it }
            // The duration sits in the file header, so a few chunks are enough.
            val durationMs = probe(item, maxDownloads = 8) { retriever ->
                durationOf(retriever)?.also { saveDuration(item, sourceId, it) }
            }
            if (durationMs == null && currentCoroutineContext().isActive) failedProbes += key
            durationMs
        }
    }

    /** Open [item] with [MediaMetadataRetriever] over TDLib and run [block]. Cancelling stops the reads. */
    private suspend fun <T> probe(item: MediaItem, maxDownloads: Int, block: (MediaMetadataRetriever) -> T?): T? {
        // isActive turns false as soon as cancelling starts; the job only completes after the blocking reads end.
        val job = currentCoroutineContext()[Job]
        val source = TdlibFileDataSource(client, item.streamId, item.sizeBytes, maxDownloads) { job?.isActive == false }
        val retriever = MediaMetadataRetriever()
        return try {
            withContext(Dispatchers.IO) {
                retriever.setDataSource(source)
                block(retriever)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "probe failed (${item.sizeBytes} bytes)", e)
            null
        } finally {
            runCatching { retriever.release() }
            source.close()
        }
    }

    private fun durationOf(retriever: MediaMetadataRetriever): Long? =
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }

    private fun probeFile(item: MediaItem, sourceId: Long, ext: String) =
        File(context.cacheDir, "thumbs/${sourceId}_${item.messageId}.$ext")

    private suspend fun savedDuration(item: MediaItem, sourceId: Long): Long? = withContext(Dispatchers.IO) {
        runCatching { probeFile(item, sourceId, "duration").readText().toLong() }.getOrNull()
    }

    /** Blocking: call off the main thread. */
    private fun saveDuration(item: MediaItem, sourceId: Long, durationMs: Long) {
        runCatching {
            val file = probeFile(item, sourceId, "duration")
            file.parentFile?.mkdirs()
            file.writeText(durationMs.toString())
        }
    }

    /** Skip black intros and night scenes: the first bright enough frame, else the brightest. */
    private fun bestFrame(retriever: MediaMetadataRetriever, durationMs: Long): Bitmap? {
        var best: Bitmap? = null
        var bestLuma = -1f
        // Without a duration every position is 0, so one grab is enough.
        val positions = if (durationMs > 0) FRAME_POSITIONS else listOf(0.0)
        for (fraction in positions) {
            val frame = frameAt(retriever, (durationMs * 1000 * fraction).toLong()) ?: continue
            val luma = averageLuma(frame)
            if (luma > bestLuma) {
                best?.recycle()
                best = frame
                bestLuma = luma
            } else {
                frame.recycle()
            }
            if (bestLuma >= MIN_FRAME_LUMA) break
        }
        return best
    }

    private fun frameAt(retriever: MediaMetadataRetriever, atUs: Long): Bitmap? {
        val option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
        val frame = runCatching {
            if (Build.VERSION.SDK_INT >= 27) retriever.getScaledFrameAtTime(atUs, option, FRAME_WIDTH, FRAME_WIDTH)
            else retriever.getFrameAtTime(atUs, option)
        }.getOrNull() ?: return null
        if (frame.width <= FRAME_WIDTH) return frame
        return Bitmap.createScaledBitmap(frame, FRAME_WIDTH, frame.height * FRAME_WIDTH / frame.width, true)
            .also { frame.recycle() }
    }

    override fun trimCache() {
        scope.launch {
            runCatching {
                client.send(
                    TdApi.OptimizeStorage(
                        /* size */ CACHE_CAP_BYTES,
                        /* ttl */ -1,
                        /* count */ -1,
                        /* immunityDelay */ IMMUNITY_DELAY_SECS, // protect just-watched files so the active movie isn't trimmed mid-session
                        /* fileTypes */ emptyArray<TdApi.FileType>(),
                        /* chatIds */ LongArray(0),
                        /* excludeChatIds */ LongArray(0),
                        /* returnDeletedFileStatistics */ false,
                        /* chatLimit */ -1,
                    ),
                )
            }
        }
    }

    // --- Offline downloads & storage ------------------------------------

    /** App-managed offline directory, OUTSIDE TDLib's file cache (filesDir/tdlib), so
     *  OptimizeStorage/trimCache can never evict a file the user downloaded for offline. */
    private fun offlineDir(): File = File(context.filesDir, "offline").apply { mkdirs() }

    // remote.uniqueId is a stable, filesystem-unfriendly token; sanitize it for a filename.
    private fun safeName(uniqueId: String, fallbackId: Int) =
        uniqueId.ifEmpty { "s$fallbackId" }.replace(Regex("[^A-Za-z0-9._-]"), "_")

    override fun downloadForOffline(item: MediaItem, sourceId: Long): Flow<DownloadState> = channelFlow {
        val fileId = item.streamId
        if (fileId == 0) {
            trySend(DownloadState.Failed("No file"))
            return@channelFlow
        }
        val initial = runCatching { client.send(TdApi.GetFile(fileId)) }.getOrNull()
        if (initial == null) {
            trySend(DownloadState.Failed("File unavailable"))
            return@channelFlow
        }
        val uniqueId = initial.remote.uniqueId
        val total = when {
            item.sizeBytes > 0 -> item.sizeBytes
            initial.size > 0 -> initial.size
            else -> initial.expectedSize
        }

        // finish() may be reached twice (fast-path below + the updates collector);
        // run it at most once so a multi-GB file isn't copied twice.
        val finishing = java.util.concurrent.atomic.AtomicBoolean(false)

        // Copy the completed TDLib file OUT to our own dir, then drop the cache copy.
        suspend fun finish(file: TdApi.File): Boolean {
            if (!finishing.compareAndSet(false, true)) return true
            val src = file.local.path
            if (src.isEmpty()) { finishing.set(false); return false }
            val dest = File(offlineDir(), safeName(uniqueId, fileId))
            // Copying a large movie is blocking I/O; keep it off the collector's
            // (main) thread to avoid an ANR.
            val ok = withContext(Dispatchers.IO) {
                runCatching { File(src).copyTo(dest, overwrite = true) }.isSuccess
            }
            if (ok) {
                client.sendOneWay(TdApi.DeleteFile(fileId)) // reclaim the streamed cache copy
                trySend(DownloadState.Completed(dest.absolutePath, uniqueId, dest.length()))
            } else {
                trySend(DownloadState.Failed("Couldn't save file"))
            }
            close()
            return ok
        }

        if (initial.local.isDownloadingCompleted && finish(initial)) return@channelFlow
        offlineFileIds.merge(fileId, 1, Int::plus) // released in awaitClose below
        trySend(DownloadState.Running(initial.local.downloadedSize, total))

        // Subscribe to progress BEFORE issuing the download, so a fast completion isn't missed.
        val collector = launch {
            client.updates.filterIsInstance<TdApi.UpdateFile>().collect { u ->
                if (u.file.id != fileId) return@collect
                val local = u.file.local
                if (local.isDownloadingCompleted) finish(u.file)
                else trySend(DownloadState.Running(local.downloadedSize, total))
            }
        }
        val started = runCatching { client.send(TdApi.DownloadFile(fileId, 32, 0, 0, false)) }
        started.onFailure {
            trySend(DownloadState.Failed(it.message ?: "Download failed"))
            close()
        }
        started.getOrNull()?.let { if (it.local.isDownloadingCompleted) finish(it) }

        awaitClose {
            collector.cancel()
            offlineFileIds.computeIfPresent(fileId) { _, n -> (n - 1).takeIf { it > 0 } }
        }
    }

    override fun cancelDownload(item: MediaItem) {
        if (item.streamId != 0) client.sendOneWay(TdApi.CancelDownloadFile(item.streamId, false))
    }

    override suspend fun cacheStorageBytes(): Long =
        runCatching { client.send(TdApi.GetStorageStatisticsFast()) }.getOrNull()?.filesSize ?: 0

    override fun clearCache() {
        scope.launch {
            runCatching {
                client.send(
                    TdApi.OptimizeStorage(
                        /* size */ 0, // delete as much as possible
                        /* ttl */ -1,
                        /* count */ -1,
                        /* immunityDelay */ 0,
                        /* fileTypes */ emptyArray<TdApi.FileType>(),
                        /* chatIds */ LongArray(0),
                        /* excludeChatIds */ LongArray(0),
                        /* returnDeletedFileStatistics */ false,
                        /* chatLimit */ -1,
                    ),
                )
            }
        }
    }

    private companion object {
        const val CACHE_CAP_BYTES = 1_500_000_000L // ~1.5 GB
        const val IMMUNITY_DELAY_SECS = 3600 // 1h: files accessed within this window are kept regardless of the cap
        const val TAG = "Telegramedia"
        const val MAX_SEARCH_RESULTS = 2000 // per filter and chat
        const val FRAME_WIDTH = 480
        val FRAME_POSITIONS = listOf(0.10, 0.25, 0.40, 0.60)
        const val MIN_FRAME_LUMA = 40f
        val VIDEO_EXTENSIONS = setOf("mkv", "mp4", "m4v", "webm", "avi", "mov", "ts", "m2ts", "wmv", "flv", "3gp")
        val AUDIO_EXTENSIONS = setOf("mka", "mp3", "m4a", "flac", "ogg", "opus", "wav", "aac", "wma")
    }

    private fun mapChat(chat: TdApi.Chat): TgChat {
        val kind = when (val type = chat.type) {
            is TdApi.ChatTypePrivate, is TdApi.ChatTypeSecret -> ChatKind.PRIVATE
            is TdApi.ChatTypeBasicGroup -> ChatKind.GROUP
            is TdApi.ChatTypeSupergroup -> if (type.isChannel) ChatKind.CHANNEL else ChatKind.GROUP
            else -> ChatKind.GROUP
        }
        val lastMessage = when (val content = chat.lastMessage?.content) {
            is TdApi.MessageText -> content.text.text
            is TdApi.MessageVideo -> content.caption.text.ifBlank { "📹 Video" }
            is TdApi.MessageDocument -> content.document.fileName.ifBlank { "📄 Document" }
            is TdApi.MessageAudio -> content.audio.fileName.ifBlank { "🎵 Audio" }
            is TdApi.MessagePhoto -> content.caption.text.ifBlank { "🖼 Photo" }
            else -> null // also covers chat.lastMessage == null
        }
        return TgChat(
            id = chat.id,
            title = chat.title,
            kind = kind,
            lastMessage = lastMessage,
            unreadCount = chat.unreadCount,
            photoUrl = null,
            photoFileId = chat.photo?.small?.id,
            hasMedia = false,
        )
    }
}
