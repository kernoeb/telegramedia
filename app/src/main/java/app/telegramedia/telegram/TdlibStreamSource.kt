package app.telegramedia.telegram

import app.telegramedia.stream.StreamSource
import app.telegramedia.tdlib.TdlibClient
import kotlinx.coroutines.runBlocking
import org.drinkless.tdlib.TdApi

/**
 * [StreamSource] backed by a TDLib file. `getFile` is a cheap local query, so
 * the server can poll it; `seekTo` issues an offset [TdApi.DownloadFile] so
 * seeks fetch the needed region.
 */
class TdlibStreamSource(
    private val client: TdlibClient,
    private val fileId: Int,
    private val knownSize: Long = 0,
) : StreamSource {

    @Volatile private var cached: TdApi.File? = null
    @Volatile private var cachedAtNanos = 0L

    /**
     * Latest file state, cached for [CACHE_TTL_NANOS] so the HTTP server's tight
     * read loop (which calls size/path repeatedly) issues at most one
     * `getFile` per interval instead of one per accessor per iteration.
     */
    private fun current(): TdApi.File? {
        val now = System.nanoTime()
        cached?.let { if (now - cachedAtNanos < CACHE_TTL_NANOS) return it }
        val file = runBlocking { runCatching { client.send(TdApi.GetFile(fileId)) }.getOrNull() }
        if (file != null) {
            cached = file
            cachedAtNanos = now
        }
        return file ?: cached
    }

    private fun totalOf(file: TdApi.File): Long =
        if (file.size > 0) file.size else file.expectedSize

    override fun size(): Long = if (knownSize > 0) knownSize else current()?.let(::totalOf) ?: -1

    override fun path(): String? = current()?.local?.path?.ifEmpty { null }

    override fun readableFrom(offset: Long): Long = runBlocking {
        runCatching { client.send(TdApi.GetFileDownloadedPrefixSize(fileId, offset)).size }.getOrDefault(0L)
    }

    override fun seekTo(offset: Long) {
        // Skip when the running download is about to reach [offset]: restarting it would only thrash.
        val local = current()?.local
        if (local != null && local.isDownloadingActive) {
            val head = local.downloadOffset + local.downloadedPrefixSize
            if (offset >= local.downloadOffset && offset <= head + HEAD_SLACK_BYTES) return
        }
        cachedAtNanos = 0L // the next current() must see the new download offset
        runBlocking {
            runCatching { client.send(TdApi.DownloadFile(fileId, 32, offset, 0, false)) }
        }
    }

    private companion object {
        const val CACHE_TTL_NANOS = 100_000_000L // 100 ms
        const val HEAD_SLACK_BYTES = 2L shl 20 // 2 MiB
    }
}
