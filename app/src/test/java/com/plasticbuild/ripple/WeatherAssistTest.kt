package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneOffset
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class WeatherAssistTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    private fun user(text: String) = LumoMessage("user", text)
    private fun sample(now: Instant = Instant.now()): String {
        val local = LocalDateTime.ofInstant(now, ZoneOffset.UTC).withNano(0)
        val day = local.toLocalDate()
        return JSONObject().put("utc_offset_seconds", 0)
            .put("current", JSONObject().put("time", local.toString()).put("temperature_2m", 20.0)
                .put("apparent_temperature", 19.0).put("wind_speed_10m", 12).put("weather_code", 2))
            .put("current_units", JSONObject().put("temperature_2m", "°C").put("wind_speed_10m", "km/h"))
            .put("daily_units", JSONObject().put("temperature_2m_max", "°C").put("temperature_2m_min", "°C").put("precipitation_probability_max", "%"))
            .put("daily", JSONObject().put("time", org.json.JSONArray(List(3) { day.plusDays(it.toLong()).toString() }))
                .put("temperature_2m_max", org.json.JSONArray(listOf(24, 25, 26)))
                .put("temperature_2m_min", org.json.JSONArray(listOf(10, 11, 12)))
                .put("precipitation_probability_max", org.json.JSONArray(listOf(30, 40, 50)))).toString()
    }
    @Test fun naturalLocalWeatherNeedsOneLocationButAnotherCityAndDefinitionsDoNot() {
        listOf("What is the weather like today?", "What's my local weather?", "Check Google for my local weather",
            "Will it rain? What's the weather tomorrow?", "Bugün hava durumu nasıl?").forEach {
            assertNotNull(it, WeatherAssist.localQuery(listOf(user(it))))
        }
        listOf("Weather in Boston", "What's the weather for Paris tomorrow?", "Explain weather forecasting",
            "What is weather?", "Do not check my weather", "Example: today's weather", "If I ask for weather").forEach {
            assertNull(it, WeatherAssist.localQuery(listOf(user(it))))
        }
        assertNull(WeatherAssist.localQuery(listOf(user("Today's weather?").copy(displayText = null))))
        assertNull(WeatherAssist.localQuery(listOf(user("Today's weather?").copy(attachments = listOf(LumoAttachment("Photo", text = "Private text"))))))
        assertNull(WeatherAssist.localQuery(listOf(LumoMessage("assistant", "Today's weather?"))))
        assertEquals("What is the weather like today?", WeatherAssist.localQuery(listOf(user("What is the weather like today?"), user("Use Google"))))
    }
    @Test fun assistantWeatherSearchStaysInChatForLocationInsteadOfOpeningALocationlessWebPage() {
        assertNull(AssistantSearchRequest.forHandoff("Search Google for my local weather", emptyList()))
        assertNull(AssistantSearchRequest.forHandoff("Look up today's weather", emptyList()))
        for (query in listOf("astronomy", "weather in Boston")) {
            val text = "Search Google for $query"
            assertNull(AssistantSearchRequest.forHandoff(text, emptyList()))
            assertEquals(query, OnlineLookupIntent.task(listOf(user(text))))
            assertEquals(OnlineSource.GOOGLE, OnlineLookupIntent.preferredSource(listOf(user(text))))
            assertNull(WeatherAssist.localQuery(listOf(user(text))))
        }
    }
    @Test fun practicalUmbrellaJacketAndRainQuestionsUseFreshLocalWeather() {
        listOf("Do I need an umbrella today?", "Will I need a jacket outside today?",
            "Is it going to rain here?", "Should I carry my umbrella tomorrow?",
            "Will it snow tonight?", "Will it be cold outside today?").forEach { question ->
            assertTrue(question, WeatherAssist.isWeatherQuestion(question))
            assertEquals(question, WeatherAssist.localQuery(listOf(user(question))))
        }
        assertEquals("Do I need an umbrella today?", WeatherAssist.localQuery(listOf(
            user("Do I need an umbrella today?"), user("Check Google instead"))))
        assertNull(AssistantSearchRequest.forHandoff("Search Google for Do I need an umbrella today?", emptyList()))
    }
    @Test fun practicalWeatherDoesNotUseMyGpsForCityAdviceDefinitionsOrReferences() {
        listOf("Do I need an umbrella in Boston today?", "Will I need a jacket in Paris tomorrow?").forEach { question ->
            assertTrue(question, WeatherAssist.isWeatherQuestion(question))
            assertNull(question, WeatherAssist.localQuery(listOf(user(question))))
        }
        listOf("Do I need an umbrella?", "Which jacket should I buy today?",
            "What is an umbrella?", "Explain why people carry umbrellas",
            "\"Do I need an umbrella today?\"", "'Is it going to rain here?'",
            "What does 'Do I need an umbrella today?' mean?",
            "Translate Do I need an umbrella today into Turkish",
            "Do I need an umbrella today in this photo?",
            "What does this screenshot say about the weather today?",
            "If I go outside today, will I need a jacket?",
            "Never check whether it will rain here", "Example: is it going to rain here?").forEach { question ->
            assertFalse(question, WeatherAssist.isWeatherQuestion(question))
            assertNull(question, WeatherAssist.localQuery(listOf(user(question))))
        }
        assertNull(WeatherAssist.localQuery(listOf(user("Do I need an umbrella today?").copy(
            attachments = listOf(LumoAttachment("Synthetic image reference", text = "Private reference"))))))
    }
    @Test fun namedGoogleUsesOnlyRoundedAreaAndDoesNotSubstituteAWeatherService() = runBlocking {
        assertTrue(EngineSupport.setEnabled(app, "Google", true))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        var fixes = 0
        val context = WeatherAssist.prepare(app, "my local weather", OnlineSource.GOOGLE, { text ->
            assertTrue(text.contains("Google")); true
        }, locate = { fixes++; 42.361234 to -71.061234 }, fetch = { fail("Unrequested forecast service"); "" })
        assertEquals(1, fixes)
        assertEquals("my local weather near 42.36,-71.06", context.query)
        assertFalse(context.reference.contains("1234")); assertNull(context.tool)
    }
    @Test fun unnamedWeatherObtainsFreshForecastAndNeverIncludesExactGpsInPrompt() = runBlocking {
        var fixes = 0; var requests = 0
        val context = WeatherAssist.prepare(app, "Today's weather?", null, { assertTrue(it.contains("Open-Meteo")); true },
            locate = { fixes++; 42.361234 to -71.061234 }, fetch = { url ->
                requests++; assertTrue(url.startsWith("https://api.open-meteo.com/v1/forecast?"));
                assertTrue(url.contains("latitude=42.36")); assertFalse(url.contains("1234")); sample()
            })
        assertEquals(1, fixes); assertEquals(1, requests); assertEquals("Weather", context.tool)
        assertTrue(context.reference.contains("20")); assertTrue(context.reference.contains("Open-Meteo"))
        assertFalse(context.reference.contains("42.36")); assertFalse(context.reference.contains("-71.06"))
    }
    @Test fun denialLocalOnlyAndDisabledSourceNeverLocateOrSendAnything() = runBlocking {
        suspend fun attempt(source: OnlineSource? = null) = runCatching {
            WeatherAssist.prepare(app, "weather today", source, { false }, locate = { fail("Unexpected GPS"); null }, fetch = { fail("Unexpected network"); "" })
        }.exceptionOrNull()
        assertTrue(attempt()?.message.orEmpty().contains("not approved"))
        ChatRoutingSettings.setLocalOnly(app, true)
        assertTrue(attempt()?.message.orEmpty().contains("Local only"))
        ChatRoutingSettings.setLocalOnly(app, false); OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, false)
        assertTrue(attempt(OnlineSource.GOOGLE)?.message.orEmpty().contains("disabled"))
    }
    @Test fun cancelledOrRevokedLookupCannotPublishLateForecast() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val wait = CompletableDeferred<Unit>()
        val job = async { WeatherAssist.prepare(app, "weather today", null, { true }, locate = { 42.36 to -71.06 }, fetch = { entered.complete(Unit); wait.await(); sample() }) }
        entered.await(); job.cancelAndJoin(); assertTrue(job.isCancelled)
        val error = runCatching { WeatherAssist.prepare(app, "weather today", null, { true }, locate = { 42.36 to -71.06 }, fetch = {
            ChatRoutingSettings.setLocalOnly(app, true); sample()
        }) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("Local only"))
    }
    @Test fun malformedStaleMissingUnitsAndContradictoryDatesAreNotWeatherEvidence() {
        val now = Instant.parse("2026-10-05T12:00:00Z")
        val good = sample(now)
        assertTrue(WeatherAssist.forecastReference(good, now).contains("Partly cloudy"))
        val variants = listOf("{}", sample(now.minusSeconds(8000)),
            JSONObject(good).also { it.getJSONObject("current").put("temperature_2m", JSONObject.NULL) }.toString(),
            JSONObject(good).also { it.getJSONObject("current_units").put("temperature_2m", "°F") }.toString(),
            JSONObject(good).also { it.getJSONObject("daily").getJSONArray("time").put(0, "2026-10-01") }.toString(),
            JSONObject(good).also { it.getJSONObject("daily").getJSONArray("temperature_2m_min").put(0, 50) }.toString())
        variants.forEach { assertTrue(runCatching { WeatherAssist.forecastReference(it, now) }.exceptionOrNull() is java.io.IOException) }
    }
}
