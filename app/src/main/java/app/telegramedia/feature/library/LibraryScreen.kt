package app.telegramedia.feature.library

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.KeyboardDoubleArrowDown
import androidx.compose.material.icons.filled.KeyboardDoubleArrowUp
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.telegramedia.telegram.DownloadState
import app.telegramedia.telegram.MediaAuthor
import app.telegramedia.telegram.MediaItem
import app.telegramedia.telegram.MediaKind
import app.telegramedia.telegram.TelegramService
import app.telegramedia.ui.components.rememberSmallFilePath
import app.telegramedia.ui.theme.Ink
import app.telegramedia.ui.theme.InkCard
import app.telegramedia.ui.theme.Teal
import app.telegramedia.ui.theme.TextMuted
import app.telegramedia.ui.theme.TextSecondary
import app.telegramedia.ui.theme.Violet
import app.telegramedia.util.averageLuma
import app.telegramedia.util.formatHms
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    onPlay: (MediaItem, String) -> Unit,
    onEditSources: () -> Unit,
    onOpenDownloads: () -> Unit,
    onLogout: () -> Unit,
    viewModel: LibraryViewModel = koinViewModel(),
) {
    val view by viewModel.view.collectAsStateWithLifecycle()
    val items = view.entries
    val sources by viewModel.sources.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val hasSelection by viewModel.hasSelection.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val sourceFilter by viewModel.sourceFilter.collectAsStateWithLifecycle()
    val offline by viewModel.offline.collectAsStateWithLifecycle()
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    val kindFilter by viewModel.kindFilter.collectAsStateWithLifecycle()
    val authors by viewModel.authors.collectAsStateWithLifecycle()
    val authorFilter by viewModel.authorFilter.collectAsStateWithLifecycle()
    var searchOpen by remember { mutableStateOf(false) }
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    // Items are oldest first, so the newest posts sit at the bottom of a long grid.
    val canScrollDown by remember { derivedStateOf { gridState.canScrollForward } }
    val canScrollUp by remember { derivedStateOf { gridState.canScrollBackward } }
    // Saveable so coming back from the player keeps the scroll position.
    var scrolledForVersion by rememberSaveable { mutableIntStateOf(view.filtersVersion) }
    LaunchedEffect(view.filtersVersion) {
        if (view.filtersVersion != scrolledForVersion) {
            scrolledForVersion = view.filtersVersion
            gridState.scrollToItem(0)
        }
    }

    // Re-fetch whenever the Library returns to the foreground — including coming back
    // from the player or source picker — so videos posted since the last load appear.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    Scaffold(
        containerColor = Ink,
        floatingActionButton = {
            if (hasSelection && items.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (canScrollUp) {
                        SmallFloatingActionButton(
                            onClick = { scope.launch { gridState.scrollToItem(0) } },
                            containerColor = Violet,
                            contentColor = Color.White,
                        ) {
                            Icon(Icons.Filled.KeyboardDoubleArrowUp, contentDescription = "Go to oldest")
                        }
                    }
                    if (canScrollDown) {
                        SmallFloatingActionButton(
                            onClick = { scope.launch { gridState.scrollToItem(items.lastIndex) } },
                            containerColor = Violet,
                            contentColor = Color.White,
                        ) {
                            Icon(Icons.Filled.KeyboardDoubleArrowDown, contentDescription = "Go to newest")
                        }
                    }
                }
            }
        },
        topBar = {
            TopAppBar(
                title = { Text("Telegramedia", fontWeight = FontWeight.SemiBold) },
                actions = {
                    IconButton(onClick = { searchOpen = !searchOpen }) {
                        Icon(Icons.Outlined.Search, contentDescription = "Search", tint = TextSecondary)
                    }
                    IconButton(onClick = onOpenDownloads) {
                        Icon(Icons.Filled.Download, contentDescription = "Downloads", tint = TextSecondary)
                    }
                    IconButton(onClick = onEditSources) {
                        Icon(Icons.Outlined.Tune, contentDescription = "Sources", tint = TextSecondary)
                    }
                    IconButton(onClick = onLogout) {
                        Icon(Icons.AutoMirrored.Outlined.Logout, contentDescription = "Log out", tint = TextSecondary)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Ink,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                !hasSelection -> EmptyState(onEditSources)
                else -> Column(Modifier.fillMaxSize()) {
                    if (searchOpen) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = viewModel::setQuery,
                            placeholder = { Text("Search videos") },
                            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            keyboardOptions = KeyboardOptions(),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(null to "All", MediaKind.VIDEO to "Videos", MediaKind.AUDIO to "Audio").forEach { (kind, label) ->
                            FilterChip(
                                selected = kindFilter == kind,
                                onClick = { viewModel.setKindFilter(kind) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Teal),
                            )
                        }
                        if (authors.size > 1 || authorFilter != null) {
                            AuthorChip(authors, authorFilter, viewModel::setAuthorFilter)
                        }
                        if (sources.size > 1) {
                            VerticalDivider(Modifier.height(32.dp).align(Alignment.CenterVertically), color = TextMuted)
                            FilterChip(
                                selected = sourceFilter == null,
                                onClick = { viewModel.setSourceFilter(null) },
                                label = { Text("All sources") },
                                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Violet),
                            )
                            sources.forEach { src ->
                                FilterChip(
                                    selected = sourceFilter == src.id,
                                    onClick = { viewModel.setSourceFilter(src.id) },
                                    label = { Text(src.title, maxLines = 1) },
                                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Violet),
                                )
                            }
                        }
                    }
                    if (loading && items.isEmpty() && !refreshing) {
                        // Initial / selection-change load only. During a pull-to-refresh
                        // (`refreshing`) keep the PullToRefreshBox mounted so its own
                        // indicator stays visible instead of being replaced by this.
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = Violet)
                        }
                    } else {
                        PullToRefreshBox(
                            isRefreshing = refreshing,
                            onRefresh = { viewModel.refresh(indicate = true) },
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            if (items.isEmpty()) {
                                // Wrap the empty state in a scroll container so the pull
                                // gesture still registers when a source currently has no
                                // videos — that's exactly when a user pulls to check for
                                // a just-posted one.
                                Box(
                                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("Nothing found in the selected sources.", color = TextMuted)
                                }
                            } else {
                                LazyVerticalGrid(
                                    state = gridState,
                                    columns = GridCells.Adaptive(160.dp),
                                    contentPadding = PaddingValues(12.dp, 4.dp, 12.dp, 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    // messageId is only unique within a chat; the library
                                    // aggregates several chats, so key by source+message to
                                    // avoid LazyGrid's duplicate-key crash on cross-chat collisions.
                                    items(items, key = { "${it.sourceId}:${it.item.messageId}" }) { entry ->
                                        val key = "${entry.sourceId}:${entry.item.messageId}"
                                        val offlinePath = offline[key]?.localPath
                                        LibraryCard(
                                            entry = entry,
                                            showSource = sourceFilter == null,
                                            offlinePath = offlinePath,
                                            downloadState = downloads[key],
                                            onClick = { onPlay(entry.item, offlinePath ?: "") },
                                            onDownload = { viewModel.download(entry) },
                                            onCancelDownload = { viewModel.cancelDownload(entry) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Pick one person's posts. Lists the authors of what the other filters show. */
@Composable
private fun AuthorChip(authors: List<Pair<MediaAuthor, Int>>, selected: String?, onSelect: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(
            selected = selected != null,
            onClick = { open = true },
            label = {
                Text(authors.firstOrNull { it.first.key == selected }?.first?.name ?: "People", maxLines = 1)
            },
            leadingIcon = { Icon(Icons.Filled.Person, contentDescription = null, modifier = Modifier.size(18.dp)) },
            trailingIcon = { Icon(Icons.Filled.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp)) },
            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Teal),
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(if (selected == null) "✓ Everyone" else "Everyone") },
                onClick = { onSelect(null); open = false },
            )
            authors.forEach { (author, count) ->
                DropdownMenuItem(
                    text = { Text((if (author.key == selected) "✓ " else "") + "${author.name} ($count)") },
                    onClick = { onSelect(author.key); open = false },
                )
            }
        }
    }
}

@Composable
private fun EmptyState(onEditSources: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Your library is empty", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.size(8.dp))
        Text(
            "Pick the channels, groups and chats you want to watch videos from.",
            style = MaterialTheme.typography.bodyMedium,
            color = TextSecondary,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Spacer(Modifier.size(20.dp))
        TextButton(onClick = onEditSources) {
            Icon(Icons.Outlined.Tune, contentDescription = null)
            Spacer(Modifier.size(8.dp))
            Text("Choose sources")
        }
    }
}

@Composable
private fun LibraryCard(
    entry: LibraryEntry,
    showSource: Boolean,
    offlinePath: String?,
    downloadState: DownloadState?,
    onClick: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
) {
    val item = entry.item
    val telegramThumb = rememberSmallFilePath(item.thumbnailFileId)
    val telegramThumbBlack = rememberIsAlmostBlack(telegramThumb)
    val needsFrame = item.kind == MediaKind.VIDEO && (item.thumbnailFileId == null || telegramThumbBlack)
    val frame = rememberVideoFrame(entry, enabled = needsFrame)
    val thumbPath = frame.path ?: telegramThumb
    val durationMs = rememberDurationMs(entry)
    Column(
        Modifier.clip(RoundedCornerShape(14.dp)).background(InkCard).clickable(onClick = onClick).padding(bottom = 10.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
                .background(Brush.linearGradient(listOf(Violet.copy(alpha = 0.35f), Teal.copy(alpha = 0.25f)))),
            contentAlignment = Alignment.Center,
        ) {
            thumbPath?.let { path ->
                val context = LocalPlatformContext.current
                AsyncImage(
                    model = remember(path) { ImageRequest.Builder(context).data(File(path)).crossfade(true).build() },
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (frame.loading) SkeletonPulse(Modifier.fillMaxSize())
            Icon(
                if (item.kind == MediaKind.AUDIO) Icons.Filled.MusicNote else Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(34.dp),
            )
            DownloadBadge(
                offline = offlinePath != null,
                downloadState = downloadState,
                onDownload = onDownload,
                onCancel = onCancelDownload,
                modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
            )
            if (durationMs > 0) {
                Box(
                    Modifier.align(Alignment.BottomEnd).padding(6.dp)
                        .clip(RoundedCornerShape(6.dp)).background(Ink.copy(alpha = 0.75f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(formatHms(durationMs), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        Text(
            item.title,
            style = MaterialTheme.typography.titleMedium,
            minLines = 2, // reserve two lines so 1- and 2-line cards are the same height
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 8.dp),
        )
        if (showSource) {
            Text(
                entry.sourceTitle,
                style = MaterialTheme.typography.labelMedium,
                color = TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
            )
        }
    }
}

private class VideoFrame(val path: String?, val loading: Boolean)

/** A frame grabbed from the video, for files whose Telegram thumbnail is missing or black. */
@Composable
private fun rememberVideoFrame(entry: LibraryEntry, enabled: Boolean): VideoFrame {
    val telegram: TelegramService = koinInject()
    var path by remember(entry.sourceId, entry.item.messageId) { mutableStateOf<String?>(null) }
    var done by remember(entry.sourceId, entry.item.messageId) { mutableStateOf(false) }
    LaunchedEffect(entry.sourceId, entry.item.messageId, enabled) {
        // A saved frame shows at once, before the Telegram thumbnail is even checked.
        if (path == null) path = orNull { telegram.savedVideoFramePath(entry.item, entry.sourceId) }
        if (path == null && enabled) path = orNull { telegram.videoFramePath(entry.item, entry.sourceId) }
        if (path != null || enabled) done = true
    }
    return VideoFrame(path, loading = enabled && !done)
}

/** Telegram's duration, or for documents the one read from the file header once the card shows. */
@Composable
private fun rememberDurationMs(entry: LibraryEntry): Long {
    val telegram: TelegramService = koinInject()
    var durationMs by remember(entry.sourceId, entry.item.messageId) { mutableStateOf(entry.item.durationMs) }
    LaunchedEffect(entry.sourceId, entry.item.messageId) {
        if (durationMs <= 0) durationMs = orNull { telegram.durationMs(entry.item, entry.sourceId) } ?: 0L
    }
    return durationMs
}

/** Like runCatching, but lets cancellation through so a left card stops at once. */
private inline fun <T> orNull(block: () -> T?): T? =
    try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }

@Composable
private fun rememberIsAlmostBlack(path: String?): Boolean {
    var black by remember(path) { mutableStateOf(false) }
    LaunchedEffect(path) {
        if (path != null) black = withContext(Dispatchers.IO) { averageLuma(path) }?.let { it < ALMOST_BLACK_LUMA } ?: false
    }
    return black
}

// Stricter than the frame picker's rule: a dark but real Telegram thumbnail is kept.
private const val ALMOST_BLACK_LUMA = 20f

@Composable
private fun SkeletonPulse(modifier: Modifier) {
    val alpha by rememberInfiniteTransition(label = "skeleton").animateFloat(
        initialValue = 0.04f,
        targetValue = 0.16f,
        animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
        label = "skeletonAlpha",
    )
    Box(modifier.background(Color.White.copy(alpha = alpha)))
}

/** Corner overlay on a library card: download / in-progress (tap to cancel) / downloaded. */
@Composable
private fun DownloadBadge(
    offline: Boolean,
    downloadState: DownloadState?,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = Ink.copy(alpha = 0.6f)
    when {
        offline -> Box(
            modifier.size(30.dp).clip(CircleShape).background(bg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.DownloadDone, contentDescription = "Downloaded", tint = Teal, modifier = Modifier.size(18.dp))
        }
        downloadState is DownloadState.Running -> Box(
            modifier.size(30.dp).clip(CircleShape).background(bg).clickable(onClick = onCancel),
            contentAlignment = Alignment.Center,
        ) {
            if (downloadState.totalBytes > 0) {
                CircularProgressIndicator(
                    progress = { downloadState.progress },
                    color = Violet,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(26.dp),
                )
            } else {
                CircularProgressIndicator(color = Violet, strokeWidth = 2.dp, modifier = Modifier.size(26.dp))
            }
            Icon(Icons.Filled.Close, contentDescription = "Cancel download", tint = Color.White, modifier = Modifier.size(14.dp))
        }
        else -> Box(
            modifier.size(30.dp).clip(CircleShape).background(bg).clickable(onClick = onDownload),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Download, contentDescription = "Download for offline", tint = Color.White, modifier = Modifier.size(18.dp))
        }
    }
}
