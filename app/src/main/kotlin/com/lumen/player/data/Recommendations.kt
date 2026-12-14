package com.lumen.player.data

import android.util.Log
import com.lumen.player.core.ApplicationScope
import com.lumen.player.core.db.LumenDatabase
import com.lumen.player.core.db.RecFeedback
import com.lumen.player.core.db.RecommendationEntity
import com.lumen.player.core.db.StatsDao
import com.lumen.player.core.util.AudioCandidate
import com.lumen.player.core.util.coreTitle
import com.lumen.player.core.util.normalize
import com.lumen.player.download.sources.DeezerApi
import com.lumen.player.download.sources.DzTrack
import com.lumen.player.download.sources.LastFmApi
import com.lumen.player.download.sources.NewPipeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlin.math.abs
import javax.inject.Inject
import javax.inject.Singleton

private const val DAY = 86_400_000L
private const val LIST_SIZE = 30
private const val NEW_ARTIST_SHARE = 0.7

// "Artist|Title" without accents, symbols or version tags, to spot the same song from different sources
fun songKey(artist: String, title: String) = normalize(artist) + "|" + normalize(coreTitle(title))

// a YouTube video's artist and title: "Artist - Topic" channels, "Artist - Title" names, else the channel
private val VIDEO_NOISE = Regex("""\s*[(\[](official|lyric|audio|video|hd|4k|visuali[sz]er|explicit)[^)\]]*[)\]]""", RegexOption.IGNORE_CASE)

fun videoSong(item: AudioCandidate): Pair<String, String>? {
    val title = item.title.replace(VIDEO_NOISE, "").substringBefore(" | ").trim()
    val (artist, name) = when {
        item.channel.endsWith(" - Topic") -> item.channel.removeSuffix(" - Topic") to title
        " - " in title -> title.substringBefore(" - ").trim() to title.substringAfter(" - ").trim()
        else -> item.channel to title
    }
    return if (artist.isBlank() || name.isBlank()) null else artist to name
}

