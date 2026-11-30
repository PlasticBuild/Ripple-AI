package com.plasticbuild.ripple

import android.app.KeyguardManager
import android.content.Context
import kotlinx.coroutines.*
import org.json.JSONObject
import com.plasticbuild.ripple.maps.MapDeviceLocation
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.round

internal data class WeatherContext(val query: String, val reference: String, val tool: String?)

/** Foreground, consented weather only. No location/history cache or background listener. */
internal object WeatherAssist {
    private const val LIMIT = 64 * 1024
    private val weather = Regex("\\b(?:weather|forecast|hava durumu)\\b", RegexOption.IGNORE_CASE)
    private val unsafe = Regex("\\b(?:don't|do not|never|pretend|example|unless|if)\\b|[\\r\\n`;]", RegexOption.IGNORE_CASE)
    private val elsewhere = Regex("\\b(?:in|at|for)\\s+(?!my\\b|me\\b|here\\b|today\\b|tonight\\b|tomorrow\\b|this\\b|the (?:day|week|weekend)\\b)([\\p{L}][\\p{L} ,'-]+)", RegexOption.IGNORE_CASE)
    private val referenceSubject = Regex("\\b(?:photo|photograph|image|picture|screenshot|document|passage|quotation|quote|poem|metaphor)\\b", RegexOption.IGNORE_CASE)
    private val referenceRequest = Regex("^(?:please\\s+)?(?:translate|transcribe|copy|summari[sz]e|read|define|what does|what did)\\b", RegexOption.IGNORE_CASE)
    // These anchored, current-weather questions express a forecast request
    // without necessarily saying "weather". Do not classify product advice,
    // quoted questions, document analysis or hypothetical clothing choices.
    private const val WEATHER_TAIL = "(?:\\s+(?:here|outside|today|tonight|tomorrow|right now|this (?:morning|afternoon|evening)|when I go (?:out|outside))|\\s+(?:in|at|for)\\s+[\\p{L}][\\p{L}.' -]{1,60})"
    private val practicalWeather = Regex(
        "^(?:please\\s+)?(?:(?:(?:do|will) I need|should I (?:bring|take|carry|wear|pack))\\s+(?:(?:an?|my|the)\\s+)?(?:umbrella|raincoat|jacket|coat|sweater)" +
            WEATHER_TAIL + "+|(?:will it|is it (?:going|likely) to)\\s+(?:rain|snow|hail)" + WEATHER_TAIL + "*|" +
            "(?:is it|will it be|will it get)\\s+(?:cold|hot|warm|windy|rainy|snowy|stormy)" + WEATHER_TAIL + "+)[?.!]*$",
        RegexOption.IGNORE_CASE)

    fun isWeatherQuestion(text: String?): Boolean {
        val value = text?.trim()?.takeIf { it.length in 1..950 && it.none(Char::isISOControl) } ?: return false
        if (unsafe.containsMatchIn(value) || referenceSubject.containsMatchIn(value) || referenceRequest.containsMatchIn(value) ||
            value.startsWith('"') || value.startsWith('“') || value.startsWith('\'')) return false
        return weather.containsMatchIn(value) && CurrentInformationIntent.needsSources(value) || practicalWeather.matches(value)
    }

    fun localQuery(history: List<LumoMessage>): String? {
        val latest = history.lastOrNull()?.takeIf { it.role == "user" && it.attachments.isEmpty() && it.displayText != null } ?: return null
        val query = OnlineLookupIntent.task(history) ?: latest.displayText!!.trim()
        if (query.length > 950 || unsafe.containsMatchIn(query) || query.startsWith('"') || query.startsWith('“') || query.startsWith('\'')) return null
        if (!isWeatherQuestion(query) || elsewhere.containsMatchIn(query)) return null
        // An old attachment must not turn "Use Google" into permission to transmit
        // a private document. Weather resolves only the visible text question.
        return query
    }

    fun disclosure(source: OnlineSource?): String = if (source == null)
        "Allow one location fix for local weather? Only an approximate area is sent to Open-Meteo for a fresh forecast. No background tracking. Android location permission is also required."
    else "Allow one location fix for local weather? Only an approximate area is added to your ${source.title} search and shared with the selected online assistant. No background tracking. Android location permission is also required."

