package com.plasticbuild.ripple.data
import org.junit.Assert.*
import org.junit.Test
import com.plasticbuild.ripple.OverlayNames
import com.plasticbuild.ripple.OverlayRules
class OverlayConfigTest {
 @Test fun freshInstallUsesLongPress() { assertEquals(ActionType.CTS_AUTO,OverlayConfigCodec.decode(null).segments.single().gestures[GestureType.LONG_PRESS]) }
 @Test fun upgradePreservesGestureAndProfile() {
  val raw="""{"isEnabled":false,"isVisible":true,"segments":[{"width":444,"height":50,"gestures":{"DOUBLE_TAP":"CTS_AUTO"},"targetScreen":2,"targetOrientation":1,"toolbarWidthDp":720,"customName":" My inner screen "}]}"""
  val config=OverlayConfigCodec.decode(raw);val segment=config.segments.single()
  assertTrue(config.isEnabled);assertFalse(config.isVisible);assertTrue(config.isEnabledInLandscape)
  assertEquals(444,segment.width);assertEquals(2,segment.targetScreen);assertEquals(1,segment.targetOrientation)
  assertEquals(ActionType.CTS_AUTO,segment.gestures[GestureType.DOUBLE_TAP]);assertFalse(segment.gestures.containsKey(GestureType.LONG_PRESS))
  assertEquals(720,segment.toolbarPortraitWidthDp);assertEquals("My inner screen",segment.customName)
 }
 @Test fun unknownGesturesDoNotDestroyOtherOverlays() {
  val config=OverlayConfigCodec.decode("""{"segments":[{"gestures":{"FUTURE":"CTS_AUTO","LONG_PRESS":"FUTURE_ACTION","DOUBLE_TAP":"HOME"}},{"width":200}]}""")
  assertEquals(2,config.segments.size);assertEquals(mapOf(GestureType.DOUBLE_TAP to ActionType.HOME),config.segments[0].gestures)
 }
 @Test fun explicitEmptyListStaysEmpty() { assertTrue(OverlayConfigCodec.decode("""{"segments":[]}""").segments.isEmpty()) }
 @Test fun invalidGeometryAndWidthsAreClamped() {
  val segment=OverlayConfigCodec.decode("""{"segments":[{"width":-20,"xOffset":-5,"toolbarWidthDp":1,"toolbarPortraitWidthDp":99999}]}""").segments.single()
  assertEquals(1,segment.width);assertEquals(0,segment.xOffset);assertEquals(320,segment.toolbarWidthDp);assertEquals(1200,segment.toolbarPortraitWidthDp)
 }
 @Test fun roundTripKeepsCustomProfile() {
  val config=OverlayConfig(segments=listOf(OverlaySegment(targetScreen=2,targetOrientation=2,toolbarWidthDp=600,toolbarPortraitWidthDp=350,customName="Inside")))
  assertEquals(config,OverlayConfigCodec.decode(OverlayConfigCodec.encode(config)))
 }
 @Test fun coveringNavigationButtonsRequiresExplicitBooleanOptInAndSurvivesRoundTrip() {
  for(value in listOf(null,"false","null","\"true\"","1","{}","[]")) {
   val field=value?.let { ",\"coverNavigationButtons\":$it" } ?: ""
   val segment=OverlayConfigCodec.decode("{\"segments\":[{\"width\":444$field}]}").segments.single()
   assertFalse("Invalid or absent opt-in: $value",segment.coverNavigationButtons)
   assertEquals(444,segment.width)
  }
  val config=OverlayConfig(segments=listOf(OverlaySegment(coverNavigationButtons=true),OverlaySegment()))
  assertEquals(config,OverlayConfigCodec.decode(OverlayConfigCodec.encode(config)))
  assertTrue(OverlayConfigCodec.decode("""{"segments":[{"coverNavigationButtons":true}]}""").segments.single().coverNavigationButtons)
 }
 @Test fun fourFoldOrientationsMatchOnlyTheirTargets() {
  for(state in 0..3) for(screen in 1..2) for(orientation in 1..2) assertEquals(state==(screen-1)*2+orientation-1,OverlayRules.matches(state,screen,orientation))
  for(state in 0..3) assertTrue(OverlayRules.matches(state,0,0))
 }
 @Test fun namesFollowProfileUntilRenamed() {
  assertTrue(OverlayNames.title(null,2,1).contains("Inner screen"));assertTrue(OverlayNames.title(null,2,1).contains("Portrait"))
  assertEquals("Chosen name",OverlayNames.title(" Chosen name ",1,2));assertNull(OverlayNames.normalized("  "))
 }
}
