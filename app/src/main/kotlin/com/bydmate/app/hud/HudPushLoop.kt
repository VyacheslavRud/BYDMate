package com.bydmate.app.hud

import android.util.Log
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import java.util.Calendar
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 300 ms push loop: NavGuidanceHub snapshot -> protobuf frame -> SOME/IP fireEvent.
 *  When guidance ends (hub goes inactive) exactly one clear frame wipes the HUD.
 *  [speedSignEnabled] gates the rendered speed-limit sign (f7) and is read every tick,
 *  so the settings toggle applies within one period without restarting the loop.
 *  A gateway that refuses the frame with rc=1 gets [BareFallback]'s frame instead. */
class HudPushLoop(
    private val sink: HudEventSink,
    private val speedSignEnabled: () -> Boolean = { true },
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
    /** Channel A broadcaster; null keeps all existing tests unchanged. */
    internal val amap: HudAmapBroadcaster? = null,
    /** Maneuver-change journal for the diagnostic dump; null = no journalling (tests). */
    private val maneuvers: HudManeuverJournal? = null,
    /** Frames without pictures for a gateway that refuses them; null = never (tests). */
    private val bareFallback: BareFallback? = null,
) {
    /** Sea Lion 07 CN (DiLink 5.0, 20250206): the gateway refuses any frame with a PNG in f7/f8
     *  (rc=1) and the glass draws only f28, f9 and f10. [roundaboutLabel] names a ring for f10, since
     *  no f28 value draws one there. [remembered]: this firmware took a bare twin before, so bare
     *  frames go from the first frame; [remember] is called when a bare twin is taken. */
    class BareFallback(
        val roundaboutLabel: (Int) -> String,
        val remembered: Boolean = false,
        val remember: () -> Unit = {},
    )

    companion object {
        private const val TAG = "HudPushLoop"
        const val PERIOD_MS = 300L
        private const val NO_MANEUVER = Int.MIN_VALUE
        /** The gateway's answer to a frame it refuses. */
        private const val RC_REFUSED = 1
        /** Personal turn threshold for Waze, also used by the bare firmware fallback. */
        private const val APPROACH_METERS = 100
        /** Waze names the roundabout in f10 in either frame format. */
        private const val ROUNDABOUT_LABEL_METERS = 300

        /** Project once, before choosing a wire format. Never fall back to the original turn PNG
         *  when the projected arrow is straight. A ring label is independent of the arrow threshold. */
        private fun approach(s: NavGuidanceHub.Snapshot, bareFallback: BareFallback?): NavGuidanceHub.Snapshot {
            if (!s.waze && bareFallback == null) return s
            val ring = s.maneuverGaode == NavManeuverCodes.GAODE_ROUNDABOUT_ENTER || s.maneuverGaode in 24..34
            val label = if (ring && s.distanceMeters in 1..ROUNDABOUT_LABEL_METERS) {
                bareFallback?.roundaboutLabel?.invoke(s.maneuverGaode)
            } else null
            val straight = s.distanceMeters !in 1..APPROACH_METERS
            if (!straight && label == null) return s
            return s.copy(
                maneuverGaode = if (straight) NavManeuverCodes.GAODE_STRAIGHT else s.maneuverGaode,
                maneuverPng = if (straight) null else s.maneuverPng,
                road = when {
                    label == null -> s.road
                    s.road.isEmpty() -> label
                    else -> "$label | ${s.road}"
                },
            )
        }
    }

    private var job: Job? = null
    private var counter = 0   // clear frames only; guidance frames carry the constant 2 in f2
    // Set once a refused frame's bare twin was taken, or from the start on a firmware that took one before.
    private var bareFrames = bareFallback?.remembered == true
    // Whether this tick's frame went out bare: the journal records what was sent.
    private var sentBare = false

    // Last journalled maneuver state; NO_MANEUVER means "nothing recorded yet in this guidance
    // session", so the first frame of a new session is always written.
    private var journalledGaode = NO_MANEUVER
    private var journalledSuppress = false
    private var journalledF28 = NO_MANEUVER
    // The road last classified and its script class (#269); null = nothing yet this guidance session.
    private var classifiedRoad: String? = null
    private var roadScript: String? = null

    /** §5 diagnostics, read by the settings dump via HudController.diag(). */
    @Volatile var framesSent: Long = 0L; private set
    @Volatile var lastFrameTs: Long = 0L; private set
    @Volatile var lastRc: Int = 0; private set
    @Volatile var nonZeroRcCount: Long = 0L; private set

    fun start(scope: CoroutineScope, periodMs: Long = PERIOD_MS) {
        if (job?.isActive == true) return
        job = scope.launch {
            var wasActive = false
            while (isActive) {
                wasActive = runCatching { tick(wasActive) }.getOrDefault(wasActive)
                delay(periodMs)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        amap?.onStop()
    }

    /** One tick; returns whether guidance was active (input for the next tick). */
    internal fun tick(wasActive: Boolean): Boolean = synchronized(sink) {
        val s = NavGuidanceHub.snapshot(nowMsProvider())
        if (!s.active) {
            if (wasActive) {
                sink.fireEvent(HudSomeIpBridge.TOPIC_NAVI, HudProtobufBuilder.buildClearFrame(counter++))
                Log.i(TAG, "guidance ended, clear frame sent")
            }
            amap?.onSnapshot(null)
            journalledGaode = NO_MANEUVER
            classifiedRoad = null
            roadScript = null
            return false
        }
        val projected = approach(s, bareFallback)
        val rc = send(if (s.waze) projected else s, projected)
        val sent = if (sentBare || s.waze) projected else s
        // Bare frames carry no camera takeover.
        val cameraActive = s.cameraAlert.isNotEmpty() && !sentBare
        framesSent++
        lastFrameTs = System.currentTimeMillis()
        val rcChanged = rc != lastRc
        lastRc = rc
        if (rc != 0) nonZeroRcCount++
        NavGuidanceHub.countFrame(rc)
        traceRoadScript(s.road)
        // Channel A was never validated with Waze: a Waze route is not broadcast.
        val waze = s.waze
        amap?.onSnapshot(s.takeUnless { waze })
        // A drive log alone must show whether frames leave the app and with which rc
        // (#198: the dump is often taken before the drive, so its counters read zero).
        // Logged on the first frame of a session, on every maneuver change and whenever
        // the rc flips; a stable maneuver with a stable rc stays silent.
        val f28 = if (cameraActive) 0 else HudProtobufBuilder.gaodeToF28(sent.maneuverGaode)
        val changed = s.maneuverGaode != journalledGaode || f28 != journalledF28
        if (!wasActive || changed || rcChanged) {
            Log.i(TAG, "frame gaode=${s.maneuverGaode} f28=$f28 bare=$sentBare dist=${s.distanceMeters}m rc=$rc sent=$framesSent" +
                " amap=${amap?.capable == true && !waze} src=${s.maneuverSource.ifEmpty { "none" }} raw=\"${s.maneuverRaw}\"")
        }
        journalManeuver(s, cameraActive, f28)
        true
    }

    /** The frame and its rc. With [bareFallback], a frame refused with rc=1 is sent again bare in
     *  the same tick; once the gateway takes it, only bare frames follow. Sets [sentBare]. */
    private fun send(s: NavGuidanceHub.Snapshot, projected: NavGuidanceHub.Snapshot): Int {
        val fb = bareFallback
        sentBare = fb != null && bareFrames
        if (fb != null && bareFrames) return sink.fireEvent(HudSomeIpBridge.TOPIC_NAVI, bareFrame(projected))
        val rc = sink.fireEvent(HudSomeIpBridge.TOPIC_NAVI, fullFrame(s))
        if (fb == null || rc != RC_REFUSED) return rc
        sentBare = true
        val bareRc = sink.fireEvent(HudSomeIpBridge.TOPIC_NAVI, bareFrame(projected))
        if (bareRc == 0) {
            bareFrames = true
            fb.remember()
            Log.w(TAG, "full frame refused rc=$rc, bare frame taken: bare frames from now on")
            Trace.event(TraceArea.HUD, "bare-frames", "rc" to rc)
        }
        return bareRc
    }

    private fun fullFrame(s: NavGuidanceHub.Snapshot): ByteArray {
        val signPng = if (speedSignEnabled() && s.speedLimit > 0) HudSpeedSign.render(s.speedLimit) else null
        // Camera takeover (donor LoopRunner): while a camera alert is active the icon
        // slot (f8) shows the camera, f9 counts down to the camera, and the reference
        // arrow (f28) is suppressed so the HUD doesn't draw a stale maneuver arrow.
        val cameraActive = s.cameraAlert.isNotEmpty()
        val baseIcon = HudIconLoader.iconFor(s.maneuverGaode) ?: s.maneuverPng
        return HudProtobufBuilder.buildFrameSafe(
            maneuverGaode = s.maneuverGaode,
            distanceMeters = if (cameraActive && s.cameraDistanceMeters > 0) s.cameraDistanceMeters else s.distanceMeters,
            road = runningLine(s),
            etaString = etaString(s.etaSeconds),
            totalDistMeters = s.totalDistMeters,
            speedLimit = s.speedLimit,
            maneuverIconPng = if (cameraActive) s.cameraIconPng ?: baseIcon else baseIcon,
            speedSignPng = signPng,
            suppressArrow = cameraActive,
        )
    }

    private fun bareFrame(s: NavGuidanceHub.Snapshot): ByteArray {
        return HudProtobufBuilder.buildFrameSafe(
            maneuverGaode = s.maneuverGaode,
            distanceMeters = s.distanceMeters,
            road = runningLine(s),
            etaString = null,
            totalDistMeters = 0,
            speedLimit = 0,
            maneuverIconPng = null,
            speedSignPng = null,
        )
    }

    /** Records what both channels carried, but only when the maneuver code or the
     *  arrow-suppression flag changed — the loop itself runs twice a second (#94). */
    private fun journalManeuver(s: NavGuidanceHub.Snapshot, suppressArrow: Boolean, f28: Int) {
        if (s.maneuverGaode == journalledGaode && suppressArrow == journalledSuppress && f28 == journalledF28) return
        journalledF28 = f28
        journalledGaode = s.maneuverGaode
        journalledSuppress = suppressArrow
        val journal = maneuvers ?: return
        val amapBroadcasting = amap?.capable == true && !s.waze
        journal.append(
            maneuverGaode = s.maneuverGaode,
            distanceMeters = s.distanceMeters,
            f28 = f28,
            amapIcon = if (amapBroadcasting) HudAmapBroadcaster.gaodeToAmapIcon(s.maneuverGaode) else null,
            roundaboutNum = if (amapBroadcasting && s.maneuverGaode in 25..34) s.maneuverGaode - 24 else null,
            suppressArrow = suppressArrow,
            source = s.maneuverSource,
            raw = s.maneuverRaw,
        )
    }

    /** The script class of the street the frame carries (f10 keeps the navigator's text, #269):
     *  classified when the street changes, traced when its class does. The running line's own
     *  suffix is ours and left out. */
    private fun traceRoadScript(road: String) {
        if (road == classifiedRoad) return
        classifiedRoad = road
        val script = HudRoadScript.classify(road)
        if (script == roadScript) return
        roadScript = script
        Trace.event(TraceArea.HUD, "road", "chan" to "someip", "script" to script, "len" to road.length)
    }

    /** Donor running line (f10): beyond 3 km to go, enrich the street with remaining
     *  time and wall-clock arrival: "<road> | ЧЧ:ММ мин | ЧЧ:ММ". */
    internal fun runningLine(s: NavGuidanceHub.Snapshot): String {
        if (s.totalDistMeters <= 3000 || s.etaSeconds <= 0 || s.road.isEmpty()) return s.road
        val etaTotalMin = s.etaSeconds / 60
        val remStr = String.format(Locale.US, "%02d:%02d", etaTotalMin / 60, etaTotalMin % 60)
        return "${s.road} | $remStr мин | ${etaString(s.etaSeconds)}"
    }

    /** Remaining seconds -> wall-clock arrival "HH:MM" (f26); null when unknown. */
    internal fun etaString(etaSeconds: Int): String? {
        if (etaSeconds <= 0) return null
        val cal = Calendar.getInstance().apply { timeInMillis = nowMsProvider() + etaSeconds * 1000L }
        return String.format(Locale.US, "%02d:%02d",
            cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
    }
}
