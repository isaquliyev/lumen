package com.lumen.player.feature.foryou

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.lumen.player.core.AppEvents
import com.lumen.player.core.db.DownloadJobDao
import com.lumen.player.core.db.JobStatus
import com.lumen.player.core.db.RecommendationEntity
import com.lumen.player.core.design.CoverImage
import com.lumen.player.core.design.EmptyState
import com.lumen.player.core.design.LocalAccent
import com.lumen.player.core.design.LumenColors
import com.lumen.player.core.design.LumenType
import com.lumen.player.core.design.PillButton
import com.lumen.player.core.design.Radii
import com.lumen.player.core.design.SectionHeader
import com.lumen.player.core.design.Space
import com.lumen.player.core.net.isOffline
import com.lumen.player.data.RecommendationEngine
import com.lumen.player.download.DownloadQueue
import com.lumen.player.download.DownloadRequest
import com.lumen.player.download.JobFailure
import com.lumen.player.download.sources.YtDlpError
import com.lumen.player.download.StreamPlaylist
import com.lumen.player.download.decodeRequest
import com.lumen.player.feature.shell.ForYouRoute
import com.lumen.player.feature.shell.LocalBottomSpace
import com.lumen.player.feature.shell.LocalNav
import com.lumen.player.feature.shell.LocalPlayer
import com.lumen.player.feature.shell.bottomPadding
import com.lumen.player.playback.Streams
import com.lumen.player.playback.streamIdOf
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val CONTEXT_NAME = "For you"

