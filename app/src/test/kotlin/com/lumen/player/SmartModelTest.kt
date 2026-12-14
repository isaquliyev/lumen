package com.lumen.player

import com.lumen.player.core.db.EndReason
import com.lumen.player.data.WeatherKind
import com.lumen.player.playback.smart.Moment
import com.lumen.player.playback.smart.PastPlay
import com.lumen.player.playback.smart.SessionPlay
import com.lumen.player.playback.smart.SmartModel
import com.lumen.player.playback.smart.SmartNow
import com.lumen.player.playback.smart.SongFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

// invented listening histories: calm songs played together, rap songs played together
class SmartModelTest {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L
    private val utc = ZoneId.of("UTC")
    private val features = mapOf(
        "calm1" to SongFeatures("Jazz", 80f, -3f, "laufey"),
        "calm2" to SongFeatures("Jazz", 85f, -3.5f, "amy"),
        "calm3" to SongFeatures("Jazz", 90f, -4f, "norah"),
        "rap1" to SongFeatures("Hip-Hop/Rap", 95f, -9f, "eminem"),
        "rap2" to SongFeatures("Hip-Hop/Rap", 90f, -9.5f, "dave"),
        "old" to SongFeatures("Jazz", 82f, -3f, "chet"),
        "recent" to SongFeatures("Jazz", 84f, -3f, "ella"),
    )

    private fun session(id: String, start: Long, vararg songs: String) = songs.mapIndexed { i, song ->
        PastPlay(song, start + i * 200_000L, 200_000, 200_000, EndReason.COMPLETED, false, id)
    }

    private fun history(): List<PastPlay> = (1..10).flatMap { i ->
        session("c$i", now - (10 + i) * day, "calm1", "calm2", "calm3") +
            session("r$i", now - (10 + i) * day + 3_600_000, "rap1", "rap2")
    }

    private fun model(plays: List<PastPlay>) = SmartModel(plays, features, emptyMap(), utc, now)

    @Test
    fun outcomes() {
        assertEquals(1.0, SmartModel.outcome(200_000, 200_000, EndReason.COMPLETED, false)!!, 0.0)
        assertEquals(1.5, SmartModel.outcome(190_000, 200_000, EndReason.STOPPED, true)!!, 0.0)
        assertEquals(0.6, SmartModel.outcome(120_000, 200_000, EndReason.STOPPED, false)!!, 0.0)
        assertEquals(-0.3, SmartModel.outcome(40_000, 200_000, EndReason.STOPPED, false)!!, 0.0)
        assertEquals(-1.0, SmartModel.outcome(15_000, 200_000, EndReason.SKIPPED, true)!!, 0.0)
        assertEquals(-0.4, SmartModel.outcome(3_000, 200_000, EndReason.SKIPPED, false)!!, 0.0)
        assertEquals(-1.0, SmartModel.outcome(2_000, 200_000, EndReason.SKIPPED, false)!!, 0.0)
        assertEquals(-0.4, SmartModel.outcome(2_000, 200_000, EndReason.STOPPED, false)!!, 0.0)
        assertNull(SmartModel.outcome(10_000, 200_000, null, false))
    }

    @Test
    fun sameGenreNames() {
        assertEquals(SmartModel.genreKey("Hip-Hop/Rap"), SmartModel.genreKey("Rap/Hip Hop"))
        assertEquals(SmartModel.genreKey("Rap"), SmartModel.genreKey("Hip-Hop/Rap"))
        assertEquals(SmartModel.genreKey("Latin"), SmartModel.genreKey("Latin Music"))
        assertEquals(SmartModel.genreKey("Pop Latino"), SmartModel.genreKey("Latin"))
        assertEquals(SmartModel.genreKey("R&B/Soul"), SmartModel.genreKey("R&B"))
        assertEquals(SmartModel.genreKey("Classic"), SmartModel.genreKey("Classical"))
        assertNotEquals(SmartModel.genreKey("Pop"), SmartModel.genreKey("Jazz"))
        assertNotEquals(SmartModel.genreKey("Pop"), SmartModel.genreKey("French Pop"))
    }

