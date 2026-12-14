package com.lumen.player

import com.lumen.player.core.db.LyricsKind
import com.lumen.player.core.db.WeatherHourEntity
import com.lumen.player.data.OpenMeteoParse
import com.lumen.player.data.WeatherKind
import com.lumen.player.core.util.AudioCandidate
import com.lumen.player.data.songKey
import com.lumen.player.data.videoSong
import com.lumen.player.download.sources.LastFmArtist
import com.lumen.player.download.sources.LastFmError
import com.lumen.player.download.sources.LastFmParse
import com.lumen.player.download.sources.LastFmTrack
import com.lumen.player.download.sources.DeezerParse
import com.lumen.player.download.sources.ItunesParse
import com.lumen.player.download.sources.LrcLibPick
import com.lumen.player.download.sources.LrcRecord
import com.lumen.player.download.sources.YtDlpParse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// invented fixtures in the shape of the real API responses
class ParsingTest {

    @Test
    fun deezerTrackWithContributors() {
        val json = """
            {"id":3135556,"title":"Song One (feat. Guest)","title_short":"Song One","duration":248,"explicit_lyrics":false,
             "isrc":"XX0000000001","bpm":0,"release_date":"2013-05-17","track_position":8,"disk_number":1,
             "artist":{"id":27,"name":"Main Act","picture_xl":"https://e/a.jpg"},
             "album":{"id":6575789,"title":"Album Name","cover_xl":"https://e/c.jpg"},
             "contributors":[{"id":27,"name":"Main Act","picture_xl":"https://e/a.jpg","role":"Main"},
                             {"id":1281,"name":"Guest","picture_xl":"https://e/g.jpg","role":"Featured"}]}
        """.trimIndent()
        val track = DeezerParse.track(json)
        assertEquals(3135556L, track.id)
        assertEquals(2, track.contributors.size)
        assertEquals("Guest", track.contributors[1].name)
        assertEquals("https://e/c.jpg", track.album?.coverXl)
        assertEquals(0f, track.bpm)
    }

    @Test
    fun deezerQuotaErrorCode() {
        assertEquals(4, DeezerParse.errorCode("""{"error":{"type":"Exception","message":"Quota limit exceeded","code":4}}"""))
        assertNull(DeezerParse.errorCode("""{"data":[]}"""))
    }

    @Test
    fun deezerAlbumGenres() {
        val album = DeezerParse.album("""{"id":1,"title":"A","genres":{"data":[{"id":1,"name":"Jazz"},{"id":2,"name":"Pop"}]},"tracks":{"data":[]}}""")
        assertEquals(listOf("Jazz", "Pop"), album.genres?.data?.map { it.name })
    }

    @Test
    fun itunesGenrePicksMatchingArtistAndLength() {
        val results = ItunesParse.results(
            """{"resultCount":2,"results":[
                {"trackName":"Song","artistName":"Someone Else","trackTimeMillis":200000,"primaryGenreName":"Pop"},
                {"trackName":"Song","artistName":"Talk Talk","trackTimeMillis":582000,"primaryGenreName":"Rock"}]}"""
        )
        assertEquals("Rock", ItunesParse.pickGenre(results, "Talk Talk", 580_000))
        assertNull(ItunesParse.pickGenre(results, "Talk Talk", 500_000))
    }

    @Test
    fun lrclibPickOrder() {
        val exactPlain = LrcRecord(plainLyrics = "plain text", duration = 200.0)
        val searchSynced = LrcRecord(syncedLyrics = "[00:01.00]x", duration = 202.0)
        val searchFar = LrcRecord(syncedLyrics = "[00:01.00]y", duration = 230.0)
        assertEquals(LyricsKind.SYNCED, LrcLibPick.choose(exactPlain, listOf(searchFar, searchSynced), 200).kind)
        assertEquals("[00:01.00]x", LrcLibPick.choose(exactPlain, listOf(searchFar, searchSynced), 200).text)
        assertEquals(LyricsKind.PLAIN, LrcLibPick.choose(exactPlain, listOf(searchFar), 200).kind)
        assertEquals(LyricsKind.INSTRUMENTAL, LrcLibPick.choose(LrcRecord(instrumental = true), emptyList(), 200).kind)
        assertEquals(LyricsKind.NONE, LrcLibPick.choose(null, emptyList(), 200).kind)
    }

