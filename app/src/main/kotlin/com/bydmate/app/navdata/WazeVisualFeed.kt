package com.bydmate.app.navdata

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.cluster.SteeringWheelKeyService

/** What NavA11yFeed does after a read of a Waze window, as validated on the Sea Lion 07 in the fork:
 *  - the arrow: Waze 4.105 draws it as an image only, so a read without a maneuver text asks
 *    [WazeVisualManeuverReader] for the icon; [VisualManeuverFilter] lets a new direction in after
 *    two agreeing readings and the hub takes it as a hint ([NavGuidanceHub.updateManeuverHint]);
 *  - a ring's exit: the icon shows no number, so within [RING_EXIT_METERS] of a ring the window's
 *    text is searched for it ([WazeAccessibilityReader.roundaboutExit]) and the hint becomes 24+N;
 *  - the route end: Waze shows its map without the route bar once a route is cancelled or reached,
 *    and two such reads at least [NO_ROUTE_CONFIRM_MS] apart end a route Waze fed last.
 *  Never asks for a HUD refresh or a CLEAR: a changed arrow is redrawn without one, and every CLEAR
 *  here blinked the card. Reads of other packages pass through untouched. */
object WazeVisualFeed {
    /** LogRecorder records this tag; a tag of its own would not be. */
    private const val TAG = "NavA11yFeed"
    /** Past the reader's own 900 ms spacing, so the confirming screenshot is not refused. */
    private const val CONFIRMATION_DELAY_MS = 1_100L
    /** Inside it Waze counts down in small steps: a rise above [APPROACH_JITTER_METERS] means the
     *  held turn was passed and the next one is close (a 75 m tolerance carried a passed left
     *  arrow onto a right turn 60-90 m later). */
    private const val APPROACH_METERS = 100
    private const val APPROACH_JITTER_METERS = 40
    /** The bare frames name a ring this close (HudPushLoop). */
    private const val RING_EXIT_METERS = 300
    private const val NO_ROUTE_CONFIRM_MS = 4_000L
    /** Route-free reads further apart than this start a new sequence. */
    private const val NO_ROUTE_MAX_GAP_MS = 30_000L

    private val filter = VisualManeuverFilter()
    private var filterEpoch = -1L
    private var confirmationEpoch = -1L
    private val handlerDelegate = lazy { Handler(Looper.getMainLooper()) }
    private val handler by handlerDelegate
    /** When a Waze read last fed or kept the route: a route refreshed later is not Waze's. */
    @Volatile private var lastFedMs = 0L
    @Volatile private var noRouteSinceMs = 0L
    @Volatile private var noRouteLastMs = 0L

    /** A second screenshot is all the filter needs to confirm a pending direction. */
    private val confirmation = Runnable {
        if (!NavA11yFeed.enabled || NavGuidanceHub.snapshot().visualEpoch != confirmationEpoch) return@Runnable
        val service = SteeringWheelKeyService.instance ?: return@Runnable
        val root = runCatching { service.findNavigatorRoot(preferWaze = true) }.getOrNull() ?: return@Runnable
        try {
            if (isWaze(root)) requestIcon(service, root)
        } finally {
            recycle(root)
        }
    }

    /** Before a guidance read of [root] enters the hub: an icon-read arrow held within
     *  [APPROACH_METERS] goes when the distance rose by more than [APPROACH_JITTER_METERS]; the
     *  icon then brings the next arrow. */
    fun beforeGuidance(root: AccessibilityNodeInfo, data: NavGuidance, nowMs: Long) {
        if (data.maneuverGaode > 0 || !isWaze(root)) return
        val s = NavGuidanceHub.snapshot(nowMs)
        if (s.maneuverSource != NavGuidanceHub.SOURCE_VISUAL || s.distanceMeters !in 1..APPROACH_METERS) return
        if (data.distanceMeters - s.distanceMeters > APPROACH_JITTER_METERS) {
            NavGuidanceHub.clearManeuverHint("distance rose by more than $APPROACH_JITTER_METERS m inside $APPROACH_METERS m")
        }
    }

