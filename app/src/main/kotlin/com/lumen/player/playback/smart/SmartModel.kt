package com.lumen.player.playback.smart

import com.lumen.player.core.db.EndReason
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.random.Random

// when (and in what weather) a song is or was played; null weather parts are unknown
data class Moment(val hour: Int, val weekend: Boolean, val weather: String? = null, val tempC: Float? = null, val isDay: Boolean? = null)

data class HourWeather(val kind: String, val tempC: Float, val isDay: Boolean)

data class PastPlay(
    val trackId: String,
    val startedAt: Long,
    val listenedMs: Long,
    val durationMs: Long,
    val reason: EndReason?,
    val picked: Boolean,
    val sessionId: String,
)

data class SongFeatures(val genre: String?, val bpm: Float?, val gainDb: Float?, val artistId: String?, val energy: Float? = null)

// one song of the current listening session (kept in memory by SmartQueue)
data class SessionPlay(val trackId: String, val at: Long, val skipped: Boolean)

// what is happening now: the song that plays, the songs before it in this session
data class SmartNow(
    val now: Long,
    val current: String?,
    val session: List<SessionPlay>,
)

// Smart play's scoring system. Built from the play history (read only); scores every song of the
// list being played for "what should come next" and picks with a weighted random choice
class SmartModel(
    plays: List<PastPlay>,
    private val features: Map<String, SongFeatures>,
    private val weather: Map<Long, HourWeather>,
    private val zone: ZoneId,
    builtAt: Long,
    private val w: SmartWeights = SmartWeights(),
) {
    private class Event(val weight: Double, val outcome: Double, val moment: Moment, val at: Long, val listenedMs: Long)

    private val events = HashMap<String, MutableList<Event>>()
    private val taste = HashMap<String, Double>()
    private val confidence = HashMap<String, Double>()
    private val songCount = HashMap<String, Double>()
    private val artistCount = HashMap<String, Double>()
    private val songPairs = HashMap<String, HashMap<String, Double>>()
    private val artistPairs = HashMap<String, HashMap<String, Double>>()
    private val songFlow = HashMap<String, HashMap<String, Double>>()
    private val artistFlow = HashMap<String, HashMap<String, Double>>()
    private val positives = ArrayList<Event>()
    private val genres = features.mapNotNull { (id, f) -> f.genre?.takeIf { it.isNotBlank() }?.let { id to genreKey(it) } }.toMap()

    init {
        val sorted = plays.sortedBy { it.startedAt }
        val sessions = LinkedHashMap<String, MutableList<Pair<PastPlay, Event>>>()
        for (play in sorted) {
            val outcome = outcome(play.listenedMs, play.durationMs, play.reason, play.picked) ?: continue
            val weight = 0.5.pow((builtAt - play.startedAt).coerceAtLeast(0) / DAY_MS / w.halfLifeDays)
            val event = Event(weight, outcome, momentAt(play.startedAt), play.startedAt, play.listenedMs)
            events.getOrPut(play.trackId) { ArrayList() }.add(event)
            if (outcome > 0) positives.add(event)
            sessions.getOrPut(play.sessionId) { ArrayList() }.add(play to event)
        }
        for ((id, list) in events) {
            val sumWeight = list.sumOf { it.weight }
            taste[id] = (list.sumOf { it.weight * it.outcome } + NEW_SONG_TASTE * w.tastePrior) / (sumWeight + w.tastePrior)
            confidence[id] = sumWeight
        }
        for (session in sessions.values) learnSession(session)
    }

    // songs and artists played (and liked) in the same session are neighbours in the user's taste;
    // the order inside a session teaches "after X comes Y"
    private fun learnSession(session: List<Pair<PastPlay, Event>>) {
        val good = session.filter { it.second.outcome > 0 }
        val weight = session.maxOf { it.second.weight }
        val pairWeight = weight / ln(2.0 + good.size)
        val songs = good.map { it.first.trackId }.distinct()
        val artists = songs.mapNotNull { features[it]?.artistId }.distinct()
        songs.forEach { songCount[it] = (songCount[it] ?: 0.0) + pairWeight }
        artists.forEach { artistCount[it] = (artistCount[it] ?: 0.0) + pairWeight }
        for (i in songs.indices) for (j in i + 1 until songs.size) addPair(songPairs, songs[i], songs[j], pairWeight)
        for (i in artists.indices) for (j in i + 1 until artists.size) addPair(artistPairs, artists[i], artists[j], pairWeight)
        for (k in 1 until session.size) {
            val (from, _) = session[k - 1]
            val (to, event) = session[k]
            if (from.trackId == to.trackId) continue
            val value = event.weight * event.outcome
            songFlow.getOrPut(from.trackId) { HashMap() }.merge(to.trackId, value, Double::plus)
            val fromArtist = features[from.trackId]?.artistId
            val toArtist = features[to.trackId]?.artistId
            if (fromArtist != null && toArtist != null && fromArtist != toArtist) {
                artistFlow.getOrPut(fromArtist) { HashMap() }.merge(toArtist, value, Double::plus)
            }
        }
    }

    private fun addPair(map: HashMap<String, HashMap<String, Double>>, a: String, b: String, value: Double) {
        map.getOrPut(a) { HashMap() }.merge(b, value, Double::plus)
        map.getOrPut(b) { HashMap() }.merge(a, value, Double::plus)
    }

    fun momentAt(time: Long): Moment {
        val local = Instant.ofEpochMilli(time).atZone(zone)
        val day = local.dayOfWeek
        val w = weather[time / HOUR_MS * 3600]
        return Moment(local.hour, day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY, w?.kind, w?.tempC, w?.isDay)
    }

    fun taste(id: String): Double = taste[id] ?: NEW_SONG_TASTE

    // 0..1: how alike two songs are: genre, tempo, loudness and energy (coShare can mix in co-listening)
    fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val featureA = features[a]
        val featureB = features[b]
        val artistA = featureA?.artistId
        val artistB = featureB?.artistId
        val songCo = cosine(songPairs, songCount, a, b)
        val artistCo = when {
            artistA == null || artistB == null -> 0.0
            artistA == artistB -> 1.0
            else -> cosine(artistPairs, artistCount, artistA, artistB)
        }
        val hasCo = (songCount[a] != null && songCount[b] != null) || artistA == artistB ||
            (artistA != null && artistB != null && artistCount[artistA] != null && artistCount[artistB] != null)
        val co = min(1.0, max(songCo, 0.8 * artistCo) / 0.4)
        val parts = ArrayList<Double>(3)
        val genreA = genres[a]
        val genreB = genres[b]
        if (genreA != null && genreB != null) parts.add(if (genreA == genreB) 1.0 else 0.0)
        val bpmA = featureA?.bpm?.takeIf { it > 0 }
        val bpmB = featureB?.bpm?.takeIf { it > 0 }
        if (bpmA != null && bpmB != null) parts.add(1 - min(1.0, tempoGap(bpmA, bpmB) / 40.0))
        val gainA = featureA?.gainDb?.takeIf { it != 0f }
        val gainB = featureB?.gainDb?.takeIf { it != 0f }
        if (gainA != null && gainB != null) parts.add(1 - min(1.0, abs(gainA - gainB) / 6.0))
        val energyA = featureA?.energy
        val energyB = featureB?.energy
        if (energyA != null && energyB != null) {
            val close = 1 - min(1.0, abs(energyA - energyB) / 0.3)
            parts.add(close)
            parts.add(close)
        }
        val featureScore = if (parts.isEmpty()) 0.5 else parts.average()
        return if (hasCo) w.coShare * co + (1 - w.coShare) * featureScore else featureScore
    }

    private fun cosine(pairs: Map<String, Map<String, Double>>, counts: Map<String, Double>, a: String, b: String): Double {
        val together = pairs[a]?.get(b) ?: return 0.0
        val countA = counts[a] ?: return 0.0
        val countB = counts[b] ?: return 0.0
        return together / sqrt(countA * countB)
    }

    // scores every song of the pool for the place after "now.current"
    fun scores(pool: List<String>, now: SmartNow, history: List<String> = emptyList()): Map<String, Double> {
        val moment = momentAt(now.now)
        val globalShare = share(positives, moment)
        val mood = moodSongs(now)
        val skips = now.session.filter { it.skipped && now.now - it.at < 30 * 60_000L }
        val skipStreak = now.session.takeLastWhile { it.skipped }.size
        val excluded = sessionExcluded(pool, now)
        val poolArtists = pool.mapNotNull { features[it]?.artistId }.distinct().size
        val recentArtists = (listOfNotNull(now.current) + history).take(2).map { features[it]?.artistId }
        val result = HashMap<String, Double>(pool.size)
        for (id in pool) {
            if (id == now.current || id in excluded) continue
            result[id] = score(id, now, moment, globalShare, mood, skips, skipStreak, poolArtists, recentArtists)
        }
        return result
    }

    private fun score(
        id: String,
        now: SmartNow,
        moment: Moment,
        globalShare: Double,
        mood: List<Pair<String, Double>>,
        skips: List<SessionPlay>,
        skipStreak: Int,
        poolArtists: Int,
        recentArtists: List<String?>,
    ): Double {
        val list = events[id].orEmpty()
        val songTaste = taste(id)
        var score = w.taste * songTaste
        val moodFit = moodFit(id, mood)
        // moment fit: how the song goes in moments like now, and how often it is played in them
        var momentFit = 0.0
        if (list.isNotEmpty()) {
            var weighted = 0.0
            var weightedOutcome = 0.0
            for (e in list) {
                val sim = momentSimilarity(e.moment, moment)
                weighted += e.weight * sim
                weightedOutcome += e.weight * sim * e.outcome
            }
            val momentTaste = (weightedOutcome + songTaste * 1.5) / (weighted + 1.5)
            val good = list.filter { it.outcome > 0 }
            val goodWeight = good.sumOf { it.weight }
            val habit = if (goodWeight > 0) {
                val lift = ln((share(good, moment) + 0.02) / (globalShare + 0.02)) / ln(2.0)
                (lift.coerceIn(-2.0, 2.0) / 2) * (goodWeight / (goodWeight + 3))
            } else 0.0
            momentFit = (momentTaste - songTaste) + 0.6 * habit
            score += w.moment * momentFit
        }
        // flow: what the user played after this song (and after its artist) before
        now.current?.let { current ->
            val direct = songFlow[current]?.get(id) ?: 0.0
            val fromArtist = features[current]?.artistId
            val toArtist = features[id]?.artistId
            val byArtist = if (fromArtist != null && toArtist != null) artistFlow[fromArtist]?.get(toArtist) ?: 0.0 else 0.0
            score += w.flow * tanh(direct + 0.3 * byArtist)
        }
        // mood: a calm song is followed by songs like it
        score += w.mood * (moodFit - 0.5)
        if (moodFit < 0.2) score -= w.moodFloor
        // songs like the ones just skipped wait for later
        if (skips.isNotEmpty()) {
            var penalty = 0.0
            for (skip in skips) penalty += w.skip * exp(-(now.now - skip.at) / (10 * 60_000.0)) * similarity(skip.trackId, id)
            score -= if (skipStreak >= 2) penalty * 1.4 else penalty
        }
        score -= tiredness(list, now.now)
        score += w.rediscover * rediscover(id, list, now.now, moodFit, momentFit)
        if (poolArtists >= 3) {
            val artist = features[id]?.artistId
            if (artist != null && artist == recentArtists.getOrNull(0)) {
                score -= 0.35
                if (artist == recentArtists.getOrNull(1)) score -= 0.65
            }
        }
        return score
    }

    // the current song and the last two songs before it that were not skipped, newest first
    private fun moodSongs(now: SmartNow): List<Pair<String, Double>> {
        val songs = (listOfNotNull(now.current) + now.session.asReversed().filter { !it.skipped }.map { it.trackId })
            .distinct().take(3)
        return songs.mapIndexed { i, id -> id to MOOD_WEIGHTS[i] }
    }

    private fun moodFit(id: String, mood: List<Pair<String, Double>>): Double {
        if (mood.isEmpty()) return 0.5
        return mood.sumOf { (song, weight) -> weight * similarity(song, id) } / mood.sumOf { it.second }
    }

    private fun share(list: List<Event>, moment: Moment): Double {
        val total = list.sumOf { it.weight }
        if (total <= 0) return 0.0
        return list.sumOf { it.weight * momentSimilarity(it.moment, moment) } / total
    }

    // each play in the last ~36 hours makes a song "tired" for a while; a skip counts half
    private fun tiredness(list: List<Event>, now: Long): Double {
        var tired = 0.0
        for (e in list) {
            val hours = (now - e.at) / HOUR_MS.toDouble()
            if (hours < 0 || hours > 36) continue
            tired += w.tired * (if (e.listenedMs >= 30_000) 1.0 else 0.5) * exp(-hours / 6)
        }
        return tired
    }

    // a loved song not heard for 21+ days comes back, but only when it fits the mood and the moment
    private fun rediscover(id: String, list: List<Event>, now: Long, moodFit: Double, momentFit: Double): Double {
        if (list.isEmpty() || taste(id) < 0.35) return 0.0
        val days = (now - list.maxOf { it.at }) / DAY_MS
        if (days < 21) return 0.0
        if (list.sortedByDescending { it.at }.take(3).map { it.outcome }.average() <= 0) return 0.0
        if (moodFit < 0.45 || momentFit < 0) return 0.0
        return 0.25 + 0.35 * min(1.0, (days - 21) / 40)
    }

    // in one session a song comes back only after 75% of the list has played
    private fun sessionExcluded(pool: List<String>, now: SmartNow): Set<String> {
        if (pool.size <= 3) return emptySet()
        val poolSet = pool.toHashSet()
        val played = now.session.map { it.trackId }.filter { it in poolSet }.toHashSet()
        now.current?.let { if (it in poolSet) played.add(it) }
        return if (played.size >= pool.size * 0.75) emptySet() else played
    }

    // picks one song: usually a weighted random choice among the best, sometimes a wildcard
    fun pick(pool: List<String>, now: SmartNow, history: List<String> = emptyList(), random: Random = Random.Default): String? {
        val scored = scores(pool, now, history)
        if (scored.isEmpty()) return pool.firstOrNull { it != now.current }
        if (random.nextDouble() < WILDCARD_CHANCE) wildcard(scored, now, random)?.let { return it }
        val top = scored.entries.sortedByDescending { it.value }.take(30)
        val best = top.first().value
        val weights = top.map { exp((it.value - best) / TEMPERATURE) }
        var roll = random.nextDouble() * weights.sum()
        for ((i, entry) in top.withIndex()) {
            roll -= weights[i]
            if (roll <= 0) return entry.key
        }
        return top.last().key
    }

    // a song with little history, or not heard for 14+ days, that still fits the mood and is not tired
    private fun wildcard(scored: Map<String, Double>, now: SmartNow, random: Random): String? {
        val mood = moodSongs(now)
        val choices = scored.keys.filter { id ->
            val list = events[id].orEmpty()
            val unknown = (confidence[id] ?: 0.0) < 2.0 || list.isEmpty() || (now.now - list.maxOf { it.at }) / DAY_MS >= 14
            unknown && taste(id) > -0.4 && tiredness(list, now.now) < 0.3 && moodFit(id, mood) >= 0.4
        }
        return choices.takeIf { it.isNotEmpty() }?.random(random)
    }

    // the order of the songs after the current one: the first ones picked one by one (each pick
    // becomes part of the mood for the next), the rest by score
    fun order(pool: List<String>, now: SmartNow, history: List<String> = emptyList(), random: Random = Random.Default): List<String> {
        val remaining = pool.filter { it != now.current }.distinct().toMutableList()
        val result = ArrayList<String>(remaining.size)
        var session = now.session
        var current = now.current
        var recent = history
        repeat(min(CHAIN, remaining.size)) {
            val step = SmartNow(now.now, current, session)
            val next = pick(remaining + listOfNotNull(current), step, recent, random)?.takeIf { it in remaining } ?: remaining.first()
            remaining.remove(next)
            result.add(next)
            current?.let { session = session + SessionPlay(it, now.now, skipped = false) }
            recent = listOfNotNull(current) + recent
            current = next
        }
        if (remaining.isNotEmpty()) {
            val last = SmartNow(now.now, current, session)
            val scored = scores(remaining + listOfNotNull(current), last, recent)
            result.addAll(remaining.sortedByDescending { scored[it] ?: Double.NEGATIVE_INFINITY })
        }
        return result
    }

    companion object {
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 86_400_000.0
        const val NEW_SONG_TASTE = 0.2
        const val WILDCARD_CHANCE = 1.0 / 6
        const val TEMPERATURE = 0.35
        const val CHAIN = 25
        private val MOOD_WEIGHTS = doubleArrayOf(1.0, 0.6, 0.35)

        // -1..1: how a play went; null when it tells nothing (an unfinished play shorter than 30 s)
        fun outcome(listenedMs: Long, durationMs: Long, reason: EndReason?, picked: Boolean): Double? {
            if (reason == null && listenedMs < 30_000) return null
            val fraction = if (durationMs > 0) listenedMs.toDouble() / durationMs else 0.0
            val value = when {
                reason == EndReason.COMPLETED || fraction >= 0.9 -> 1.0
                fraction >= 0.5 -> 0.6
                listenedMs >= 30_000 -> -0.3
                reason == EndReason.SKIPPED && listenedMs < 3_000 -> -1.0
                listenedMs < 8_000 -> -0.4
                else -> -1.0
            }
            return if (picked && value > 0) value * 1.5 else value
        }

        // tempo difference where double or half speed counts as the same feel (85 is close to 170)
        fun tempoGap(a: Float, b: Float): Double =
            minOf(abs(a - b), abs(2 * a - b), abs(a - 2 * b)).toDouble()

        // one name for genre names that mean the same ("Hip-Hop/Rap", "Rap/Hip Hop", "Rap")
        fun genreKey(genre: String): String {
            val name = genre.lowercase().replace(Regex("[^a-z&]"), "")
            return when {
                "rap" in name || "hiphop" in name -> "hiphop"
                "latin" in name -> "latin"
                name == "classic" || name == "classical" -> "classical"
                name == "rb" || name == "r&b" || name == "rnb" || name == "r&bsoul" || name == "soul" -> "r&b"
                name == "electronic" || name == "electro" -> "electronic"
                else -> name
            }
        }

        // 0..1: how alike two moments are (hour, weekday or weekend, weather, temperature, daylight)
        fun momentSimilarity(a: Moment, b: Moment): Double {
            val diff = abs(a.hour - b.hour).let { min(it, 24 - it) }
            var sim = when (diff) {
                0 -> 1.0
                1 -> 0.6
                2 -> 0.25
                else -> 0.05
            }
            if (a.weekend != b.weekend) sim *= 0.4
            if (a.weather != null && b.weather != null) {
                if (a.weather != b.weather) sim *= 0.3
            } else if (a.weather != b.weather) sim *= 0.6
            if (a.tempC != null && b.tempC != null) {
                val delta = (a.tempC - b.tempC) / 8.0
                sim *= max(0.2, exp(-delta * delta))
            }
            if (a.isDay != null && b.isDay != null && a.isDay != b.isDay) sim *= 0.5
            return sim
        }
    }
}

// how much each part of the score counts (tuned on the user's own history)
data class SmartWeights(
    val taste: Double = 1.0,
    val moment: Double = 0.2,
    val flow: Double = 0.2,
    val mood: Double = 0.8,
    val moodFloor: Double = 0.0,
    val coShare: Double = 0.0,
    val skip: Double = 0.7,
    val tired: Double = 1.6,
    val rediscover: Double = 1.0,
    val halfLifeDays: Double = 45.0,
    val tastePrior: Double = 2.0,
)