    @Test
    fun calmIsFollowedByCalm() {
        val scores = model(history()).scores(listOf("calm1", "calm2", "rap1"), SmartNow(now, "calm1", emptyList()))
        assertTrue("$scores", scores.getValue("calm2") > scores.getValue("rap1") + 0.2)
        assertTrue(model(history()).similarity("calm1", "calm2") > model(history()).similarity("calm1", "rap1"))
    }

    @Test
    fun playedAnHourAgoIsTired() {
        val plays = history() + PastPlay("calm2", now - 3_600_000, 200_000, 200_000, EndReason.COMPLETED, false, "today")
        val scores = model(plays).scores(listOf("calm1", "calm2", "calm3"), SmartNow(now, "calm1", emptyList()))
        assertTrue("$scores", scores.getValue("calm2") < scores.getValue("calm3"))
    }

    @Test
    fun sessionSongsWaitUntilMostOfTheListPlayed() {
        val pool = listOf("calm1", "calm2", "calm3", "rap1", "rap2")
        val session = listOf(SessionPlay("calm2", now - 300_000, false))
        assertFalse("calm2" in model(history()).scores(pool, SmartNow(now, "calm1", session)).keys)
        val most = listOf("calm2", "calm3", "rap1").map { SessionPlay(it, now - 300_000, false) }
        assertTrue("calm2" in model(history()).scores(pool, SmartNow(now, "rap2", most)).keys)
    }

    @Test
    fun skippedSongsAndTheirNeighboursWait() {
        val pool = listOf("calm1", "calm2", "calm3", "rap1", "rap2")
        val before = model(history()).scores(pool, SmartNow(now, "calm1", emptyList()))
        val skipped = listOf(SessionPlay("rap1", now - 60_000, true))
        val after = model(history()).scores(pool, SmartNow(now, "calm1", skipped))
        assertTrue(after.getValue("rap2") < before.getValue("rap2"))
    }

    // an old favourite comes back only when it fits the mood
    @Test
    fun rediscoverOnlyWhenItFits() {
        val plays = history() +
            (1..5).flatMap { session("o$it", now - (40 + it) * day, "calm1", "old") } +
            (1..5).flatMap { session("n$it", now - (10 + it) * day, "calm1", "recent") }
        val model = model(plays)
        val pool = listOf("calm1", "rap1", "old", "recent")
        val calm = model.scores(pool, SmartNow(now, "calm1", emptyList()))
        assertTrue("$calm", calm.getValue("old") > calm.getValue("recent"))
        val rap = model.scores(pool, SmartNow(now, "rap1", emptyList()))
        assertTrue("$rap", rap.getValue("old") < rap.getValue("recent"))
    }

    @Test
    fun orderKeepsEverySongOnce() {
        val pool = listOf("calm1", "calm2", "calm3", "rap1", "rap2", "old", "recent")
        val order = model(history()).order(pool, SmartNow(now, "calm1", emptyList()))
        assertEquals(pool.toSet() - "calm1", order.toSet())
        assertEquals(order.size, order.distinct().size)
    }

    @Test
    fun momentSimilarity() {
        val rainyEvening = Moment(20, false, WeatherKind.RAIN, 8f, false)
        assertEquals(1.0, SmartModel.momentSimilarity(rainyEvening, rainyEvening), 0.0)
        assertTrue(SmartModel.momentSimilarity(rainyEvening, rainyEvening.copy(hour = 21)) > SmartModel.momentSimilarity(rainyEvening, rainyEvening.copy(hour = 9)))
        assertTrue(SmartModel.momentSimilarity(rainyEvening, rainyEvening.copy(weather = WeatherKind.CLEAR)) < 0.5)
        assertEquals(0.6, SmartModel.momentSimilarity(Moment(23, true), Moment(0, true)), 1e-9)
    }

    @Test
    fun weatherGroups() {
        assertEquals(WeatherKind.CLEAR, WeatherKind.of(1))
        assertEquals(WeatherKind.CLOUDY, WeatherKind.of(3))
        assertEquals(WeatherKind.CLOUDY, WeatherKind.of(45))
        assertEquals(WeatherKind.RAIN, WeatherKind.of(61))
        assertEquals(WeatherKind.RAIN, WeatherKind.of(95))
        assertEquals(WeatherKind.SNOW, WeatherKind.of(73))
    }
}
