package com.lumen.player.playback.smart

import android.util.Log
import com.lumen.player.core.ApplicationScope
import com.lumen.player.core.db.EndReason
import com.lumen.player.core.db.PlayEventDao
import com.lumen.player.core.db.TrackDao
import com.lumen.player.core.db.WeatherDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

// a play that just ended, as the listening tracker saw it
data class ClosedPlay(val trackId: String, val endedAt: Long, val listenedMs: Long, val durationMs: Long, val reason: EndReason)

// keeps Smart play's model and the current session; only reads the database. Main thread only
@Singleton
class SmartQueue @Inject constructor(
    private val events: PlayEventDao,
    private val trackDao: TrackDao,
    private val weatherDao: WeatherDao,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private var model: SmartModel? = null
    private var building: Job? = null
    private val session = ArrayList<SessionPlay>()

    suspend fun model(): SmartModel = model ?: rebuild()

    // reads the history again (after each song, so the model is always up to date)
    suspend fun rebuild(): SmartModel {
        val now = System.currentTimeMillis()
        val built = withContext(Dispatchers.IO) {
            val all = events.all()
            val plays = all.map { PastPlay(it.trackId, it.startedAt, it.listenedMs, it.trackDurationMs, it.endReason, it.userPicked, it.sessionId) }
            val features = trackDao.smartFeatures().associate { it.id to SongFeatures(it.genre, it.bpm, it.gainDb, it.artistId, it.energy) }
            val weather = weatherDao.all().associate { it.hour to HourWeather(it.kind, it.tempC, it.isDay) }
            val model = SmartModel(plays, features, weather, ZoneId.systemDefault(), now)
            model to restoredSession(all.map { Triple(it.trackId, it.endedAt, it.endReason == EndReason.SKIPPED) }, now)
        }
        model = built.first
        if (session.isEmpty()) session.addAll(built.second)
        Log.d("Lumen", "smart: model ready in ${System.currentTimeMillis() - now} ms, session ${session.size}")
        return built.first
    }

    // after the app restarts, a session that is still going on (last song ended < 15 min ago) comes back
    private fun restoredSession(plays: List<Triple<String, Long, Boolean>>, now: Long): List<SessionPlay> {
        val sorted = plays.sortedByDescending { it.second }
        val result = ArrayList<SessionPlay>()
        var after = now
        for ((id, endedAt, skipped) in sorted) {
            if (after - endedAt > SESSION_GAP_MS) break
            result.add(SessionPlay(id, endedAt, skipped))
            after = endedAt
        }
        return result.asReversed()
    }

    private fun now(current: String?): SmartNow {
        val time = System.currentTimeMillis()
        if (session.isNotEmpty() && time - session.last().at > SESSION_GAP_MS) session.clear()
        return SmartNow(time, current, session.toList())
    }

    fun recordClosed(play: ClosedPlay) {
        if (play.listenedMs < 1_000) return
        val skipped = play.reason == EndReason.SKIPPED
        // a skip already noted when Next was pressed is replaced by the real result
        val last = session.lastOrNull()
        if (last != null && last.trackId == play.trackId && play.endedAt - last.at < 5_000) session.removeAt(session.lastIndex)
        if (session.isNotEmpty() && play.endedAt - session.last().at > SESSION_GAP_MS) session.clear()
        session.add(SessionPlay(play.trackId, play.endedAt, skipped))
        if (building?.isActive != true) building = scope.launch(Dispatchers.Main) { rebuild() }
    }

    // Next was pressed: the song counts as skipped (if under 30 s) before the next song is chosen
    fun recordSkipNow(trackId: String, listenedMs: Long, durationMs: Long) {
        val skipped = listenedMs < 30_000 && (durationMs == 0L || listenedMs < durationMs / 2)
        session.add(SessionPlay(trackId, System.currentTimeMillis(), skipped))
    }

    suspend fun first(pool: List<String>): String? = model().pick(pool, now(null))

    // the songs after the current one, in Smart order; null while the model is not ready yet
    fun order(pool: List<String>, current: String?, history: List<String>): List<String>? {
        val ready = model ?: return null
        val started = System.currentTimeMillis()
        val order = ready.order(pool, now(current), history)
        Log.d("Lumen", "smart: ordered ${order.size} in ${System.currentTimeMillis() - started} ms, next ${order.take(3)}")
        return order
    }

    companion object {
        const val SESSION_GAP_MS = 15 * 60_000L
    }
}
