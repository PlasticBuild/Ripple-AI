package com.plasticbuild.ripple

import android.accessibilityservice.AccessibilityService
import android.graphics.Insets
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class ActivationNativeNavigationTest {
    private var reads = 0
    private var time = 100L
    private var nodes: List<AccessibilityWindowInfo> = emptyList()
    private val resolver = ActivationNativeNavigation({ reads++; nodes }, { time })

    @Test fun exactSystemUiHomeResolvesWithoutTrustingIncorrectOemInsets() {
        nodes = listOf(button("com.android.systemui", "home"))
        val hit = at()
        assertEquals(AccessibilityService.GLOBAL_ACTION_HOME, hit?.action)
        assertTrue(requireNotNull(hit).contains(540f, 2360f))
        assertFalse(hit.contains(100f, 2360f))
    }

    @Test fun backAndRecentsUseTheirActualIdsWithoutAssumingSamsungButtonOrder() {
        nodes = listOf(button("com.android.systemui", "recent_apps"))
        assertEquals(AccessibilityService.GLOBAL_ACTION_RECENTS, at()?.action)
        nodes = listOf(button("com.android.systemui", "back")); resolver.clear()
        assertEquals(AccessibilityService.GLOBAL_ACTION_BACK, at()?.action)
    }

    @Test fun similarlyNamedAppControlNeverBecomesANativeNavigationAction() {
        nodes = listOf(button("com.example.screen", "home", "Home"))
        assertNull(at())
    }

    @Test fun systemUiLabelsWithoutAnExactNavigationIdDoNotGuessHome() {
        nodes = listOf(button("com.android.systemui", "unknown", "Home"))
        assertNull(at())
    }

    @Test fun hiddenDisabledOrUntouchableNativeNodeDoesNotQualify() {
        listOf("hidden", "disabled", "untouchable").forEach { state ->
            nodes = listOf(button("com.android.systemui", "home", change = {
                when (state) {
                    "hidden" -> isVisibleToUser = false
                    "disabled" -> isEnabled = false
                    else -> { isClickable = false; isFocusable = false }
                }
            }))
            resolver.clear(); assertNull(state, at())
        }
    }

    @Test fun pixelTaskbarLabelRequiresTrustedHostAndActualNavigationStrip() {
        nodes = listOf(button("com.google.android.apps.nexuslauncher", null, "Home"))
        assertNull(at())
        assertEquals(AccessibilityService.GLOBAL_ACTION_HOME, at(Insets.of(0, 0, 0, 100))?.action)
        nodes = listOf(button("com.google.android.apps.nexuslauncher", "home", "Home", Rect(400, 300, 680, 400)))
        resolver.clear()
        assertNull(resolver.at(0, 1080, 2400, Insets.of(0, 0, 0, 100), 540f, 350f))
    }

    @Test fun cachedDownResolutionAvoidsRepeatedTraversalAndExpires() {
        nodes = listOf(button("com.android.systemui", "home"))
        assertNotNull(at()); assertNotNull(at()); assertEquals(1, reads)
        nodes = emptyList(); time += 1001
        assertNull(at()); assertEquals(2, reads)
        nodes = listOf(button("com.android.systemui", "home")); resolver.clear()
        assertNotNull(at()); assertEquals(3, reads)
    }

    @Test fun rotatedGeometryCannotUseOldHomeBounds() {
        nodes = listOf(button("com.android.systemui", "home"))
        assertNotNull(at())
        assertNull(resolver.at(0, 2400, 1080, Insets.NONE, 540f, 2360f))
        assertEquals(2, reads)
    }

    @Test fun acceptedNativeNodeClickNeverAlsoRunsTheGlobalActionOrRetraversesWindows() {
        var clicks=0;var globals=0
        nodes=listOf(button("com.android.systemui","home"))
        val navigation=ActivationNativeNavigation({ reads++;nodes },{ time },clickNode={ node ->
            assertEquals("com.android.systemui:id/home",node.viewIdResourceName);clicks++;true
        })
        try {
            val hit=navigation.at(0,1080,2400,Insets.NONE,540f,2360f)!!
            assertTrue(hit.retainedNode)
            nodes=emptyList()
            assertEquals(ActivationNativeNavigation.Route("node-click",true),hit.activate { globals++;true })
            assertEquals(1,clicks);assertEquals(0,globals);assertEquals(1,reads)
        }finally { navigation.clear() }
    }

    @Test fun unsupportedOrDisappearedNativeNodeFallsBackExactlyOnceToItsVerifiedAction() {
        for(throws in listOf(false,true)) {
            var clicks=0;var globals=0
            nodes=listOf(button("com.android.systemui","back"))
            val navigation=ActivationNativeNavigation({ nodes },{ time },clickNode={
                clicks++;if(throws)throw IllegalStateException("Node window disappeared")else false
            })
            try {
                val hit=navigation.at(0,1080,2400,Insets.NONE,540f,2360f)!!
                val route=hit.activate { action -> assertEquals(AccessibilityService.GLOBAL_ACTION_BACK,action);globals++;true }
                assertEquals(ActivationNativeNavigation.Route("global-action",true),route)
                assertEquals(1,clicks);assertEquals(1,globals)
            }finally { navigation.clear() }
        }
    }

    @Test fun clearAndExpiryReleaseCachedNodeCopiesOnceAndOldHeldHitsRemainSafe() {
        var released=0;var clicks=0;var globals=0
        nodes=listOf(button("com.android.systemui","home"))
        val navigation=ActivationNativeNavigation({ nodes },{ time },clickNode={ clicks++;true },releaseNode={ released++ })
        val old=navigation.at(0,1080,2400,Insets.NONE,540f,2360f)!!
        time+=1001
        val refreshed=navigation.at(0,1080,2400,Insets.NONE,540f,2360f)!!
        assertEquals(1,released);assertFalse(old.retainedNode);assertTrue(refreshed.retainedNode)
        assertEquals(ActivationNativeNavigation.Route("global-action",true),old.activate { globals++;true })
        assertEquals(0,clicks);assertEquals(1,globals)
        navigation.clear();navigation.clear()
        assertEquals(2,released);assertFalse(refreshed.retainedNode)
    }

    @Test fun cacheAndDiagnosticsHaveFiniteOwnershipBounds() {
        var released=0
        nodes=List(20) { button("com.android.systemui","home") }
        val navigation=ActivationNativeNavigation({ nodes },{ time },releaseNode={ released++ })
        assertNotNull(navigation.at(0,1080,2400,Insets.NONE,540f,2360f))
        navigation.clear();assertEquals(12,released)
        repeat(40) { index -> navigation.recordTiming(ActivationNativeNavigation.TapTiming(index.toLong(),1,2,3,4,"node-click",2,true)) }
        val trace=navigation.recentTimings()
        assertEquals(32,trace.size);assertEquals(8L,trace.first().downUptimeMs);assertEquals(39L,trace.last().downUptimeMs)
    }

    private fun at(insets: Insets = Insets.NONE) = resolver.at(0, 1080, 2400, insets, 540f, 2360f)

    private fun button(host: String, id: String?, label: String? = null,
        bounds: Rect = Rect(400, 2300, 680, 2400), change: AccessibilityNodeInfo.() -> Unit = {}): AccessibilityWindowInfo {
        val root = AccessibilityNodeInfo.obtain().apply {
            packageName = host
            viewIdResourceName = id?.let { "$host:id/$it" }
            contentDescription = label
            isVisibleToUser = true; isEnabled = true; isClickable = true
            setBoundsInScreen(bounds)
            change()
        }
        return AccessibilityWindowInfo.obtain().also {
            shadowOf(it).setType(AccessibilityWindowInfo.TYPE_SYSTEM)
            shadowOf(it).setRoot(root)
        }
    }
}
