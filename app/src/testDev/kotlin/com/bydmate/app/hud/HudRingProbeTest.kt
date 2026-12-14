package com.bydmate.app.hud

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HudRingProbeTest {
    private val frames = mutableListOf<ByteArray>()
    private var rc = 0
    private var active = false
    private var checks = 0
    private val sink = object : HudEventSink {
        override fun fireEvent(topic: Long, payload: ByteArray): Int {
            assertEquals(HudSomeIpBridge.TOPIC_NAVI, topic)
            frames.add(payload)
            return rc
        }
    }
    private fun probe(parked: suspend () -> Boolean = { checks++; true }) =
        HudRingProbe({ sink }, parked, { active })

    @Test fun requiresFreshPAndZeroIncludingRawFractionalSpeed() {
        assertTrue(ringParked(listOf(0 to 0, 0 to 1)))
        assertFalse(ringParked(null))
        assertFalse(ringParked(listOf(0 to 0)))
        assertFalse(ringParked(listOf(1 to 0, 0 to 1)))
        assertFalse(ringParked(listOf(0 to 0, 1 to 1)))
        assertFalse(ringParked(listOf(0 to 0, 0 to 2)))
        assertFalse(ringParked(listOf(0 to 0.1f.toRawBits(), 0 to 1)))
        assertFalse(ringParked(listOf(0 to Float.NaN.toRawBits(), 0 to 1)))
    }

    @Test fun successfulSequenceNeedsControlAndOneAnswerPerStep() = runTest {
        val probe = probe()
        val seen = mutableListOf<RingStep>()
        probe.run {
            seen += it
            val shape = if (it == RingStep.CONTROL) RingShape.ARROW else RingShape.CIRCLE_CCW
            probe.answer(RingAnswer(it, shape, RingDirection.RIGHT))
        }
        assertEquals(RingStep.values().toList(), seen)
        assertEquals(9, checks)
        assertEquals(10, frames.size)
        assertArrayEquals(HudProtobufBuilder.buildClearFrame(0), frames.last())
    }

    @Test fun noMarkerOrWrongControlStopsBeforeFirstRing() = runTest {
        for (shape in listOf(RingShape.NO_MARKER, RingShape.BLANK, RingShape.CIRCLE_CW, RingShape.ARROW)) {
            val probe = probe()
            frames.clear()
            probe.run { probe.answer(RingAnswer(it, shape, RingDirection.LEFT)) }
            assertEquals(2, frames.size)
        }
    }

    @Test fun transportRefusalIsNotAVisualResult() = runTest {
        rc = 1
        val reason = probe().run { fail() }
        assertTrue(reason.contains("rc=1"))
        assertEquals(1, frames.size)
    }

    @Test fun routeStartingDuringReadPreventsSendAndClear() = runTest {
        val probe = probe { active = ++checks > 1; true }
        probe.run { }
        assertEquals(1, frames.size)
    }

    @Test fun exitFromParkAbortsBeforeNextFrame() = runTest {
        probe { ++checks == 1 }.run { }
        assertEquals(2, frames.size)
        assertArrayEquals(HudProtobufBuilder.buildClearFrame(0), frames.last())
    }

    @Test fun timeoutDoesNotAdvanceAndAlwaysReleasesOwnership() = runTest {
        val shown = mutableListOf<RingStep>()
        val reason = probe().run { shown += it }
        assertTrue(reason.contains("Время"))
        assertEquals(listOf(RingStep.CONTROL), shown)
        assertFalse(hudProbeLock.isLocked)
        assertArrayEquals(HudProtobufBuilder.buildClearFrame(0), frames.last())
    }

    @Test fun cancellationAndMutualExclusion() = runTest {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val job = launch { probe().run { started.complete(Unit) } }
        started.await()
        probe().run { fail() }
        job.cancelAndJoin()
        assertFalse(hudProbeLock.isLocked)
        assertEquals(2, frames.size)
        assertArrayEquals(HudProtobufBuilder.buildClearFrame(0), frames.last())
    }
}
