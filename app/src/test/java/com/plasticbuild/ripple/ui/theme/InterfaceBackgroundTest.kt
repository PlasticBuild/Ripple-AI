package com.plasticbuild.ripple.ui.theme

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import com.plasticbuild.ripple.ThemeStyle

class InterfaceBackgroundTest {
    @Test fun decorativeMotionSettlesWithoutAnotherTimer() = runBlocking {
        var frames = 0
        var timers = 0
        val phases = mutableListOf<Float>()
        runInterfaceMotion(true, 40_000L, frame = {
            check(frames <= 60) { "Idle background requested another frame" }
            frames++ * 100_000_000L
        }, pause = { timers++ }, update = phases::add)
        assertEquals(60, timers)
        assertEquals(60, phases.size)
        assertEquals(.125f, phases.last(), .00001f)
        assertTrue(phases.last() - phases[58] < phases[40] - phases[39])
    }

    @Test fun disabledAnimationDoesNotReadAFrameScheduleATimerOrWriteState() = runBlocking {
        runInterfaceMotion(false, 65_000,
            frame = { error("Disabled animation must not subscribe to the frame clock") },
            pause = { error("Disabled animation must not schedule work") },
            update = { error("Disabled animation must not invalidate drawing") })
    }

    @Test fun cancellationAtVisibilityLossStopsFrameConsumptionAndDrawing() = runBlocking<Unit> {
        val frames = Channel<Long>(Channel.UNLIMITED)
        val values = mutableListOf<Float>()
        var pauses = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            runInterfaceMotion(true, 80_000, frame = { frames.receive() }, pause = { pauses++ }, update = values::add)
        }
        frames.send(0)
        frames.send(100_000_000)
        yield()
        assertEquals(1, values.size)
        assertTrue(values.single() > 0f)
        job.cancelAndJoin()
        val scheduled = pauses
        frames.send(200_000_000)
        yield()
        assertEquals("Hidden/disposed animation cannot issue another draw", 1, values.size)
        assertEquals("No timer is scheduled after cancellation", scheduled, pauses)
        frames.close()
    }

    @Test fun stalledFramesAreClampedInsteadOfCatchingUpWithAVisibleJump() = runBlocking<Unit> {
        val frames = Channel<Long>(Channel.UNLIMITED)
        val values = mutableListOf<Float>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            runInterfaceMotion(true, 80_000, initialPhase = .25f,
                frame = { frames.receive() }, pause = {}, update = values::add)
        }
        frames.send(0)
        frames.send(50_000_000_000)
        yield()
        assertEquals(.25f + 150f / 80_000f, values.single(), .000001f)
        job.cancelAndJoin()
        frames.close()
    }

    @Test fun eachThemeSelectsADistinctCalmPatternAndBoundedCadence() {
        val patterns = ThemeStyle.entries.map(InterfaceBackgroundPattern::forStyle)
        assertEquals(6, patterns.toSet().size)
        assertEquals(InterfaceBackgroundPattern.SOFT_RIPPLES, patterns[0])
        assertEquals(InterfaceBackgroundPattern.LIGHT_CAUSTICS, patterns[1])
        assertEquals(InterfaceBackgroundPattern.MATTE_CONTOURS, patterns[2])
        assertEquals(InterfaceBackgroundPattern.GRAPHITE_RULES, patterns[3])
        assertEquals(InterfaceBackgroundPattern.PAPER_WASH, patterns[4])
        assertEquals(InterfaceBackgroundPattern.STILL, patterns[5])
        assertTrue(patterns.take(5).all { it.animated })
        assertFalse(patterns[5].animated)
        assertTrue(patterns.take(3).all { it.periodMillis >= 60_000L })
        assertTrue(patterns.subList(3, 5).all { it.periodMillis in 36_000L..60_000L })
        assertTrue(INTERFACE_FRAME_DELAY_MS >= 33L)
    }

    @Test fun newThemeClocksMakeBoundedProgressWithinFourSeconds() = runBlocking<Unit> {
        for (style in listOf(ThemeStyle.GRAPHITE, ThemeStyle.PAPER)) {
            val frames = Channel<Long>(Channel.UNLIMITED)
            val values = mutableListOf<Float>()
            val period = InterfaceBackgroundPattern.forStyle(style).periodMillis
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                runInterfaceMotion(true, period, frame = { frames.receive() }, pause = {}, update = values::add)
            }
            repeat(121) { frames.send(it * 33_000_000L) }
            yield()
            assertEquals(120, values.size)
            assertEquals(3_960f / period, values.last(), .00001f)
            assertTrue("Visible motion progresses within seconds", values.last() >= .08f)
            assertTrue(values.zipWithNext().all { (before, after) -> after > before && after - before <= .001f })
            job.cancelAndJoin()
            frames.close()
        }
    }
}
