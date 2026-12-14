package com.bydmate.app.navdata

import com.bydmate.app.media.WazeNotification
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WazePersonalTest {
    private val hub = NavGuidanceHub
    private fun read(code: Int, meters: Int, at: Long, street: String = "") {
        hub.update(NavGuidance(code, meters, street, waze = true), NavGuidanceHub.Source.A11Y, at)
    }

    @Before @After fun reset() = hub.reset()

    @Test fun restartedRouteCannotInheritOldStreetOrLateScreenshot() {
        read(2, 50, 1000, "A")
        val epoch = hub.snapshot(1000).visualEpoch
        hub.endWithoutRoute(1100, 5200)
        read(0, 40, 5300)
        WazeVisualFeed.onReading(2, 5400, epoch)
        val s = hub.snapshot(5401)
        assertTrue(s.active)
        assertEquals(0, s.maneuverGaode)
        assertEquals("", s.road)
        assertEquals(40, s.distanceMeters)
    }

    @Test fun nextTurnDoesNotBorrowPreviousDistance() {
        read(2, 40, 1000, "A")
        read(1, 0, 2000)
        val s = hub.snapshot(2001)
        assertEquals(1, s.maneuverGaode)
        assertEquals(0, s.distanceMeters)
        assertEquals("", s.road)
    }

    @Test fun emptyWindowCannotExtendTheRoute() {
        read(2, 50, 1000)
        hub.keepAlive(11000)
        assertTrue(hub.snapshot(13000).active)
        assertFalse(hub.snapshot(13001).active)
        assertFalse(hub.wazeRoute)
    }

    @Test fun missingDirectionExpiresEvenWithFreshDistance() {
        read(2, 50, 1000)
        read(0, 45, 6000)
        read(0, 35, 13001)
        assertEquals(0, hub.snapshot(13002).maneuverGaode)
        assertTrue(hub.snapshot(13002).active)
    }

    @Test fun switchingNavigatorsIsolatesArrowAndCamera() {
        hub.updateFromNotification(NavGuidanceHub.RichUpdate(2, 30, "A", cameraAlert = "camera"), 1000)
        read(0, 50, 1500)
        hub.updateFromNotification(NavGuidanceHub.RichUpdate(1, 15, "B"), 1600)
        val s = hub.snapshot(1700)
        assertTrue(s.waze)
        assertEquals("", s.cameraAlert)
        assertEquals(0, s.maneuverGaode)
        assertEquals("", s.road)
        hub.update(NavGuidance(1, 0), NavGuidanceHub.Source.A11Y, 1800)
        assertFalse(hub.snapshot(1801).waze)
        assertEquals(0, hub.snapshot(1801).distanceMeters)
    }

    @Test fun notificationOnlyReplacesStaleWindowAndRemovalRespectsOwner() {
        val n = checkNotNull(WazeNotification.parse(listOf("Za 80 m", "Odbočte vlevo")))
        read(2, 90, 1000)
        hub.update(n, NavGuidanceHub.Source.NOTIFICATION, 4000)
        hub.wazeNotificationRemoved(4500)
        assertEquals(2, hub.snapshot(4501).maneuverGaode)
        hub.update(n, NavGuidanceHub.Source.NOTIFICATION, 11500)
        assertEquals(1, hub.snapshot(11501).maneuverGaode)
        assertTrue(hub.wazeRoute)
        hub.wazeNotificationRemoved(11600)
        assertFalse(hub.snapshot(11601).active)
    }

    @Test fun rejectsAmbiguousNotificationAndArrivalTime() {
        assertNull(WazeNotification.parse(listOf("Turn left", "80 m", "10 km")))
        assertNull(WazeNotification.parse(listOf("Turn left", "20 min")))
        assertNull(WazeNotification.parse(listOf("Heavy traffic", "500 m")))
        assertEquals(26, WazeNotification.parse(listOf("100 m", "Take the 2nd exit"))?.maneuverGaode)
    }

    @Test fun nonstandardNotificationNeedsAnInstruction() {
        assertNull(WazeNotification.parse(listOf("On the right", "80 m"), standard = false))
        val turn = WazeNotification.parse(listOf("Turn right", "80 m"), standard = false)
        assertEquals(2, turn?.maneuverGaode)
        assertEquals(80, turn?.distanceMeters)
    }

    @Test fun freshNonWazeNotificationStartsCleanAfterWazeEnded() {
        read(2, 45, 1000, "A")
        hub.endWithoutRoute(1100, 5200)
        hub.updateFromNotification(NavGuidanceHub.RichUpdate(1, 200, "B"), 5300)
        val s = hub.snapshot(5400)
        assertFalse(s.waze)
        assertEquals(1, s.maneuverGaode)
        assertEquals(200, s.distanceMeters)
        assertEquals("B", s.road)
    }

    @Test fun numberedExitsTakePriorityOverGenericRing() {
        listOf("Na kruhovém objezdu použijte 2. výjezd", "2.\u00a0výjezd", "druhým výjezdem",
            "круговое движение, второй съезд", "2-й съезд", "Take the 2nd exit").forEach {
            assertEquals(it, 26, WazeAccessibilityReader.exitCode(it))
        }
        assertEquals(34, WazeAccessibilityReader.exitCode("10. výjezd"))
        assertNull(WazeAccessibilityReader.exitCode("11. výjezd"))
        assertNull(WazeAccessibilityReader.exitCode("D2 výjezd 35"))
        assertEquals(13, WazeAccessibilityReader.maneuverCode("Na kruhovém objezdu"))
        read(26, 40, 1000)
        hub.updateManeuverHint(13, 1100)
        assertEquals(26, hub.snapshot(1110).maneuverGaode)
    }
}