    @Test
    fun ytDlpFlatSearch() {
        val json = """{"_type":"playlist","entries":[
            {"id":"abc123","title":"Song","channel":"Artist - Topic","duration":201.0},
            {"id":"def456","title":"Song live","uploader":"Fan","duration":null}]}"""
        val entries = YtDlpParse.searchEntries(json)
        assertEquals(2, entries.size)
        assertEquals(201, entries[0].durationSec)
        assertEquals("Fan", entries[1].channel)
        assertNull(entries[1].durationSec)
    }

    @Test
    fun ytDlpStreamLink() {
        val single = """{"id":"abc","url":"https://rr1.googlevideo.com/a","http_headers":{"User-Agent":"Mozilla/5.0","Accept":"*/*"}}"""
        val link = YtDlpParse.stream(single)
        assertEquals("https://rr1.googlevideo.com/a", link.url)
        assertEquals("Mozilla/5.0", link.headers["User-Agent"])
        val merged = """{"id":"abc","requested_formats":[{"url":"https://rr2.googlevideo.com/b"}]}"""
        assertEquals("https://rr2.googlevideo.com/b", YtDlpParse.stream(merged).url)
        assertEquals(emptyMap<String, String>(), YtDlpParse.stream(merged).headers)
    }

    @Test
    fun videoNamesToSongs() {
        assertEquals("Justice" to "D.A.N.C.E.", videoSong(AudioCandidate("a", "D.A.N.C.E.", "Justice - Topic", 240)))
        assertEquals("Daft Punk" to "Digital Love", videoSong(AudioCandidate("b", "Daft Punk - Digital Love (Official Video)", "Daft Punk", 300)))
        assertEquals("Tame Impala" to "The Less I Know The Better", videoSong(AudioCandidate("c", "The Less I Know The Better [Official Audio] | 2015", "Tame Impala", 216)))
        assertEquals(songKey("Daft Punk", "Get Lucky (feat. Pharrell Williams)"), songKey("daft punk", "Get Lucky"))
    }

    @Test
    fun lastFmReplies() {
        val tracks = """{"similartracks":{"track":[{"name":"D.A.N.C.E.","match":0.82,"artist":{"name":"Justice"}},{"name":"Cola","match":"0.5","artist":{"name":"CamelPhat"}}]}}"""
        assertEquals(listOf(LastFmTrack("D.A.N.C.E.", "Justice", 0.82), LastFmTrack("Cola", "CamelPhat", 0.5)), LastFmParse.similarTracks(tracks))
        val one = """{"similarartists":{"artist":{"name":"Justice","match":"1"}}}"""
        assertEquals(listOf(LastFmArtist("Justice", 1.0)), LastFmParse.similarArtists(one))
        val bad = """{"message":"Invalid API key - You must be granted a valid key by last.fm","error":10}"""
        val error = runCatching { LastFmParse.similarArtists(bad) }.exceptionOrNull() as LastFmError
        assertEquals(true, error.badKey)
    }

    @Test
    fun openMeteoReplies() {
        val cities = """{"results":[{"id":1,"name":"Budapest","latitude":47.5,"longitude":19.04,"country":"Hungary","admin1":"Budapest"},
            {"id":2,"name":"Baku","latitude":40.38,"longitude":49.89,"country":"Azerbaijan","admin1":"Baku City"}],"generationtime_ms":0.5}"""
        val found = OpenMeteoParse.cities(cities)
        assertEquals(listOf("Budapest", "Baku"), found.map { it.name })
        assertEquals("Hungary", found[0].detail)
        assertEquals("Baku City, Azerbaijan", found[1].detail)
        assertEquals(emptyList<Any>(), OpenMeteoParse.cities("""{"generationtime_ms":0.3}"""))
        val hours = """{"hourly":{"time":[1764201600,1764205200,1764208800],"weather_code":[61,2,null],
            "temperature_2m":[4.2,5.0,6.1],"is_day":[0,1,1]}}"""
        assertEquals(
            listOf(WeatherHourEntity(1764201600, WeatherKind.RAIN, 4.2f, false), WeatherHourEntity(1764205200, WeatherKind.CLOUDY, 5.0f, true)),
            OpenMeteoParse.hours(hours),
        )
    }
}