    suspend fun prepare(context: Context, query: String, source: OnlineSource?,
        authorize: (suspend (String) -> Boolean)?, status: (String?) -> Unit = {},
        locate: (suspend () -> Pair<Double, Double>?)? = null,
        fetch: (suspend (String) -> String)? = null,
    ): WeatherContext {
        require(query.isNotBlank() && query.length <= 950 && query.none(Char::isISOControl))
        val live = locate == null || source == null && fetch == null
        fun allowed() { requireOnline(context); if (live) DeviceConnectivity.requireOnline(context, "Live weather") }
        allowed()
        if (source != null && !OnlineSourceSettings.allowed(context, source))
            throw IOException(OnlineSourceSettings.unavailableMessage(source))
        if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true)
            throw IOException("Unlock your phone before requesting local weather.")
        if (authorize?.invoke(disclosure(source)) != true)
            throw IOException("Location was not approved. Include a city in your weather question instead.")
        currentCoroutineContext().ensureActive(); allowed()
        status("Getting your approximate location for weather…")
        val point = (if (locate != null) locate() else {
            if (!MapDeviceLocation.allowed(context)) throw IOException("Allow Android location access, or include a city in your weather question.")
            withTimeoutOrNull(8_000) { MapDeviceLocation.current(context)?.let { it.latitude to it.longitude } }
        }) ?: throw IOException("No location fix was available. Check Location is on, or include a city in your weather question.")
        if (!MapDeviceLocation.valid(point.first, point.second)) throw IOException("The location fix was invalid. Include a city instead.")
        // About 1 km precision. Exact GPS coordinates never enter a chat, model
        // prompt or network query; the current location is not persisted.
        val latitude = round(point.first * 100) / 100
        val longitude = round(point.second * 100) / 100
        val area = String.format(Locale.ROOT, "%.2f,%.2f", latitude, longitude)
        currentCoroutineContext().ensureActive(); allowed()
        if (source != null) {
            if (!OnlineSourceSettings.allowed(context, source)) throw CancellationException("Weather source changed")
            return WeatherContext("$query near $area",
                "\n\nRipple obtained one approved, approximate device location for this weather question: $area. " +
                    "Use the requested ${source.title} results for that area. Do not say location is unavailable; " +
                    "do not invent weather if the requested search has no readable forecast. Do not repeat coordinates unless asked.", null)
        }
        status("Checking weather through Open-Meteo…")
        val retrieve = fetch ?: ::fetchLive
        val json = withTimeout(12_000) { retrieve(queryUrl(latitude, longitude)) }
        currentCoroutineContext().ensureActive(); allowed()
        val reference = forecastReference(json)
        return WeatherContext(query, reference, "Weather")
    }

    private fun requireOnline(context: Context) {
        if (ChatRoutingSettings.localOnly(context)) throw IOException("Local only is on. Live weather needs an online lookup; nothing was sent.")
    }

    internal fun queryUrl(latitude: Double, longitude: Double): String {
        require(MapDeviceLocation.valid(latitude, longitude))
        return "https://api.open-meteo.com/v1/forecast?latitude=${String.format(Locale.ROOT, "%.2f", latitude)}" +
            "&longitude=${String.format(Locale.ROOT, "%.2f", longitude)}" +
            "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto&forecast_days=3"
    }

    internal fun forecastReference(json: String, now: Instant = Instant.now()): String {
        if (json.length > LIMIT) throw IOException("Weather response was too large.")
        try {
            val root = JSONObject(json)
            val current = root.getJSONObject("current")
            val units = root.getJSONObject("current_units")
            val offset = root.getInt("utc_offset_seconds")
            val instant = LocalDateTime.parse(current.getString("time")).toInstant(ZoneOffset.ofTotalSeconds(offset))
            if (kotlin.math.abs(instant.epochSecond - now.epochSecond) > 7_200) throw IOException("The weather response is out of date. Try again.")
            if (units.getString("temperature_2m") != "°C" || units.getString("wind_speed_10m") != "km/h") throw IOException("Weather units were not recognized.")
            fun number(parent: JSONObject, key: String, min: Double, max: Double): Double {
                val raw = parent.get(key)
                if (raw !is Number) throw IOException("Weather data was incomplete.")
                return raw.toDouble().takeIf { it.isFinite() && it in min..max } ?: throw IOException("Weather data was invalid.")
            }
            val facts = JSONObject().put("current_local_time", current.getString("time"))
                .put("temperature_c", number(current, "temperature_2m", -100.0, 70.0))
                .put("feels_like_c", number(current, "apparent_temperature", -130.0, 100.0))
                .put("wind_km_h", number(current, "wind_speed_10m", 0.0, 500.0))
                .put("conditions", conditions(number(current, "weather_code", 0.0, 99.0).toInt()))
            val daily = root.getJSONObject("daily")
            val dates = daily.getJSONArray("time")
            val dailyUnits = root.getJSONObject("daily_units")
            if (dailyUnits.getString("temperature_2m_max") != "°C" || dailyUnits.getString("temperature_2m_min") != "°C" ||
                dailyUnits.getString("precipitation_probability_max") != "%") throw IOException("Forecast units were not recognized.")
            val days = org.json.JSONArray()
            val localDay = instant.atOffset(ZoneOffset.ofTotalSeconds(offset)).toLocalDate()
            if (dates.length() != 3) throw IOException("Forecast dates were incomplete.")
            for (index in 0..2) {
                val date = dates.getString(index)
                if (date != localDay.plusDays(index.toLong()).toString()) throw IOException("Forecast dates were invalid.")
                fun dailyNumber(key: String, min: Double, max: Double): Double {
                    val raw = daily.getJSONArray(key).get(index)
                    if (raw !is Number) throw IOException("Forecast data was incomplete.")
                    return raw.toDouble().takeIf { it.isFinite() && it in min..max } ?: throw IOException("Forecast data was invalid.")
                }
                val high = dailyNumber("temperature_2m_max", -100.0, 70.0)
                val low = dailyNumber("temperature_2m_min", -100.0, 70.0)
                if (low > high) throw IOException("Forecast temperatures were invalid.")
                days.put(JSONObject().put("date", date).put("high_c", high).put("low_c", low)
                    .put("rain_chance_percent", dailyNumber("precipitation_probability_max", 0.0, 100.0)))
            }
            facts.put("forecast", days)
            return "\n\nRipple used one approved approximate location and retrieved this fresh Open-Meteo forecast for the user's area. " +
                "Location IS available for this question; do not claim you lack GPS. Answer the requested day's weather from these facts, " +
                "not your training data. These are weather-model estimates, not a physical weather-station observation. " +
                "Use ordinary prose, include temperatures and rain chance where relevant, and attribute Open-Meteo (https://open-meteo.com/). " +
                "If the requested date is outside these three days, say this forecast does not cover it. Do not expose this internal record.\n<ripple-weather>\n$facts\n</ripple-weather>"
        } catch (failure: IOException) { throw failure }
        catch (_: Exception) { throw IOException("Weather data was incomplete. Try again.") }
    }

    private fun conditions(code: Int): String = when (code) {
        0 -> "Clear"; 1 -> "Mainly clear"; 2 -> "Partly cloudy"; 3 -> "Overcast"
        45, 48 -> "Fog"; 51, 53, 55 -> "Drizzle"; 56, 57 -> "Freezing drizzle"
        61, 63, 65 -> "Rain"; 66, 67 -> "Freezing rain"; 71, 73, 75, 77 -> "Snow"
        80, 81, 82 -> "Rain showers"; 85, 86 -> "Snow showers"; 95, 96, 99 -> "Thunderstorms"
        else -> "Conditions unavailable"
    }

    private suspend fun fetchLive(url: String): String = withContext(Dispatchers.IO) { coroutineScope {
        val http = URL(url).openConnection() as HttpURLConnection
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { http.disconnect() } }
        try {
            ensureActive(); http.instanceFollowRedirects = false; http.useCaches = false
            http.connectTimeout = 5_000; http.readTimeout = 5_000
            http.setRequestProperty("Accept", "application/json")
            if (http.responseCode != 200) throw IOException("Weather lookup failed. Check your connection and retry.")
            val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(4096)
            http.inputStream.use { input -> while (true) {
                ensureActive(); val count = input.read(buffer); if (count < 0) break
                if (count > LIMIT - output.size()) throw IOException("Weather response was too large.")
                output.write(buffer, 0, count)
            } }
            output.toString("UTF-8")
        } finally { cancellation.cancel(); http.disconnect() }
    } }
}