// builds the daily "For you" list: songs the user does not have, mostly by artists they do not have,
// from three "listeners like you" sources: YouTube Music radios, Deezer related artists, Last.fm (with a key)
@Singleton
class RecommendationEngine @Inject constructor(
    private val db: LumenDatabase,
    private val stats: StatsDao,
    private val deezer: DeezerApi,
    private val newPipe: NewPipeSource,
    private val lastFm: LastFmApi,
    private val settings: SettingsRepository,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val dao = db.recommendationDao()
    private val mutex = Mutex()
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    val current: Flow<List<RecommendationEntity>> = dao.observeCurrent()

    // once a day: a list older than 20 hours (or a short one) is rebuilt when the app opens
    fun refreshIfStale() = scope.launch { refresh(force = false) }

    fun refreshNow() = scope.launch { refresh(force = true) }

    fun dismiss(deezerId: Long) = scope.launch { dao.setFeedback(deezerId, RecFeedback.DISMISSED) }

    private class Candidate(val title: String, val artist: String) {
        var score = 0.0
        val seeds = LinkedHashSet<String>()
        var track: DzTrack? = null
        var videoId: String? = null
        var durationSec: Int? = null
    }

    private suspend fun refresh(force: Boolean) {
        if (!mutex.tryLock()) return
        _refreshing.value = true
        try {
            val now = System.currentTimeMillis()
            if (!force) {
                val built = dao.listCreatedAt()
                val size = dao.observeCurrent().first().size
                if (built != null && now - built < 20 * 60 * 60_000L && size >= 10) return
            }
            val started = System.currentTimeMillis()
            val rows = build(now)
            if (rows.isNotEmpty()) dao.replaceList(rows, pruneBefore = now - 60 * DAY)
            Log.i("Lumen", "recommendations: ${rows.size} songs (${rows.count { it.newArtist }} new artists) in ${System.currentTimeMillis() - started} ms")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Lumen", "recommendations failed", e)
        } finally {
            _refreshing.value = false
            mutex.unlock()
        }
    }

    private suspend fun build(now: Long): List<RecommendationEntity> {
        // what the library already has (hidden songs count as owned, so they are never suggested)
        val active = db.trackDao().allActive()
        val activeIds = active.map { it.id }.toSet()
        val links = db.trackArtistDao().observeAll().first().filter { it.trackId in activeIds }
        val mainArtist = links.filter { it.position == 0 }.associate { it.trackId to it.name }
        val libraryArtists = links.map { normalize(it.name) }.toSet()
        val ownedDeezer = active.mapNotNull { it.deezerId }.toSet()
        val ownedKeys = active.map { songKey(mainArtist[it.id].orEmpty(), it.title) }.toSet()

        // what was suggested before: dismissed or skipped songs never come back, and neither do artists
        // with two of those; songs shown in the last week wait, so the list changes every day
        val history = dao.all()
        val blocked = history.filter { it.feedback != RecFeedback.NONE || it.createdAt > now - 7 * DAY }
        val blockedIds = blocked.map { it.deezerId }.toSet()
        val blockedKeys = blocked.map { songKey(it.artist, it.title) }.toSet()
        val badArtists = history.filter { it.feedback != RecFeedback.NONE }.groupingBy { normalize(it.artist) }.eachCount().filter { it.value >= 2 }.keys

        // seeds: the songs and artists listened to most in the last 30 days (all time when that is empty);
        // songs in playlists kept out of the Library (study mixes, podcasts) are not used, but hidden
        // artists and albums are: they are still the user's taste
        val visible = db.trackDao().idsOutsideHiddenPlaylists().toSet()
        val songSeeds = (stats.topTracksByTime(now - 30 * DAY, now, 30, true, emptyList()).first()
            .ifEmpty { stats.topTracksByTime(0, now, 30, true, emptyList()).first() })
            .filter { it.trackId in visible }.take(6).mapNotNull { db.trackDao().get(it.trackId) }
        val visibleArtists = links.filter { it.trackId in visible }.map { it.artistId }.toSet()
        val artistSeeds = (stats.topArtists(now - 30 * DAY, now, 20, true, emptyList()).first()
            .ifEmpty { stats.topArtists(0, now, 20, true, emptyList()).first() })
            .filter { it.artistId in visibleArtists }.take(6).mapNotNull { db.artistDao().get(it.artistId) }
        if (songSeeds.isEmpty() && artistSeeds.isEmpty()) return emptyList()

        val candidates = LinkedHashMap<String, Candidate>()
        fun add(title: String, artist: String, weight: Double, seed: String, track: DzTrack? = null, videoId: String? = null, durationSec: Int? = null) {
            if (weight <= 0) return
            val c = candidates.getOrPut(songKey(artist, title)) { Candidate(title, artist) }
            c.score += weight
            c.seeds += seed
            if (c.track == null) c.track = track
            if (c.videoId == null) c.videoId = videoId
            if (c.durationSec == null) c.durationSec = durationSec ?: track?.duration
        }
        val artistBoost = HashMap<String, Double>()

        // 1. YouTube Music radio of each top song (Google's "listeners also play")
        songSeeds.take(5).forEachIndexed { si, song ->
            val video = song.youtubeId ?: return@forEachIndexed
            val seed = mainArtist[song.id].orEmpty()
            val weight = 1.0 - si * 0.1
            safe("YouTube mix") { newPipe.mix(video) }.forEachIndexed { i, item ->
                val duration = item.durationSec
                if (item.videoId == video || (duration != null && duration !in 90..600)) return@forEachIndexed
                val (artist, title) = videoSong(item) ?: return@forEachIndexed
                add(title, artist, weight * (1.0 - i / 40.0).coerceAtLeast(0.2), seed, videoId = item.videoId, durationSec = duration)
            }
        }

        // 2. Deezer: popular songs of related artists, plus the artist's radio
        artistSeeds.take(5).forEachIndexed { ai, artist ->
            val id = artist.deezerId ?: return@forEachIndexed
            val weight = 1.0 - ai * 0.1
            safe("Deezer related") { deezer.relatedArtists(id, 6) }.forEachIndexed { ri, related ->
                safe("Deezer top") { deezer.artistTop(related.id, 3) }.forEachIndexed { ti, t ->
                    add(t.title, t.artist.name, 0.8 * weight * (1.0 - ri * 0.1) * (1.0 - ti * 0.15), artist.name, track = t)
                }
            }
            safe("Deezer radio") { deezer.artistRadio(id, 20) }.forEachIndexed { i, t ->
                add(t.title, t.artist.name, 0.5 * weight * (1.0 - i / 30.0), artist.name, track = t)
            }
        }

        // 3. Last.fm "similar" songs and artists, only with the user's own key
        settings.current().lastFmKey?.takeIf { it.isNotBlank() }?.let { key ->
            songSeeds.take(5).forEachIndexed { si, song ->
                val seed = mainArtist[song.id] ?: return@forEachIndexed
                safe("Last.fm tracks") { lastFm.similarTracks(key, seed, coreTitle(song.title), 30) }.forEach { t ->
                    add(t.title, t.artist, 1.2 * t.match * (1.0 - si * 0.1), seed)
                }
            }
            artistSeeds.take(5).forEach { artist ->
                safe("Last.fm artists") { lastFm.similarArtists(key, artist.name, 15) }.forEach { a ->
                    artistBoost.merge(normalize(a.name), 0.5 * a.match, Double::plus)
                }
            }
        }

        // songs several favourites lead to score higher; then the filters
        val ranked = candidates.values.onEach { c ->
            c.score = c.score * (1 + 0.4 * (c.seeds.size - 1)) + (artistBoost[normalize(c.artist)] ?: 0.0)
        }.filter { c ->
            val key = songKey(c.artist, c.title)
            key !in ownedKeys && key !in blockedKeys && normalize(c.artist) !in badArtists
        }.sortedByDescending { it.score }

        // pick about 70% new artists and 30% known ones, at most two songs per artist; each pick
        // gets its Deezer song (cover, album, length), which is also what the download uses
        val wantNew = (LIST_SIZE * NEW_ARTIST_SHARE).toInt()
        val wantKnown = LIST_SIZE - wantNew
        val picked = ArrayList<Pair<Candidate, DzTrack>>()
        val perArtist = HashMap<String, Int>()
        var newCount = 0
        var knownCount = 0
        var lookups = 0
        for (c in ranked) {
            if (newCount >= wantNew && knownCount >= wantKnown) break
            val isNew = normalize(c.artist) !in libraryArtists
            if (isNew && newCount >= wantNew && knownCount < wantKnown) continue
            if (!isNew && knownCount >= wantKnown && newCount < wantNew) continue
            if ((perArtist[normalize(c.artist)] ?: 0) >= 2) continue
            val track = c.track ?: if (lookups++ < 80) safe("Deezer match") { listOfNotNull(match(c)) }.firstOrNull() else null
            if (track == null || track.id in ownedDeezer || track.id in blockedIds || picked.any { it.second.id == track.id }) continue
            picked += c to track
            perArtist.merge(normalize(c.artist), 1, Int::plus)
            if (isNew) newCount++ else knownCount++
        }

        return picked.sortedByDescending { it.first.score }.mapIndexed { i, (c, t) ->
            val isNew = normalize(c.artist) !in libraryArtists
            RecommendationEntity(
                deezerId = t.id,
                title = t.title,
                artist = t.artist.name,
                album = t.album?.title,
                coverUrl = t.album?.coverMedium,
                coverBig = t.album?.coverXl ?: t.album?.coverMedium,
                durationMs = (t.duration.takeIf { it > 0 } ?: c.durationSec ?: 0) * 1000L,
                videoId = c.videoId,
                reason = if (isNew) "Because you like ${c.seeds.first()}" else "More from ${t.artist.name}",
                newArtist = isNew,
                position = i,
                inList = true,
                feedback = RecFeedback.NONE,
                createdAt = now,
            )
        }
    }

    // the Deezer song for a YouTube or Last.fm find, checked by length when it is known
    private suspend fun match(c: Candidate): DzTrack? {
        val hits = deezer.precise(c.artist, coreTitle(c.title)).ifEmpty { deezer.search("${c.artist} ${coreTitle(c.title)}", 5) }
        val duration = c.durationSec
        return hits.firstOrNull { duration == null || abs(it.duration - duration) <= 10 }
            ?.takeIf { normalize(it.artist.name).let { a -> a.contains(normalize(c.artist)) || normalize(c.artist).contains(a) } }
    }

    // one source failing (YouTube, Deezer or Last.fm) must not stop the others
    private suspend fun <T> safe(what: String, block: suspend () -> List<T>): List<T> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("Lumen", "recommendations: $what failed: ${e.message?.take(120)}")
        emptyList()
    }
}
