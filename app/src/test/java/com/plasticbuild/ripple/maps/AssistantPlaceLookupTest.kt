package com.plasticbuild.ripple.maps
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
class AssistantPlaceLookupTest {
 @Test fun conversationalNearbyQuestionsRouteDirectlyWithoutMentioningGps() {
  assertEquals("Dunkin near me",AssistantPlaceLookup.query("Is there a Dunkin nearby?"))
  assertEquals("coffee shop near me",AssistantPlaceLookup.query("Find me the closest coffee shop"))
  assertEquals("coffee shops near me",AssistantPlaceLookup.query("Where can I get coffee near me?"))
  assertEquals("restaurant near me",AssistantPlaceLookup.query("What's the nearest restaurant?"))
  assertNull(AssistantPlaceLookup.query("Is there a bug nearby?"))
  assertNull(AssistantPlaceLookup.query("Don't find me the closest coffee shop"))
 }
 @Test fun conversationalPhysicalNeedsAndUnqualifiedCoffeeQuestionUsePlaceSearch() {
  assertEquals("pharmacy near me",AssistantPlaceLookup.query("I need a pharmacy nearby"))
  assertEquals("Dunkin near me",AssistantPlaceLookup.query("I'm looking for a Dunkin around here"))
  assertEquals("Dunkin near me",AssistantPlaceLookup.query("I want a Dunkin near me"))
  assertEquals("coffee shops near me",AssistantPlaceLookup.query("Where can I get coffee?"))
  assertEquals("gas stations near me",AssistantPlaceLookup.query("Where can I get gas?"))
  assertEquals("Dunkin",AssistantPlaceLookup.query("Can you tell me where Dunkin is?"))
  assertEquals("Dunkin near me",AssistantPlaceLookup.query("I'd like you to find the closest Dunkin"))
  assertNull(AssistantPlaceLookup.query("I need a file nearby"))
  assertNull(AssistantPlaceLookup.query("Where can I get this document?"))
  assertNull(AssistantPlaceLookup.query("Tell me where the nearest function is"))
  assertNull(AssistantPlaceLookup.query("Where is my code?"))
  assertNull(AssistantPlaceLookup.query("Show this image on the map"))
  assertNull(AssistantPlaceLookup.query("If I need a pharmacy nearby, ask me first"))
 }
 @Test fun explicitPlaceCommandsAreRecognizedWithoutHijackingNormalQuestions() {
  assertEquals("Eiffel Tower",AssistantPlaceLookup.query("Show Eiffel Tower on the map"))
  assertEquals("coffee shops near me",AssistantPlaceLookup.query("find coffee shops near me"))
  assertNull(AssistantPlaceLookup.query("Explain map projection"))
  assertNull(AssistantPlaceLookup.query("Find a bug in this code"))
 }
 @Test fun naturalNearestBrandRequestsUseCurrentPositionInsteadOfModelGuessing() {
  listOf("Can you find the nearest Dunkin donuts to me?", "Please find the closest Dunkin donuts",
   "Where is the nearest Dunkin donuts?", "Nearest Dunkin donuts around here").forEach { question ->
   assertEquals(question, "Dunkin donuts near me", AssistantPlaceLookup.query(question))
   assertTrue(question, AssistantPlaceLookup.eligible(question))
   assertTrue(question, AssistantPlaceLookup.needsLocation(AssistantPlaceLookup.query(question)!!))
  }
  assertEquals("Dunkin donuts near me", AssistantPlaceLookup.query("Could you please find Dunkin donuts close to me?"))
 }
 @Test fun conversationalTellMeWhereUsesMapsWithoutAskingTheLanguageModelToInventATool() {
  listOf("Can you tell me where the nearest Dunkin donuts is?", "Tell me where the closest Dunkin donuts is",
   "Could you please tell me where the nearest Dunkin donuts is located?", "Where the nearest Dunkin donuts is?").forEach {
   assertEquals(it,"Dunkin donuts near me",AssistantPlaceLookup.query(it))
  }
  assertEquals("Dunkin donuts in Boston",AssistantPlaceLookup.query("Can you tell me where the nearest Dunkin donuts in Boston is?"))
  assertNull(AssistantPlaceLookup.query("Don't tell me where the nearest Dunkin donuts is"))
  assertNull(AssistantPlaceLookup.query("Tell me where the nearest function is"))
 }
 @Test fun explicitGpsOrMapsFunctionRequestPreservesTheExactBusinessWords() {
  val question="use the gps or maps function to find the closest bug y"
  val query=AssistantPlaceLookup.query(question)
  assertEquals("bug y near me",query)
  assertTrue(AssistantPlaceLookup.needsLocation(query!!))
  assertTrue(AssistantPlaceLookup.eligible(question))
  assertEquals("Big Y near me",AssistantPlaceLookup.query("Please use maps to find the nearest Big Y"))
  val namedCity=AssistantPlaceLookup.query("use the gps or maps function to find the closest bug y in Boston")
  assertEquals("bug y in Boston",namedCity)
  assertFalse(AssistantPlaceLookup.needsLocation(namedCity!!))
 }
 @Test fun explicitPlaceResourceWordsDoNotTurnCodeOrNumbersIntoPhysicalSearches() {
  listOf("use the gps or maps function to find the closest bug in this code",
   "use maps to find the nearest prime number", "Do not use maps to find the closest bug y",
   "use the maps function to find the closest function in this code").forEach {
   assertNull(it,AssistantPlaceLookup.query(it))
  }
 }
 @Test fun namedCitiesDoNotImplyPermissionToUseCurrentLocation() {
  val query=AssistantPlaceLookup.query("Can you find the nearest Dunkin donuts in Boston?")
  assertEquals("Dunkin donuts in Boston",query)
  assertFalse(AssistantPlaceLookup.needsLocation(query!!))
  assertEquals("coffee shops in Paris",AssistantPlaceLookup.query("Could you find coffee shops in Paris?"))
  assertEquals("Dunkin donuts in Boston",AssistantPlaceLookup.query("Please find Dunkin donuts in Boston"))
  assertEquals("Dunkin donuts near Cambridge",AssistantPlaceLookup.query("Find Dunkin donuts near Cambridge"))
 }
 @Test fun nearestNumbersAndNegatedOrQuotedCommandsAreNotPlaceLookups() {
  listOf("Find the nearest prime number to me", "Find the closest color in this image",
   "Find the nearest function", "Find answers in this document", "Find information in Boston",
   "Find coffee shops in this screenshot", "Don't find the nearest Dunkin donuts to me",
   "If I ask you find the nearest Dunkin donuts to me", "\"Find the nearest Dunkin donuts to me\"").forEach {
   assertNull(it,AssistantPlaceLookup.query(it))
  }
 }
 @Test fun modelMapDecisionPreservesNearbyIntentEvenWhenItOmitsCurrentPosition() {
  val question="Can you find the nearest Dunkin donuts to me?"
  val result=AssistantPlaceLookup.decision("{\"ripple_map_search\":{\"query\":\"Dunkin donuts\"}}",question)
  assertEquals("Dunkin donuts near me",result)
  assertTrue(AssistantPlaceLookup.needsLocation(result!!))
 }
 @Test fun nearbyPositionPhrasesAllRequireTheLocationGate() {
  listOf("coffee shops near me","Dunkin donuts around here","Dunkin donuts close to me",
   "cafes in my area","parks close by").forEach { assertTrue(it,AssistantPlaceLookup.needsLocation(it)) }
  assertFalse(AssistantPlaceLookup.needsLocation("Dunkin donuts in Boston"))
 }
 @Test fun modelToolCannotBorrowPrivateHistoryOrSupplyUrls() {
  assertEquals("Paris",AssistantPlaceLookup.decision("{\"ripple_map_search\":{\"query\":\"Paris\"}}","Find places in Paris"))
  assertTrue(runCatching { AssistantPlaceLookup.decision("{\"ripple_map_search\":{\"query\":\"private OCR secret\"}}","Find places in Paris") }.isFailure)
  assertTrue(runCatching { AssistantPlaceLookup.decision("{\"ripple_map_search\":{\"query\":\"Paris\",\"url\":\"evil\"}}","Paris") }.isFailure)
 }
 @Test fun bareWhereProseIsNotBroadlyEligibleButExplicitWhereFormsStillAre() {
  listOf("Help me plan a relaxed day at home with four activities. Put them in a sensible order, explain why each one comes where it does, and keep the total under eight hours.",
   "Explain why the comma goes where it does.", "Where do these ideas come from in the essay?").forEach {
   assertNull(it, AssistantPlaceLookup.query(it)); assertFalse(it, AssistantPlaceLookup.eligible(it))
  }
  listOf("Where is the nearest pharmacy?", "Where is Paris?", "Can you tell me where the nearest Dunkin donuts is?",
   "Where can I get coffee?", "Which cafes would you suggest in Paris?", "Find coffee shops in Boston").forEach {
   assertTrue(it, AssistantPlaceLookup.eligible(it))
  }
 }
 @Test fun privateClassifierInvalidOrNonPlaceOutputIsNoToolRequestForLooseQuestions() {
  val cafes = "Which cafes would you suggest for studying?"
  assertNull(AssistantPlaceLookup.query(cafes)); assertTrue(AssistantPlaceLookup.eligible(cafes))
  listOf("NONE", "Try a quiet cafe with good light.", "{\"ripple_map_search\":", "{\"ripple_map_search\":{\"query\":\"cafes\",\"url\":\"evil\"}}",
   "{\"ripple_map_search\":{\"query\":\"" + "cafes ".repeat(140) + "\"}}", "{\"ripple_map_search\":{\"query\":\"Starbucks Seattle\"}}",
   "{\"ripple_map_search\":{\"query\":\"studying\"}}").forEach {
   assertNull(it.take(60), AssistantPlaceLookup.privateDecision(it, cafes))
  }
  assertEquals("cafes", AssistantPlaceLookup.privateDecision("{\"ripple_map_search\":{\"query\":\"cafes\"}}", cafes))
  val placeValue = "Explain the place value of the digit 7 in 4725."
  assertTrue(AssistantPlaceLookup.eligible(placeValue)); assertNull(AssistantPlaceLookup.query(placeValue))
  listOf("place value", "digit", "digit museum").forEach {
   assertNull(it, AssistantPlaceLookup.privateDecision("{\"ripple_map_search\":{\"query\":\"$it\"}}", placeValue))
  }
  val louvre = "Which cafes near the Louvre are quiet?"
  assertNull(AssistantPlaceLookup.query(louvre))
  assertEquals("Louvre", AssistantPlaceLookup.privateDecision("{\"ripple_map_search\":{\"query\":\"Louvre\"}}", louvre))
 }
 @Test fun privateClassifierKeepsStrictErrorsAndNearbyIntentForExplicitPlaceRequests() {
  assertEquals("Paris", AssistantPlaceLookup.privateDecision("{\"ripple_map_search\":{\"query\":\"Paris\"}}", "Find places in Paris"))
  assertTrue(runCatching { AssistantPlaceLookup.privateDecision("{\"ripple_map_search\":{\"query\":\"private OCR secret\"}}", "Find places in Paris") }.isFailure)
  assertTrue(runCatching { AssistantPlaceLookup.privateDecision("{\"ripple_map_search\":{\"query\":\"Paris\",\"url\":\"evil\"}}", "Show Paris on the map") }.isFailure)
  val nearest = AssistantPlaceLookup.privateDecision("{\"ripple_map_search\":{\"query\":\"Dunkin donuts\"}}", "Can you find the nearest Dunkin donuts to me?")
  assertEquals("Dunkin donuts near me", nearest); assertTrue(AssistantPlaceLookup.needsLocation(nearest!!))
  // The strict public decision itself is unchanged.
  assertTrue(runCatching { AssistantPlaceLookup.decision("{\"ripple_map_search\":{\"query\":\"Starbucks Seattle\"}}", "Which cafes would you suggest for studying?") }.isFailure)
 }
 @Test fun photonCoordinatesAreValidatedAndCardsRoundTripThroughExistingAttachmentStorage() {
  val found=AssistantPlaceLookup.parse("""{"features":[{"geometry":{"type":"Point","coordinates":[2.2945,48.8584]},"properties":{"name":"Eiffel Tower","city":"Paris"}},{"geometry":{"type":"Point","coordinates":[200,100]},"properties":{"name":"Invalid"}}]}""")
  assertEquals(1,found.size);assertEquals(48.8584,found[0].latitude!!,0.0)
  assertEquals(found,AssistantPlaceLookup.places(AssistantPlaceLookup.attachment(found)))
 }
 @Test fun categoryInCityUsesRealGeocoderCoordinateAndOneBoundedNearbyRequest() = kotlinx.coroutines.runBlocking {
  val app=org.robolectric.RuntimeEnvironment.getApplication()
  com.plasticbuild.ripple.ChatRoutingSettings.setLocalOnly(app,false)
  val urls=mutableListOf<String>()
  val center=MapPlace(48.85,2.35,"Paris")
  val result=AssistantPlaceLookup.lookup(app,"coffee shops in Paris") { url -> urls += url; listOf(center) }
  assertEquals(2,urls.size);assertTrue(urls[0].contains("q=Paris"));assertTrue(urls[1].contains("/reverse?"))
  assertTrue(urls[1].contains("osm_tag=amenity%3Acafe"));assertEquals(listOf(center),result)
 }
 @Test fun localOnlyStopsPlaceLookupBeforeAnyTransport() = kotlinx.coroutines.runBlocking {
  val app=org.robolectric.RuntimeEnvironment.getApplication()
  com.plasticbuild.ripple.ChatRoutingSettings.setLocalOnly(app,true)
  var called=false
  assertTrue(runCatching { AssistantPlaceLookup.lookup(app,"Paris") { called=true; emptyList() } }.isFailure)
  assertFalse(called)
 }
 @Test fun nearestBrandNeedsPerTurnApprovalBeforeAnyTransport() = kotlinx.coroutines.runBlocking {
  val app=org.robolectric.RuntimeEnvironment.getApplication()
  com.plasticbuild.ripple.ChatRoutingSettings.setLocalOnly(app,false)
  val query=AssistantPlaceLookup.query("Can you find the nearest Dunkin donuts to me?")!!
  var called=false
  val result=runCatching { AssistantPlaceLookup.lookup(app,query,locationApproved=false) { called=true; emptyList() } }
  assertTrue(result.isFailure);assertFalse(called)
  assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("not approved"))
 }
}