    /** After a guidance read of [root] fed the hub: without a maneuver text, the icon is read; a
     *  ring the icon holds within [RING_EXIT_METERS] gets its exit number from the window's text. */
    fun afterGuidance(service: SteeringWheelKeyService, root: AccessibilityNodeInfo, data: NavGuidance, nowMs: Long) {
        if (!isWaze(root)) return
        lastFedMs = nowMs
        noRouteSinceMs = 0L
        if (data.maneuverGaode <= 0) requestIcon(service, root)
        val s = NavGuidanceHub.snapshot(nowMs)
        if (!s.waze || (s.maneuverGaode != NavManeuverCodes.GAODE_ROUNDABOUT_ENTER && s.maneuverGaode != NavManeuverCodes.GAODE_ROUNDABOUT_EXIT)) return
        if (s.distanceMeters !in 1..RING_EXIT_METERS) return
        val exit = WazeAccessibilityReader.roundaboutExit(root)
        if (exit > 0 && NavGuidanceHub.updateManeuverHint(exit, nowMs)) Log.i(TAG, "Waze roundabout exit gaode=$exit")
    }

    /** After a read of [root] without guidance: a route bar without text ([routeBar], kept alive by
     *  the feed) has its icon read; a window without the bar counts towards the route end. */
    fun afterNoGuidance(service: SteeringWheelKeyService, root: AccessibilityNodeInfo, routeBar: Boolean, nowMs: Long) {
        if (!isWaze(root)) return
        if (routeBar) {
            noRouteSinceMs = 0L
            lastFedMs = nowMs
            requestIcon(service, root)
            return
        }
        val s = NavGuidanceHub.snapshot(nowMs)
        if (!s.active || s.lastUpdateMs > lastFedMs) {
            noRouteSinceMs = 0L
            return
        }
        if (noRouteSinceMs < s.lastUpdateMs || nowMs - noRouteLastMs > NO_ROUTE_MAX_GAP_MS) noRouteSinceMs = nowMs
        noRouteLastMs = nowMs
        if (nowMs - noRouteSinceMs < NO_ROUTE_CONFIRM_MS) return
        NavGuidanceHub.endWithoutRoute(noRouteSinceMs, nowMs)
        noRouteSinceMs = 0L
    }

    /** One completed icon reading (screenshot worker thread); 0 = captured but not recognized. */
    internal fun onReading(reading: Int, nowMs: Long, epoch: Long) = synchronized(NavGuidanceHub) {
        val s = NavGuidanceHub.snapshot(nowMs)
        if (!s.waze || s.visualEpoch != epoch) return@synchronized
        if (filterEpoch != epoch) {
            filterEpoch = epoch
            filter.reset()
        }
        val shown = if (s.maneuverGaode in 25..34) NavManeuverCodes.GAODE_ROUNDABOUT_ENTER else s.maneuverGaode
        when (val decision = filter.onReading(reading, shown, nowMs)) {
            VisualManeuverFilter.Decision.Confirmed -> if (reading > 0) NavGuidanceHub.updateManeuverHint(reading, nowMs)
            VisualManeuverFilter.Decision.Pending -> scheduleConfirmation(epoch)
            is VisualManeuverFilter.Decision.Apply ->
                if (NavGuidanceHub.updateManeuverHint(decision.maneuverGaode, nowMs)) {
                    Log.i(TAG, "Waze visual maneuver gaode=${decision.maneuverGaode}")
                }
            VisualManeuverFilter.Decision.Clear -> NavGuidanceHub.clearManeuverHint("Waze icon no longer recognized")
        }
        Unit
    }

    /** NavA11yFeed switched on or off: no reading or route-end sequence outlives it. */
    fun reset() {
        filter.reset()
        filterEpoch = -1L
        confirmationEpoch = -1L
        lastFedMs = 0L
        noRouteSinceMs = 0L
        noRouteLastMs = 0L
        if (handlerDelegate.isInitialized()) handler.removeCallbacks(confirmation)
    }

    private fun requestIcon(service: SteeringWheelKeyService, root: AccessibilityNodeInfo) {
        val s = NavGuidanceHub.snapshot()
        if (!s.waze) return
        val epoch = s.visualEpoch
        WazeVisualManeuverReader.request(service, root) { reading ->
            if (NavA11yFeed.enabled) onReading(reading, System.currentTimeMillis(), epoch)
        }
    }

    private fun scheduleConfirmation(epoch: Long) {
        confirmationEpoch = epoch
        handler.removeCallbacks(confirmation)
        handler.postDelayed(confirmation, CONFIRMATION_DELAY_MS)
    }

    private fun isWaze(root: AccessibilityNodeInfo): Boolean =
        runCatching { root.packageName?.toString() }.getOrNull() in NavPackages.WAZE

    private fun recycle(node: AccessibilityNodeInfo) {
        @Suppress("DEPRECATION")
        runCatching { node.recycle() }
    }
}
