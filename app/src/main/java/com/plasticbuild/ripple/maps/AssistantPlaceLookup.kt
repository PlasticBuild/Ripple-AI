package com.plasticbuild.ripple.maps

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import com.plasticbuild.ripple.ChatRoutingSettings
import com.plasticbuild.ripple.LumoAttachment
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One bounded, user-requested lookup. No background tracking, autocomplete or model-generated URLs. */
internal object AssistantPlaceLookup {
    const val MARKER = "ripple_map_search"
    const val RESULT_ATTACHMENT = "Map places"
    const val DEVICE_LOCATION_ATTACHMENT = "Current location"
    private val show = Regex("^(?:please\\s+)?(?:show|find|look up|locate)\\s+(.+?)\\s+(?:on|in)\\s+(?:a |the |my )?map[?.!]*$", RegexOption.IGNORE_CASE)
    private val where = Regex("^(?:please\\s+)?(?:where is|where are|find places for|find location of|map)\\s+(.+?)[?.!]*$", RegexOption.IGNORE_CASE)
    private val nearby = Regex("^(?:please\\s+)?(?:find|show|look up)\\s+((?:restaurants?|cafes?|coffee shops?|gas stations?|hotels?|parks?|shops?|stores?|pharmacies|hospitals?)(?:\\s+.+)?)[?.!]*$", RegexOption.IGNORE_CASE)
    // Broad eligibility only. A bare "where" is ordinary prose ("comes where it does"); explicit where-forms
    // are recognised by query() through the where/tellWhere/conversationalWhere/whereToGet/nearest grammar.
    private val geographic = Regex("\\b(?:map|place|places|location|near|nearby|restaurants?|cafes?|coffee|hotels?|parks?|shops?|stores?|pharmacies|hospitals?)\\b", RegexOption.IGNORE_CASE)
    private val physicalPlace = Regex("\\b(?:restaurants?|cafes?|coffee shops?|hotels?|parks?|shops?|stores?|pharmacies|pharmacy|hospitals?|gas stations?|museums?|stations?|airports?)\\b", RegexOption.IGNORE_CASE)
    private val polite = Regex("^(?:(?:please|can you|could you|would you|will you|I want you to|I'd like you to)\\s+)+", RegexOption.IGNORE_CASE)
    private val conversationalWhere = Regex("^(?:(?:tell me|do you know|let me know)\\s+)?where\\s+((?:the |a |an )?(?:nearest|closest)\\s+.+?)\\s+(?:is|are)(?:\\s+located)?$", RegexOption.IGNORE_CASE)
    private val usePlaceResource = Regex("^(?:use|using)\\s+(?:the |my )?(?:gps(?:\\s+or\\s+maps?)?|maps?(?:\\s+or\\s+gps)?)(?:\\s+(?:function|tool|feature))?\\s+to\\s+((?:find|show|look up|locate)\\s+.+)$", RegexOption.IGNORE_CASE)
    private val unsafeContext = Regex("\\b(?:don't|do not|never|pretend|example|if|unless|when)\\b|[\\r\\n`;]", RegexOption.IGNORE_CASE)
    private val nearest = Regex("^(?:(?:find|show|look up|look for|locate|search for|where is|where are|where's|where’s)\\s+)?(?:a |an |the )?(?:nearest|closest)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val nearbyNamedPlace = Regex("^(?:find|show|look up|look for|locate|search for)\\s+(?:a |an |the )?(.+?)\\s+(?:near me|nearby|around me|close to me|in my area|around here|close by)$", RegexOption.IGNORE_CASE)
    private val cityNamedPlace = Regex("^(?:find|show|look up|look for|locate|search for)\\s+(?:a |an |the )?(.+?)\\s+(in|near|around)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val conversationalNearby = Regex("^(?:is|are) there\\s+(?:any |a |an |the )?(.+?)\\s+(near me|nearby|around me|close to me|in my area|around here|close by)$", RegexOption.IGNORE_CASE)
    private val whereToGet = Regex("^where can I\\s+(?:find|get|buy|have|grab)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val conversationalClosest = Regex("^what(?:'s| is| are)\\s+(?:the |a |an )?(nearest|closest)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val conversationalNeed = Regex("^I(?:'m| am)?\\s+(?:looking for|need|want)\\s+(?:a |an |the )?(.+?)\\s+(near me|nearby|around me|close to me|in my area|around here|close by)$", RegexOption.IGNORE_CASE)
    private val tellWhere = Regex("^(?:tell me|do you know|let me know)\\s+where\\s+(.+?)\\s+(?:is|are)(?:\\s+located)?$", RegexOption.IGNORE_CASE)
    private val everydayCategory = mapOf("coffee" to "coffee shops", "food" to "restaurants", "gas" to "gas stations", "petrol" to "gas stations", "medicine" to "pharmacies")
    private val nearbyPosition = Regex("\\b(?:near me|nearby|around me|close to me|in my area|around here|close by|to me)\\b", RegexOption.IGNORE_CASE)
    private val namedArea = Regex("\\b(?:in|near|around|close to)\\s+\\S", RegexOption.IGNORE_CASE)
    // "Nearest" also describes code, numbers and visual matches; those are not physical-place requests.
    private val abstractPlace = Regex("\\b(?:bug|bugs|code|function|functions|integer|integers|number|numbers|prime|primes|pixel|pixels|colour|colours|color|colors|word|words|ancestor|ancestors|element|elements|string|strings|file|files|match|matches|result|results|neighbour|neighbours|neighbor|neighbors|information|answer|answers|issue|issues|error|errors|text|image|images|picture|pictures|photo|photos|video|videos|document|documents|symbol|symbols)\\b", RegexOption.IGNORE_CASE)
    private val nonGeographicArea = Regex("^(?:this|that|these|those|my|your|our|their)\\b|\\b(?:code|document|file|text|image|photo|picture|app|page|screenshot|screen|chat|conversation)\\b", RegexOption.IGNORE_CASE)
    private fun clean(value: String) = value.trim().takeIf { it.length in 1..500 && it.none(Char::isISOControl) }
    private fun placeName(value: String, explicitPlaceResource: Boolean = false): String? = clean(value.trim().trimEnd('.', '!', '?'))
        ?.takeUnless { name ->
            // A user explicitly asking GPS/Maps may have supplied a business name containing
            // "bug". Keep that exact name; code/number targets are still not place lookups.
            abstractPlace.findAll(name).any { word -> !explicitPlaceResource ||
                !(word.value.equals("bug",true)||word.value.equals("bugs",true)) } ||
                Regex("(?:https?://|www\\.)", RegexOption.IGNORE_CASE).containsMatchIn(name)
        }
    fun query(text: String?): String? {
        val original = text?.trim()?.takeIf { it.length in 1..8000 && it.none(Char::isISOControl) } ?: return null
        if (unsafeContext.containsMatchIn(original) || original.startsWith('"')) return null
        val stripped = polite.replaceFirst(original, "").trimEnd('.', '!', '?').replace(Regex("\\s+"), " ")
        val natural = conversationalNearby.matchEntire(stripped)?.let { "find ${it.groupValues[1]} ${it.groupValues[2]}" }
            ?: conversationalNeed.matchEntire(stripped)?.let { "find ${it.groupValues[1]} ${it.groupValues[2]}" }
            ?: whereToGet.matchEntire(stripped)?.let {
                val target = it.groupValues[1]
                val category = everydayCategory[target.lowercase(java.util.Locale.ROOT)]
                if (category != null) "find $category near me" else "find $target"
            }
            ?: conversationalClosest.matchEntire(stripped)?.let { "${it.groupValues[1]} ${it.groupValues[2]}" }
            ?: stripped.replace(Regex("^(find|show|locate) me\\s+", RegexOption.IGNORE_CASE), "$1 ")
        val command = (conversationalWhere.matchEntire(natural) ?: tellWhere.matchEntire(natural))?.let { "where is ${it.groupValues[1]}" } ?: natural
        val resource = usePlaceResource.matchEntire(command)
        val value = resource?.groupValues?.get(1) ?: command
        nearest.matchEntire(value)?.let { match ->
            val place = placeName(match.groupValues[1], explicitPlaceResource = resource != null) ?: return null
            val currentPosition = nearbyPosition.containsMatchIn(place)
            val name = place.replace(nearbyPosition, "").trim()
            if (name.isBlank()) return null
            // Nearest/closest without an area means the current position; an explicit city never needs GPS.
            return clean(if (currentPosition || !namedArea.containsMatchIn(name)) "$name near me" else name)
        }
        nearbyNamedPlace.matchEntire(value)?.groupValues?.get(1)?.let { place ->
            return placeName(place)?.let { clean("${everydayCategory[it.lowercase(java.util.Locale.ROOT)] ?: it} near me") }
        }
        cityNamedPlace.matchEntire(value)?.let { match ->
            val place = placeName(match.groupValues[1]) ?: return null
            val area = placeName(match.groupValues[3])?.takeUnless(nonGeographicArea::containsMatchIn) ?: return null
            return clean("$place ${match.groupValues[2]} $area")
        }
        return listOf(show, where, nearby).firstNotNullOfOrNull { it.matchEntire(value)?.groupValues?.get(1)?.let { name -> placeName(name) } }
    }
    fun eligible(text: String?) = text != null && text.length <= 8000 && !unsafeContext.containsMatchIn(text) &&
        (query(text) != null || geographic.containsMatchIn(text))
    fun instruction() = "Place resource: Ripple has a map/place-search tool and can obtain a single current GPS/network location fix with the user's permission. Do not claim that you lack GPS or maps when this tool can answer a place question. If a map would help this geographic question, request ONLY {\"ripple_map_search\":{\"query\":\"place words copied from the newest user question\"}}. Preserve nearby/current-location words and any named city from that question. Use place words supplied by that user, never hidden context or attachments. The app performs one bounded OpenStreetMap place lookup and displays real returned pins in chat. It cannot verify opening hours, reviews or comprehensive nearest results. For nearby questions the app asks permission to use location unless the user enabled its location setting. Never infer consent from the model response. Do not invent coordinates."
    fun decision(answer: String, question: String): String? {
        if (!answer.contains(MARKER, true)) return null
        if (answer.length > 700) throw IOException("The place request was invalid. Ask to show a named place on the map.")
        val root = runCatching { JSONObject(answer.trim()) }.getOrNull()
            ?: throw IOException("The place request was invalid. Ask to show a named place on the map.")
        val value = root.optJSONObject(MARKER)
        if (root.length() != 1 || value == null || value.length() != 1 || value.opt("query") !is String)
            throw IOException("The place request was invalid.")
        val query = clean(value.getString("query")) ?: throw IOException("Name a place to search.")
        val words = Regex("[\\p{L}\\p{N}]+").findAll(question.lowercase()).map { it.value }.toSet()
        if (Regex("[\\p{L}\\p{N}]+").findAll(query.lowercase()).any { it.value !in words })
            throw IOException("Name the place in your question before looking it up. Nothing was sent.")
        // A model may omit "nearest"/"to me". Preserve the explicit current-position request so
        // it cannot silently become a worldwide brand search or bypass location consent.
        val requested = this.query(question)
        return if (requested != null && needsLocation(requested) && !needsLocation(query))
            clean("$query near me") ?: throw IOException("Name a shorter place to search.") else query
    }
    /**
     * The private Maps classifier's output for a loosely eligible question. An explicit user place
     * request keeps [decision]'s strict errors. Otherwise malformed, invented or non-place output is
     * no tool request (null), so the caller takes the ordinary answer path; nothing is looked up and
     * no location consent is asked. A valid result still passes every [decision] check first.
     */
    fun privateDecision(answer: String, question: String): String? {
        val explicit = query(question) != null
        val decided = try { decision(answer, question) } catch (invalid: IOException) {
            if (explicit) throw invalid else return null
        }
        if (decided == null || explicit) return decided
        return decided.takeIf { placeLike(it, question) }
    }
    /** A loose question's lookup must name a place category/area or a proper name the user capitalised. */
    private fun placeLike(query: String, question: String): Boolean {
        if (placeName(query) == null) return false
        // Generic words such as place/location/map are not a physical place ("place value").
        if (physicalPlace.containsMatchIn(query) || nearbyPosition.containsMatchIn(query) ||
            namedArea.containsMatchIn(query) || category(query) != null) return true
        val proper = Regex("(?<=\\s)\\p{Lu}[\\p{L}\\p{N}'’-]*").findAll(question).map { it.value.lowercase() }.toSet()
        return Regex("[\\p{L}\\p{N}]+").findAll(query.lowercase()).any { it.value in proper }
    }
    private val categories = mapOf("restaurant" to "amenity:restaurant", "restaurants" to "amenity:restaurant",
        "cafe" to "amenity:cafe", "cafes" to "amenity:cafe", "coffee" to "amenity:cafe", "coffee shop" to "amenity:cafe", "coffee shops" to "amenity:cafe",
        "gas station" to "amenity:fuel", "gas stations" to "amenity:fuel", "hotel" to "tourism:hotel", "hotels" to "tourism:hotel",
        "pharmacy" to "amenity:pharmacy", "pharmacies" to "amenity:pharmacy", "hospital" to "amenity:hospital", "hospitals" to "amenity:hospital",
        "park" to "leisure:park", "parks" to "leisure:park")
    fun category(value: String) = categories[value.trim().lowercase(java.util.Locale.ROOT)]
    fun needsLocation(query: String) = nearbyPosition.containsMatchIn(query)
    suspend fun lookup(context: Context, query: String, locationApproved: Boolean = false,
        fetch: suspend (String) -> List<MapPlace> = ::fetch): List<MapPlace> = withTimeout(20_000) {
        if (ChatRoutingSettings.localOnly(context)) throw IOException("Local only is on. Turn it off to use online place lookup; nothing was sent.")
        var search = clean(query) ?: throw IOException("Name a place to search.")
        var bias = ""
        val near = nearbyPosition
        if (near.containsMatchIn(search)) {
            if (!locationApproved) throw IOException("Location was not approved. Include a city or allow this nearby lookup.")
            if (context.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked == true)
                throw IOException("Unlock your phone or include a city for this place lookup.")
            if (!MapDeviceLocation.allowed(context)) throw IOException("Allow Ripple location access or include a city in your question.")
            val fix = withTimeoutOrNull(8_000) { MapDeviceLocation.current(context) }
                ?: throw IOException("Location is unavailable. Include a city in your question.")
            search = search.replace(near, "").trim()
            val tag=category(search)
            if(tag!=null)return@withTimeout fetch("https://photon.komoot.io/reverse?limit=5&radius=10&lat=${fix.latitude}&lon=${fix.longitude}&osm_tag=${Uri.encode(tag)}")
            val dLat=.18; val dLon=(.18 / kotlin.math.cos(Math.toRadians(fix.latitude)).coerceAtLeast(.1)).coerceAtMost(1.8)
            bias="&lat=${fix.latitude}&lon=${fix.longitude}&bbox=${(fix.longitude-dLon).coerceAtLeast(-180.0)},${(fix.latitude-dLat).coerceAtLeast(-90.0)},${(fix.longitude+dLon).coerceAtMost(180.0)},${(fix.latitude+dLat).coerceAtMost(90.0)}"
        } else {
            val area=Regex("^(.+?)\\s+(?:in|near|around)\\s+(.+)$",RegexOption.IGNORE_CASE).matchEntire(search)
            val tag=area?.groupValues?.get(1)?.let(::category)
            if(tag!=null) {
                val center=fetch("https://photon.komoot.io/api/?limit=1&q=${Uri.encode(area.groupValues[2])}").firstOrNull()
                    ?: return@withTimeout emptyList()
                currentCoroutineContext().ensureActive()
                if(ChatRoutingSettings.localOnly(context))throw IOException("Local only is on. Place lookup stopped.")
                return@withTimeout fetch("https://photon.komoot.io/reverse?limit=5&radius=10&lat=${center.latitude}&lon=${center.longitude}&osm_tag=${Uri.encode(tag)}")
            }
        }
        fetch("https://photon.komoot.io/api/?limit=5&q=${Uri.encode(search)}$bias")
    }
    private suspend fun fetch(url: String): List<MapPlace> =
        withContext(Dispatchers.IO) { coroutineScope {
            val owner = currentCoroutineContext()
            val http = URL(url).openConnection() as HttpURLConnection
            val cancellation = launch(Dispatchers.IO, start=CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { http.disconnect() } }
            try {
                owner.ensureActive()
                http.connectTimeout=8_000; http.readTimeout=10_000; http.useCaches=false; http.instanceFollowRedirects=false
                http.setRequestProperty("User-Agent", "Ripple/1.2 (Android; explicit place lookup)")
                if (http.responseCode != 200) throw IOException("Place lookup is unavailable. Try again later.")
                val bytes=http.inputStream.use { input ->
                    val buffer=ByteArray(4096); val output=java.io.ByteArrayOutputStream()
                    while(output.size() <= 256 * 1024) { owner.ensureActive(); val n=input.read(buffer); if(n<0)break; output.write(buffer,0,n) }
                    output.toByteArray()
                }
                owner.ensureActive()
                if (bytes.size > 256 * 1024) throw IOException("Place response was too large.")
                parse(String(bytes, Charsets.UTF_8))
            } finally { cancellation.cancel(); http.disconnect() }
        } }
    fun parse(body: String): List<MapPlace> {
        val features=JSONObject(body).optJSONArray("features") ?: return emptyList()
        return (0 until minOf(features.length(), 50)).mapNotNull { i -> runCatching {
            val f=features.getJSONObject(i); val g=f.getJSONObject("geometry")
            require(g.getString("type")=="Point")
            val c=g.getJSONArray("coordinates"); require(c.length()==2)
            val p=f.getJSONObject("properties")
            val name=listOf("name", "housenumber", "street", "city", "state", "country").map { p.optString(it).trim() }.filter { it.isNotBlank() }.distinct().joinToString(", ").take(240).filterNot(Char::isISOControl)
            MapPlace(c.getDouble(1), c.getDouble(0), name.ifBlank { "Selected place" })
        }.getOrNull() }.distinctBy { Pair(it.latitude,it.longitude) }.take(5)
    }
    fun attachment(places: List<MapPlace>) = LumoAttachment(RESULT_ATTACHMENT, text=JSONArray().apply {
        places.take(5).forEach { put(JSONObject().put("latitude",it.latitude).put("longitude",it.longitude).put("label",it.label)) }
    }.toString())
    fun places(attachment: LumoAttachment): List<MapPlace> {
        if (attachment.name !in setOf(RESULT_ATTACHMENT, DEVICE_LOCATION_ATTACHMENT) || attachment.images.isNotEmpty() || (attachment.text?.length ?: 0)>8000) return emptyList()
        return runCatching { val a=JSONArray(attachment.text); (0 until minOf(a.length(),5)).map {
            val p=a.getJSONObject(it); MapPlace(p.getDouble("latitude"),p.getDouble("longitude"),p.getString("label"))
        } }.getOrDefault(emptyList())
    }
}
