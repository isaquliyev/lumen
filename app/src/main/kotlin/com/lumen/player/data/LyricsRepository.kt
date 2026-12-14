package com.lumen.player.data

import com.lumen.player.core.db.LyricsKind
import com.lumen.player.core.db.TrackRow
import com.lumen.player.core.storage.LumenPaths
import com.lumen.player.core.util.ParsedLyrics
import com.lumen.player.core.util.parseLyrics
import com.lumen.player.download.sources.LrcLibApi
import com.lumen.player.playback.isStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

data class TrackLyrics(val kind: LyricsKind, val parsed: ParsedLyrics?)

@Singleton
class LyricsRepository @Inject constructor(private val paths: LumenPaths, private val lrcLib: LrcLibApi) {
    // lyrics of streamed songs, found online while they play (memory only, like the streams)
    private val streamed = ConcurrentHashMap<String, TrackLyrics>()

    suspend fun load(track: TrackRow): TrackLyrics = withContext(Dispatchers.IO) {
        if (isStream(track.id)) return@withContext loadStreamed(track)
        val file = when (track.lyricsKind) {
            LyricsKind.SYNCED -> paths.syncedLyrics(track.id)
            LyricsKind.PLAIN -> paths.plainLyrics(track.id)
            else -> null
        }
        val parsed = file?.takeIf { it.exists() }?.readText()?.let(::parseLyrics)
        // only timed lyrics with real text are shown; anything else counts as no lyrics
        val usable = parsed != null && parsed.synced && parsed.lines.any { it.text.isNotBlank() }
        when {
            usable -> TrackLyrics(LyricsKind.SYNCED, parsed)
            track.lyricsKind == LyricsKind.INSTRUMENTAL -> TrackLyrics(LyricsKind.INSTRUMENTAL, null)
            else -> TrackLyrics(LyricsKind.NONE, null)
        }
    }

    // the same lyrics site and rules as a download; "none found" is not kept, so a later play tries again
    private suspend fun loadStreamed(track: TrackRow): TrackLyrics {
        streamed[track.id]?.let { return it }
        val result = lrcLib.fetch(track.title, track.artistLine.orEmpty(), track.albumTitle, (track.durationMs / 1000).toInt())
        val parsed = result.text?.let(::parseLyrics)
        val lyrics = when {
            parsed != null && parsed.synced && parsed.lines.any { it.text.isNotBlank() } -> TrackLyrics(LyricsKind.SYNCED, parsed)
            result.kind == LyricsKind.INSTRUMENTAL -> TrackLyrics(LyricsKind.INSTRUMENTAL, null)
            else -> return TrackLyrics(LyricsKind.NONE, null)
        }
        streamed[track.id] = lyrics
        return lyrics
    }
}
