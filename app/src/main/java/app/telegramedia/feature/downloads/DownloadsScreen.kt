package app.telegramedia.feature.downloads

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.telegramedia.data.OfflineEntry
import app.telegramedia.player.SubtitleLanguages
import app.telegramedia.telegram.MediaKind
import app.telegramedia.ui.components.rememberSmallFilePath
import app.telegramedia.ui.theme.Ink
import app.telegramedia.ui.theme.InkCard
import app.telegramedia.ui.theme.Teal
import app.telegramedia.ui.theme.TextMuted
import app.telegramedia.ui.theme.TextSecondary
import app.telegramedia.ui.theme.Violet
import app.telegramedia.util.formatBytes
import app.telegramedia.util.formatHms
import coil3.compose.AsyncImage
import org.koin.androidx.compose.koinViewModel
import java.io.File

// Prebuffer choices surfaced in the UI (seconds); 0 = off.
private val PREBUFFER_OPTIONS = listOf(0 to "Off", 30 to "30s", 60 to "1 min", 120 to "2 min")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(
    onPlay: (OfflineEntry) -> Unit,
    onBack: () -> Unit,
    viewModel: DownloadsViewModel = koinViewModel(),
) {
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    val cacheBytes by viewModel.cacheBytes.collectAsStateWithLifecycle()
    val prebufferSecs by viewModel.prebufferSecs.collectAsStateWithLifecycle()
    val subtitleLanguage by viewModel.subtitleLanguage.collectAsStateWithLifecycle()
    val offlineBytes = entries.sumOf { it.sizeBytes }

    Scaffold(
        containerColor = Ink,
        topBar = {
            TopAppBar(
                title = { Text("Downloads", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = TextSecondary)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Ink,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(12.dp, 4.dp, 12.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                SectionCard {
                    SectionLabel("Playback")
                    Text(
                        "Buffer ahead before playback starts, to ride out a poor connection.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted,
                        modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PREBUFFER_OPTIONS.forEach { (secs, label) ->
                            FilterChip(
                                selected = prebufferSecs == secs,
                                onClick = { viewModel.setPrebufferSecs(secs) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Violet),
                            )
                        }
                    }
                    Text(
                        "Subtitles to turn on when a video has them.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted,
                        modifier = Modifier.padding(top = 14.dp, bottom = 8.dp),
                    )
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SubtitleLanguages.all.forEach { language ->
                            FilterChip(
                                selected = subtitleLanguage == language.id,
                                onClick = { viewModel.setSubtitleLanguage(language.id) },
                                label = { Text(language.label) },
                                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Violet),
                            )
                        }
                    }
                }
            }
            item {
                SectionCard {
                    SectionLabel("Storage")
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Offline downloads: ${formatBytes(offlineBytes)}", color = TextSecondary, style = MaterialTheme.typography.bodyMedium)
                            Text("Streamed cache: ${formatBytes(cacheBytes)}", color = TextMuted, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = viewModel::clearCache, enabled = cacheBytes > 0) {
                            Text("Clear cache")
                        }
                    }
                }
            }
            if (entries.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
                        Text("No offline downloads yet.", color = TextMuted)
                    }
                }
            } else {
                items(entries, key = { it.key }) { entry ->
                    OfflineRow(entry, onPlay = { onPlay(entry) }, onDelete = { viewModel.deleteOffline(entry) })
                }
            }
        }
    }
}

@Composable
private fun SectionCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(InkCard).padding(14.dp),
        content = content,
    )
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun OfflineRow(entry: OfflineEntry, onPlay: () -> Unit, onDelete: () -> Unit) {
    val thumbPath = rememberSmallFilePath(entry.thumbnailFileId)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(InkCard)
            .clickable(onClick = onPlay).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(84.dp).height(48.dp).clip(RoundedCornerShape(8.dp))
                .background(Brush.linearGradient(listOf(Violet.copy(alpha = 0.35f), Teal.copy(alpha = 0.25f)))),
            contentAlignment = Alignment.Center,
        ) {
            thumbPath?.let { path ->
                AsyncImage(
                    model = File(path),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Icon(
                if (entry.kind == MediaKind.AUDIO) Icons.Filled.MusicNote else Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(22.dp),
            )
        }
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(entry.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                buildString {
                    append(formatBytes(entry.sizeBytes))
                    if (entry.durationMs > 0) append(" · ${formatHms(entry.durationMs)}")
                },
                style = MaterialTheme.typography.labelMedium,
                color = TextMuted,
            )
        }
        IconButton(onClick = onDelete) {
            Icon(Icons.Filled.Delete, contentDescription = "Delete download", tint = TextSecondary)
        }
    }
}
