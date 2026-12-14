package com.lumen.player.download.sources

import com.lumen.player.core.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

data class LastFmTrack(val title: String, val artist: String, val match: Double)
data class LastFmArtist(val name: String, val match: Double)

// error 10 = invalid key, 26 = suspended key
class LastFmError(val code: Int, message: String) : Exception(message) {
    val badKey get() = code == 10 || code == 26
}

object LastFmParse {
    private fun JsonElement.list(): List<JsonObject> = when (this) {
        is JsonArray -> jsonArray.map { it.jsonObject }
        is JsonObject -> listOf(this)
        else -> emptyList()
    }

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.contentOrNull

    // "match" comes as a number or as text
    private fun JsonObject.match() = this["match"]?.jsonPrimitive?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() } ?: 0.0

    fun root(text: String): JsonObject {
        val root = Json.parseToJsonElement(text).jsonObject
        root["error"]?.jsonPrimitive?.intOrNull?.let { throw LastFmError(it, root.str("message") ?: "Last.fm error $it") }
        return root
    }

    fun similarTracks(text: String): List<LastFmTrack> =
        root(text)["similartracks"]?.jsonObject?.get("track")?.list().orEmpty().mapNotNull { t ->
            val artist = t["artist"]?.jsonObject?.str("name") ?: return@mapNotNull null
            LastFmTrack(t.str("name") ?: return@mapNotNull null, artist, t.match())
        }

    fun similarArtists(text: String): List<LastFmArtist> =
        root(text)["similarartists"]?.jsonObject?.get("artist")?.list().orEmpty().mapNotNull { a ->
            LastFmArtist(a.str("name") ?: return@mapNotNull null, a.match())
        }
}

// Last.fm's "listeners of this also like" data; only used when the user enters their own free API key
@Singleton
class LastFmApi @Inject constructor(private val http: Http) {

    private fun enc(text: String) = URLEncoder.encode(text, "UTF-8")

    // errors come back with an HTTP error code and a JSON body, so the body is read either way
    private suspend fun call(key: String, query: String): String = withContext(Dispatchers.IO) {
        val url = "https://ws.audioscrobbler.com/2.0/?$query&api_key=${enc(key)}&format=json"
        http.client.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }
    }

    suspend fun similarTracks(key: String, artist: String, title: String, limit: Int): List<LastFmTrack> =
        LastFmParse.similarTracks(call(key, "method=track.getsimilar&artist=${enc(artist)}&track=${enc(title)}&autocorrect=1&limit=$limit"))

    suspend fun similarArtists(key: String, artist: String, limit: Int): List<LastFmArtist> =
        LastFmParse.similarArtists(call(key, "method=artist.getsimilar&artist=${enc(artist)}&autocorrect=1&limit=$limit"))

    // true when Last.fm accepts the key; other failures (no internet) are thrown
    suspend fun keyWorks(key: String): Boolean = try {
        similarArtists(key, "Daft Punk", 1)
        true
    } catch (e: LastFmError) {
        if (e.badKey) false else throw e
    }
}
