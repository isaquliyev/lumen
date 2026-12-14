package com.lumen.player.data

import android.util.Log
import com.lumen.player.core.ApplicationScope
import com.lumen.player.core.db.PlayEventDao
import com.lumen.player.core.db.WeatherDao
import com.lumen.player.core.db.WeatherHourEntity
import com.lumen.player.core.net.Http
import com.lumen.player.core.net.LumenJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneOffset
import javax.inject.Inject
import javax.inject.Singleton

// the city the weather is for; "since" is the time from which its weather is used
// (0 for the first city, which also fills the weather of all older plays)
@Serializable
data class WeatherCity(
    val name: String,
    val region: String? = null,
    val country: String? = null,
    val latitude: Double,
    val longitude: Double,
    val since: Long = 0,
) {
    val label get() = listOfNotNull(name, country).joinToString(", ")
    val detail get() = listOfNotNull(region?.takeIf { it != name }, country).joinToString(", ")
}

// the 4 main weather states; Open-Meteo's WMO codes are grouped into them
object WeatherKind {
    const val CLEAR = "CLEAR"
    const val CLOUDY = "CLOUDY"
    const val RAIN = "RAIN"
    const val SNOW = "SNOW"

    fun of(code: Int): String = when (code) {
        0, 1 -> CLEAR
        in 51..67, in 80..82, in 95..99 -> RAIN
        in 71..77, 85, 86 -> SNOW
        else -> CLOUDY
    }

    fun label(kind: String, isDay: Boolean): String = when (kind) {
        CLEAR -> if (isDay) "Sunny" else "Clear"
        RAIN -> "Rainy"
        SNOW -> "Snowy"
        else -> "Cloudy"
    }
}

object OpenMeteoParse {
    fun cities(text: String): List<WeatherCity> {
        val results = Json.parseToJsonElement(text).jsonObject["results"] as? JsonArray ?: return emptyList()
        return results.mapNotNull { element ->
            val o = element.jsonObject
            val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val latitude = o["latitude"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
            val longitude = o["longitude"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
            WeatherCity(name, o["admin1"]?.jsonPrimitive?.contentOrNull, o["country"]?.jsonPrimitive?.contentOrNull, latitude, longitude)
        }
    }

    // hourly lists; an hour with a missing value is left out
    fun hours(text: String): List<WeatherHourEntity> {
        val hourly = Json.parseToJsonElement(text).jsonObject["hourly"]?.jsonObject ?: return emptyList()
        val times = hourly["time"]?.jsonArray ?: return emptyList()
        val codes = hourly["weather_code"]?.jsonArray ?: return emptyList()
        val temps = hourly["temperature_2m"]?.jsonArray ?: return emptyList()
        val days = hourly["is_day"]?.jsonArray ?: return emptyList()
        return times.indices.mapNotNull { i ->
            val time = times[i].jsonPrimitive.longOrNull ?: return@mapNotNull null
            val code = codes.getOrNull(i)?.takeIf { it !is JsonNull }?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
            val temp = temps.getOrNull(i)?.takeIf { it !is JsonNull }?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
            val day = days.getOrNull(i)?.takeIf { it !is JsonNull }?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
            WeatherHourEntity(time, WeatherKind.of(code.toInt()), temp.toFloat(), day > 0.5)
        }
    }
}

// Open-Meteo: free, no key. City search, the last 92 days + next 7 days, and older days (archive)
@Singleton
class OpenMeteoApi @Inject constructor(private val http: Http) {
    private fun enc(text: String) = URLEncoder.encode(text, "UTF-8")

    suspend fun searchCities(query: String): List<WeatherCity> =
        OpenMeteoParse.cities(http.text("https://geocoding-api.open-meteo.com/v1/search?name=${enc(query.trim())}&count=6&language=en&format=json").orEmpty())

    suspend fun recentHours(city: WeatherCity): List<WeatherHourEntity> = OpenMeteoParse.hours(
        http.text(
            "https://api.open-meteo.com/v1/forecast?latitude=${city.latitude}&longitude=${city.longitude}" +
                "&hourly=$FIELDS&past_days=92&forecast_days=7&timeformat=unixtime"
        ).orEmpty()
    )

    suspend fun archiveHours(city: WeatherCity, fromMs: Long, toMs: Long): List<WeatherHourEntity> = OpenMeteoParse.hours(
        http.text(
            "https://archive-api.open-meteo.com/v1/archive?latitude=${city.latitude}&longitude=${city.longitude}" +
                "&start_date=${date(fromMs)}&end_date=${date(toMs)}&hourly=$FIELDS&timeformat=unixtime"
        ).orEmpty()
    )

    private fun date(ms: Long) = Instant.ofEpochMilli(ms).atOffset(ZoneOffset.UTC).toLocalDate().toString()

    private companion object {
        const val FIELDS = "weather_code,temperature_2m,is_day"
    }
}

// keeps the weather of the user's city for Smart play. Fetched once each time the app is opened
@Singleton
class WeatherRepository @Inject constructor(
    private val api: OpenMeteoApi,
    private val dao: WeatherDao,
    private val events: PlayEventDao,
    private val settings: SettingsRepository,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private var job: Job? = null

    fun refreshInBackground() {
        if (job?.isActive == true) return
        job = scope.launch { runCatching { refresh() }.onFailure { Log.w("Lumen", "weather: fetch failed", it) } }
    }

    private suspend fun refresh() {
        val city = settings.current().weatherCity ?: return
        val started = System.currentTimeMillis()
        // a new city does not change the weather of the hours before it was chosen
        val fresh = api.recentHours(city).filter { it.hour * 1000 >= city.since }
        dao.upsertAll(fresh)
        var older = 0
        val firstPlay = events.firstStartedAt()
        val firstHour = dao.firstHour()
        if (city.since == 0L && firstPlay != null && firstHour != null && firstPlay < firstHour * 1000 - HOUR_MS) {
            val hours = api.archiveHours(city, firstPlay, firstHour * 1000).filter { it.hour < firstHour }
            dao.upsertAll(hours)
            older = hours.size
        }
        Log.i("Lumen", "weather: ${city.name} ${fresh.size} hours + $older older in ${System.currentTimeMillis() - started} ms")
    }

    suspend fun search(query: String): List<WeatherCity> = api.searchCities(query)

    // the first city also fills the past; a later one only counts from now on
    suspend fun choose(city: WeatherCity) {
        val since = if (dao.firstHour() == null) 0L else System.currentTimeMillis()
        settings.setWeatherCity(city.copy(since = since))
        job?.cancel()
        refreshInBackground()
    }

    suspend fun remove() = settings.setWeatherCity(null)

    suspend fun now(): WeatherHourEntity? = dao.at(System.currentTimeMillis() / HOUR_MS * 3600)

    private companion object {
        const val HOUR_MS = 3_600_000L
    }
}

fun encodeCity(city: WeatherCity): String = LumenJson.encodeToString(WeatherCity.serializer(), city)
fun decodeCity(text: String): WeatherCity? = runCatching { LumenJson.decodeFromString(WeatherCity.serializer(), text) }.getOrNull()