// the "For you" list: songs to discover, streamed when tapped, downloadable with +
@HiltViewModel
class ForYouViewModel @Inject constructor(
    private val engine: RecommendationEngine,
    private val playlist: StreamPlaylist,
    private val downloads: DownloadQueue,
    private val events: AppEvents,
    jobDao: DownloadJobDao,
) : ViewModel() {
    val songs: StateFlow<List<RecommendationEntity>> = engine.current.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val refreshing = engine.refreshing
    val owned: StateFlow<Set<Long>> = jobDao.observeLibraryDeezerLinks().map { list -> list.map { it.deezerId }.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())
    val downloading: StateFlow<Set<Long>> = downloads.jobs.map { jobs ->
        jobs.filter { it.status == JobStatus.QUEUED || it.status == JobStatus.RUNNING }
            .mapNotNull { (runCatching { decodeRequest(it.request) }.getOrNull() as? DownloadRequest.DeezerPick)?.deezerId }.toSet()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    // the song whose audio is being found (a few seconds)
    private val _preparing = MutableStateFlow<Long?>(null)
    val preparing: StateFlow<Long?> = _preparing.asStateFlow()
    private var job: Job? = null

    init {
        engine.refreshIfStale()
    }

    fun play(index: Int) {
        val list = songs.value
        val rec = list.getOrNull(index) ?: return
        job?.cancel()
        _preparing.value = rec.deezerId
        job = viewModelScope.launch {
            try {
                playlist.play(list, index, CONTEXT_NAME)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                events.show(
                    when {
                        e.isOffline() -> "No internet connection."
                        e is YtDlpError && e.botCheck -> "YouTube asked to confirm you're not a bot. Try again later."
                        e is JobFailure -> e.message ?: "Couldn't play this song right now."
                        else -> "Couldn't play this song right now."
                    }
                )
            } finally {
                if (_preparing.value == rec.deezerId) _preparing.value = null
            }
        }
    }

    fun refresh() {
        engine.refreshNow()
        events.show("Finding new songs for you…")
    }

    fun dismiss(rec: RecommendationEntity) {
        engine.dismiss(rec.deezerId)
        events.show("You won't see “${rec.title}” again")
    }

    // the download uses the audio that was streamed, when the song was played already
    fun download(rec: RecommendationEntity) = viewModelScope.launch {
        downloads.enqueue(DownloadRequest.DeezerPick(rec.deezerId, Streams.videoFor(rec.deezerId) ?: rec.videoId), rec.title, rec.artist, rec.coverUrl)
        events.show("Downloading “${rec.title}”")
    }
}

// the "For you" row on Home
fun LazyListScope.forYouSection(viewModel: ForYouViewModel) {
    item(key = "for_you") { ForYouRow(viewModel) }
}

@Composable
private fun ForYouRow(viewModel: ForYouViewModel) {
    val songs by viewModel.songs.collectAsStateWithLifecycle()
    val preparing by viewModel.preparing.collectAsStateWithLifecycle()
    val player = LocalPlayer.current
    val nowPlaying by player.nowPlaying.collectAsStateWithLifecycle()
    val nav = LocalNav.current
    val accent = LocalAccent.current.accent
    if (songs.isEmpty()) return
    Column {
        SectionHeader("For you", Modifier.padding(top = 12.dp), overline = "New finds, refreshed daily", action = "See all") { nav.open(ForYouRoute) }
        LazyRow(contentPadding = PaddingValues(horizontal = Space.side), horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.testTag("home_for_you")) {
            itemsIndexed(songs, key = { _, it -> it.deezerId }) { index, rec ->
                val current = nowPlaying?.id == streamIdOf(rec.deezerId)
                Column(Modifier.width(140.dp).clickable { if (current) player.connection.playPause() else viewModel.play(index) }.testTag("for_you_${rec.deezerId}")) {
                    Box {
                        CoverImage(rec.coverUrl, rec.title, Modifier.size(140.dp), radius = Radii.card, letterSize = LumenType.display.fontSize)
                        if (preparing == rec.deezerId) {
                            Box(Modifier.size(140.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(Radii.card)).background(LumenColors.ink.copy(alpha = 0.5f)), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(Modifier.size(28.dp), color = LumenColors.paper, strokeWidth = 2.5.dp)
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(rec.title, style = LumenType.label, color = if (current) accent else LumenColors.paper, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(rec.artist, style = LumenType.numeric, color = LumenColors.paper3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
fun ForYouScreen(viewModel: ForYouViewModel = hiltViewModel()) {
    val songs by viewModel.songs.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val preparing by viewModel.preparing.collectAsStateWithLifecycle()
    val owned by viewModel.owned.collectAsStateWithLifecycle()
    val downloading by viewModel.downloading.collectAsStateWithLifecycle()
    val player = LocalPlayer.current
    val nowPlaying by player.nowPlaying.collectAsStateWithLifecycle()
    val isPlaying by player.isPlaying.collectAsStateWithLifecycle()
    val nav = LocalNav.current
    val accent = LocalAccent.current.accent

    LazyColumn(Modifier.fillMaxSize(), contentPadding = bottomPadding(LocalBottomSpace.current)) {
        item {
            Column(Modifier.statusBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { nav.back() }, modifier = Modifier.testTag("for_you_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = LumenColors.paper)
                    }
                    Spacer(Modifier.weight(1f))
                    if (refreshing) {
                        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(20.dp), color = accent, strokeWidth = 2.dp)
                        }
                    } else {
                        IconButton(onClick = viewModel::refresh, modifier = Modifier.testTag("for_you_refresh")) {
                            Icon(Icons.Rounded.Refresh, "New list", tint = LumenColors.paper)
                        }
                    }
                }
                Column(Modifier.padding(horizontal = Space.side)) {
                    Text("For you", style = LumenType.displayLarge, color = LumenColors.paper)
                    Text("New finds from what you play, refreshed daily", style = LumenType.label, color = LumenColors.paper2)
                    Spacer(Modifier.height(16.dp))
                    if (songs.isNotEmpty()) {
                        PillButton("Play", { viewModel.play(0) }, icon = Icons.Rounded.PlayArrow, modifier = Modifier.testTag("for_you_play"))
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }
        }
        if (songs.isEmpty()) {
            item {
                if (refreshing) Text("Finding songs for you…", style = LumenType.label, color = LumenColors.paper3, modifier = Modifier.padding(Space.side))
                else EmptyState("Nothing yet.", "Listen to a few songs, then come back for new finds.")
            }
        }
        itemsIndexed(songs, key = { _, it -> it.deezerId }) { index, rec ->
            val current = nowPlaying?.id == streamIdOf(rec.deezerId)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { if (current) player.connection.playPause() else viewModel.play(index) }
                    .testTag("for_you_row_${rec.deezerId}")
                    .height(64.dp)
                    .padding(start = Space.side, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    CoverImage(rec.coverUrl, rec.title, Modifier.size(48.dp))
                    if (preparing == rec.deezerId || (current && isPlaying)) {
                        Box(Modifier.size(48.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(Radii.listCover)).background(LumenColors.ink.copy(alpha = 0.5f)), contentAlignment = Alignment.Center) {
                            if (preparing == rec.deezerId) CircularProgressIndicator(Modifier.size(18.dp), color = LumenColors.paper, strokeWidth = 2.dp)
                            else Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
                        }
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(rec.title, style = LumenType.body, color = if (current) accent else LumenColors.paper, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${rec.artist} · ${rec.reason}", style = LumenType.label, color = LumenColors.paper2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                when (rec.deezerId) {
                    in owned -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.DownloadDone, "Downloaded", tint = accent) }
                    in downloading -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(18.dp), color = accent, strokeWidth = 2.dp)
                    }
                    else -> IconButton(onClick = { viewModel.download(rec) }, modifier = Modifier.testTag("for_you_add_${rec.deezerId}")) {
                        Icon(Icons.Rounded.Add, "Download", tint = LumenColors.paper)
                    }
                }
                IconButton(onClick = { viewModel.dismiss(rec) }, modifier = Modifier.testTag("for_you_dismiss_${rec.deezerId}")) {
                    Icon(Icons.Rounded.Close, "Not interested", tint = LumenColors.paper3)
                }
            }
        }
    }
}
