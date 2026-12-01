package app.telegramedia.telegram

import android.media.MediaDataSource
import app.telegramedia.tdlib.TdlibClient
import kotlinx.coroutines.runBlocking
import org.drinkless.tdlib.TdApi

/**
 * Random-access reads over a TDLib file, for [android.media.MediaMetadataRetriever].
 * Missing ranges are downloaded on demand at low priority, in [CHUNK_BYTES] steps,
 * and reading stops after [maxDownloads] chunks so one thumbnail stays cheap.
 */
class TdlibFileDataSource(
    private val client: TdlibClient,
    private val fileId: Int,
    private val sizeBytes: Long,
    private val maxDownloads: Int = 32,
    private val isCancelled: () -> Boolean = { false },
) : MediaDataSource() {

    @Volatile private var cancelled = false
    private var downloads = 0

    private fun stopped() = cancelled || isCancelled()

    override fun getSize(): Long = sizeBytes

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= sizeBytes || size <= 0) return -1
        val want = minOf(size.toLong(), sizeBytes - position)
        return runBlocking {
            var available = prefixAt(position)
            if (available <= 0) {
                if (stopped() || downloads >= maxDownloads || downloadingElsewhere()) return@runBlocking -1
                downloads++
                runCatching { client.send(TdApi.DownloadFile(fileId, 1, position, CHUNK_BYTES, true)) }
                available = prefixAt(position)
            }
            if (available <= 0 || stopped()) return@runBlocking -1
            val count = minOf(want, available)
            val data = runCatching { client.send(TdApi.ReadFilePart(fileId, position, count)).data }
                .getOrNull()?.takeIf { it.isNotEmpty() } ?: return@runBlocking -1
            data.copyInto(buffer, offset)
            data.size
        }
    }

    // A new DownloadFile replaces the offset and limit of the player's or offline copy's download.
    private suspend fun downloadingElsewhere(): Boolean =
        runCatching { client.send(TdApi.GetFile(fileId)).local.isDownloadingActive }.getOrDefault(true)

    private suspend fun prefixAt(position: Long): Long =
        runCatching { client.send(TdApi.GetFileDownloadedPrefixSize(fileId, position)).size }.getOrDefault(0L)

    override fun close() { cancelled = true }

    private companion object {
        const val CHUNK_BYTES = 1L shl 20 // 1 MiB
    }
}
