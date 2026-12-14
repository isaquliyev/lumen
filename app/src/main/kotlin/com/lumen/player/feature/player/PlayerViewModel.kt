package com.lumen.player.feature.player

import com.lumen.player.playback.PlayMode
import com.lumen.player.core.AppEvents
import com.lumen.player.core.db.DownloadJobDao
import com.lumen.player.core.db.JobStatus
import com.lumen.player.download.DownloadQueue
import com.lumen.player.download.DownloadRequest
import com.lumen.player.download.StreamSaver
import com.lumen.player.download.decodeRequest
import com.lumen.player.playback.Streams
import kotlinx.coroutines.flow.combine
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lumen.player.core.db.PlayContext
import com.lumen.player.core.db.TrackArtistDao
import com.lumen.player.core.db.TrackArtistName
import com.lumen.player.core.db.TrackRow
import com.lumen.player.core.design.Accent
import com.lumen.player.core.design.accentFor
import com.lumen.player.core.util.CoverTone
import com.lumen.player.core.util.seededTone
import com.lumen.player.data.LyricsRepository
import com.lumen.player.data.SettingsRepository
import com.lumen.player.data.TrackLyrics
import com.lumen.player.data.TrackRepository
import com.lumen.player.playback.PlaybackContextHolder
import com.lumen.player.playback.PlaybackExtras
import com.lumen.player.playback.PlayerConnection
import com.lumen.player.playback.QueueManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class PlayerViewModel @Inject constructor(
    val connection: PlayerConnection,
    private val queue: QueueManager,
    private val tracks: TrackRepository,
    private val extras: PlaybackExtras,
    trackArtistDao: TrackArtistDao,
    lyricsRepository: LyricsRepository,
    contextHolder: PlaybackContextHolder,
    private val settings: SettingsRepository,
    private val saver: StreamSaver,
    private val events: AppEvents,
    downloads: DownloadQueue,
    jobDao: DownloadJobDao,
) : ViewModel() {
    val nowPlaying = connection.nowPlaying
    val isPlaying = connection.isPlaying
    val durationMs = connection.durationMs
    val repeatMode = connection.repeatMode
    val mode = connection.mode
    val queueUi = connection.queueUi
    val context = contextHolder.flow
    val sleep = extras.sleep
    val playMode: StateFlow<PlayMode> = settings.settings.map { it.playMode }.stateIn(viewModelScope, SharingStarted.Eagerly, PlayMode.ORDERED)

    // null unless the playing song is streamed
    val streamSave: StateFlow<StreamSave?> = combine(nowPlaying, jobDao.observeLibraryDeezerLinks(), downloads.jobs) { row, links, jobs ->
        val info = row?.id?.let(Streams::get) ?: return@combine null
        when {
            links.any { it.deezerId == info.deezerId } -> StreamSave.SAVED
            jobs.any { job ->
                (job.status == JobStatus.QUEUED || job.status == JobStatus.RUNNING) &&
                    (runCatching { decodeRequest(job.request) }.getOrNull() as? DownloadRequest.DeezerPick)?.deezerId == info.deezerId
            } -> StreamSave.SAVING
            else -> StreamSave.NONE
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun saveStream() = viewModelScope.launch {
        val info = nowPlaying.value?.id?.let(Streams::get) ?: return@launch
        saver.save(info)
        events.show("Downloading “${info.title}”")
    }

    private val currentId = nowPlaying.map { it?.id }.distinctUntilChanged()

    val lyrics: StateFlow<TrackLyrics?> = nowPlaying.map { it?.let { row -> row.id to row.lyricsKind } }.distinctUntilChanged()
        .mapLatest { pair -> pair?.let { nowPlaying.value?.let { row -> lyricsRepository.load(row) } } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val artists: StateFlow<List<TrackArtistName>> = currentId.mapLatest { id -> id?.let { trackArtistDao.artistsOf(it) }.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // the player's accent comes from the playing song's cover
    val accent: StateFlow<Accent?> = nowPlaying.map { row ->
        row?.let { accentFor(it.toneHue?.let { hue -> CoverTone(hue, it.toneSat ?: 0.5f) } ?: seededTone(it.title)) }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun position(intervalMs: Long = 250) = connection.position(intervalMs)

    fun setPlayMode(on: PlayMode, type: PlayContext, id: String?) = viewModelScope.launch {
        settings.setPlayMode(on)
        if (context.value.type == type && context.value.id == id && mode.value != on) queue.setMode(on)
    }

    fun play(rows: List<TrackRow>, index: Int, context: PlayContext, contextId: String?, name: String, mode: PlayMode = PlayMode.ORDERED) =
        viewModelScope.launch { queue.play(rows, index, context, contextId, name, mode) }

    fun playIds(ids: List<String>, context: PlayContext = PlayContext.QUEUE, name: String = "Your queue") = viewModelScope.launch {
        queue.play(tracks.rows(ids), 0, context, null, name)
    }

    fun playNext(rows: List<TrackRow>) = viewModelScope.launch { queue.enqueue(rows) }
    fun addToQueue(rows: List<TrackRow>) = viewModelScope.launch { queue.enqueue(rows) }
    fun clearUserQueue() = viewModelScope.launch { queue.clearUserQueue() }
    fun setLiked(id: String, liked: Boolean) = viewModelScope.launch { tracks.setLiked(id, liked) }

    fun sleepIn(minutes: Int) = extras.sleepIn(minutes)
    fun sleepAtEndOfSong() = extras.sleepAtEndOfSong()
    fun cancelSleep() = extras.cancelSleep()
}
