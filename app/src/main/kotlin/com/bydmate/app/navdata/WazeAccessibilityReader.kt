package com.bydmate.app.navdata

import android.view.accessibility.AccessibilityNodeInfo

/** Reads Waze's route bar from its a11y tree: distance, street and the remaining time and
 *  distance are text. On the Sea Lion 07 (Waze 4.105) the maneuver ids carry no value and the
 *  arrow is an image only, read by [WazeVisualManeuverReader]; a ring's exit number is looked for
 *  in the window's text ([roundaboutExit]). Values are parsed in memory and never logged; every
 *  found node is recycled, the root stays the caller's. */
@Suppress("TooManyFunctions") // the read, the window score and their small node helpers
object WazeAccessibilityReader {
    private val COMPOSE_TEST_TAG = Regex("^[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+$")
    private val MANEUVER_IDS = listOf(
        "navBarDirectionText", "navBarInstructionText", "navBarInstruction", "instructionView", "navBarDirection",
    )
    private const val DISTANCE_ID = "navBarDistance"
    /** The street after the maneuver; the toward line is only where the road leads. */
    private const val STREET_ID = "navBarStreetLine"
    private const val TOWARD_STREET_ID = "navBarTowardStreetLine"
    private val REMAINING_DISTANCE_IDS = listOf(
        "minimizedEtaBarDistanceToDestination", "minimizedEtaBarOfflineDistanceToDestination",
        "etaBarDistanceToDestination", "lblDistanceToDestination",
    )
    private val REMAINING_TIME_IDS = listOf(
        "minimizedEtaBarTimeToDestination", "etaBarTimeToDestination", "lblTimeToDestination",
    )
    /** A visible node with one of these ids means the route bar is on screen, text or not. */
    private val routeAnchorSuffixes = listOf(
        "navBarDistance", "navBarStreetLine", "navBarDirectionText", "navBarInstructionText",
        "navBarInstruction", "instructionView", "navBarDirection",
    )
    private val ETA_HR_MIN = Regex(
        """(?<![-+\d])(\d+)\s*(?:ч|h|hr|hrs|hour|hours)\s*(\d+)\s*(?:мин|min|mins|minute|minutes)(?!\p{L})""",
        RegexOption.IGNORE_CASE,
    )
    private val ETA_HR = Regex("""(?<![-+\d])(\d+)\s*(?:ч|h|hr|hrs|hour|hours)(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val ETA_MIN = Regex("""(?<![-+\d])(\d+)\s*(?:мин|min|mins|minute|minutes)(?!\p{L})""", RegexOption.IGNORE_CASE)
    private const val MAX_ETA_SECONDS = 30 * 24 * 60 * 60
    /** The fork's bound on a walk of the whole window. */
    private const val MAX_EXIT_SCAN_NODES = 256
    private val NUMBERED_EXIT = NavManeuverCodes.GAODE_ROUNDABOUT_EXIT + 1..NavManeuverCodes.GAODE_ROUNDABOUT_EXIT + 10

    private data class Fields(
        /** The first maneuver text that maps to a code, null when none does. */
        val maneuver: String?,
        val maneuverGaode: Int,
        val distance: String?,
        val street: String?,
        val streetIsNext: Boolean,
        val remainingDistance: String?,
        val remainingTime: String?,
    )

    /** Guidance when the bar shows a maneuver text, a distance or a street: the remaining time
     *  alone is also shown outside a route and starts nothing. */
    fun read(root: AccessibilityNodeInfo): NavA11yExtractor.ReadResult {
        val f = fields(root) ?: return NavA11yExtractor.ReadResult.NotNavigator
        if (f.maneuver == null && f.distance == null && f.street == null) return NavA11yExtractor.ReadResult.NoGuidance
        return NavA11yExtractor.ReadResult.Guidance(NavGuidance(
            maneuverGaode = f.maneuverGaode,
            distanceMeters = distanceMeters(f.distance),
            road = f.street.orEmpty(),
            etaSeconds = parseDurationSeconds(f.remainingTime),
            totalDistMeters = NavGuidanceParser.parseDistanceText(f.remainingDistance?.spaced()),
            maneuverRaw = if (f.maneuverGaode > 0) NavManeuverRaw.text("waze", f.maneuver) else "",
            // The toward line must never drop a held arrow as a changed next street (#294).
            roadIsNextStreet = f.streetIsNext,
            waze = true,
        ))
    }

    /** Rank of a Waze window for SteeringWheelKeyService.findNavigatorRoot: a full route bar wins
     *  over a minimized shell or a stale window; 0 = no route bar at all. */
    fun score(root: AccessibilityNodeInfo): Int = guidanceScore(fields(root), hasRouteAnchor(root))

    private fun guidanceScore(fields: Fields?, hasAnchor: Boolean): Int {
        var score = if (hasAnchor) 1 else 0
        if (fields == null) return score
        if (fields.maneuverGaode > 0) score += 45 // the fork's 40 for a maneuver text and 5 for a known one
        if (fields.distance != null) score += 30
        if (fields.street != null) score += 20
        if (fields.remainingDistance != null) score += 6
        if (fields.remainingTime != null) score += 6
        return score
    }

    /** A ring's numbered exit as 24+N (25..34) from the first visible text in the window that names
     *  one («2-й съезд», «take the 2nd exit»), as the fork's window scan read it; 0 without one.
     *  The icon's pixels show the ring, not its number. At most [MAX_EXIT_SCAN_NODES] nodes. */
    fun roundaboutExit(root: AccessibilityNodeInfo): Int {
        if (wazePackage(root) == null) return 0
        var visited = 0
        fun visit(node: AccessibilityNodeInfo): Int {
            if (visited++ >= MAX_EXIT_SCAN_NODES || !runCatching { node.isVisibleToUser }.getOrDefault(false)) return 0
            val values = listOf(runCatching { node.text }.getOrNull(), runCatching { node.contentDescription }.getOrNull())
            values.firstNotNullOfOrNull { exitCode(it?.toString()) }?.let { return it }
            val childCount = runCatching { node.childCount }.getOrDefault(0)
            for (index in 0 until childCount) {
                if (visited >= MAX_EXIT_SCAN_NODES) return 0
                val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
                try {
                    visit(child).takeIf { it > 0 }?.let { return it }
                } finally {
                    recycle(child)
                }
            }
            return 0
        }
        return visit(root)
    }

    internal fun exitCode(text: String?): Int? {
        val value = text?.spaced() ?: return null
        if (!EXIT_WORD.containsMatchIn(value)) return null
        return maneuverCode(value).takeIf { it in NUMBERED_EXIT }
    }

    private val EXIT_WORD = Regex("съезд|exit|výjezd|sjezd", RegexOption.IGNORE_CASE)
    private val CZECH_EXIT = Regex(
        """(?<![\p{L}\d])(?:(\d+)\.\s*|(první|druhý|třetí|čtvrtý|pátý|šestý|sedmý|osmý|devátý|desátý)m?\s+)(?:výjezd|sjezd)(?:em|u)?\b""",
    )
    private val CZECH_ORDINALS = listOf("první", "druhý", "třetí", "čtvrtý", "pátý", "šestý", "sedmý", "osmý", "devátý", "desátý")
    private val CZECH_RING = Regex("""\bkruhov(?:ý|ém|ého|ým)\s+objezd(?:u|em)?\b|\bkruháč(?:i|e)?\b""")
    private val CZECH_TURN = Regex("""\b(vlevo|doleva|vpravo|doprava|rovně|otočte se)\b""")

    internal fun maneuverCode(text: String): Int {
        val lower = text.spaced().lowercase()
        if ("съезд" in lower) NavManeuverCodes.russianExit(lower)?.let { return it }
        CZECH_EXIT.find(lower)?.let {
            val number = it.groupValues[1].toIntOrNull() ?: (CZECH_ORDINALS.indexOf(it.groupValues[2]) + 1)
            return NavManeuverCodes.GAODE_ROUNDABOUT_EXIT + (number.takeIf { n -> n in 1..10 } ?: 0)
        }
        if (CZECH_RING.containsMatchIn(lower)) return NavManeuverCodes.GAODE_ROUNDABOUT_ENTER
        return when (CZECH_TURN.find(lower)?.value) {
            "vlevo", "doleva" -> NavManeuverCodes.GAODE_LEFT
            "vpravo", "doprava" -> NavManeuverCodes.GAODE_RIGHT
            "rovně" -> NavManeuverCodes.GAODE_STRAIGHT
            "otočte se" -> NavManeuverCodes.GAODE_UTURN
            else -> NavManeuverCodes.fromA11yDescription(lower)
        }
    }

    fun hasRouteAnchor(root: AccessibilityNodeInfo): Boolean {
        val pkg = wazePackage(root) ?: return false
        for (suffix in routeAnchorSuffixes) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByViewId("$pkg:id/$suffix") }.getOrNull() ?: continue
            val found = nodes.any { runCatching { it.isVisibleToUser }.getOrDefault(false) }
            nodes.forEach(::recycle)
            if (found) return true
        }
        return false
    }

    private fun fields(root: AccessibilityNodeInfo): Fields? {
        val pkg = wazePackage(root) ?: return null
        val (maneuver, gaode) = maneuverText(root, pkg)
        val street = firstValue(root, "$pkg:id/$STREET_ID")
        return Fields(
            maneuver = maneuver,
            maneuverGaode = gaode,
            distance = firstValue(root, "$pkg:id/$DISTANCE_ID"),
            street = street ?: firstValue(root, "$pkg:id/$TOWARD_STREET_ID"),
            streetIsNext = street != null,
            remainingDistance = REMAINING_DISTANCE_IDS.firstNotNullOfOrNull { firstValue(root, "$pkg:id/$it") },
            remainingTime = REMAINING_TIME_IDS.firstNotNullOfOrNull { firstValue(root, "$pkg:id/$it") },
        )
    }

    private fun wazePackage(root: AccessibilityNodeInfo): String? =
        runCatching { root.packageName?.toString() }.getOrNull()?.takeIf { it in NavPackages.WAZE }

    /** The first visible value across the maneuver ids that maps to a code; (null, 0) otherwise. */
    private fun maneuverText(root: AccessibilityNodeInfo, pkg: String): Pair<String?, Int> {
        for (id in MANEUVER_IDS) {
            val value = firstValue(root, "$pkg:id/$id") { maneuverCode(it) > 0 } ?: continue
            return value to maneuverCode(value)
        }
        return null to 0
    }

    /** The first visible value among the nodes carrying [viewId] that [accept] takes. */
    private fun firstValue(root: AccessibilityNodeInfo, viewId: String, accept: (String) -> Boolean = { true }): String? {
        val nodes = runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull() ?: return null
        var found: String? = null
        for (node in nodes) {
            if (found == null) found = runCatching { nodeValue(node, depth = 2) }.getOrNull()?.takeIf(accept)
            recycle(node)
        }
        return found
    }

    /** Text, then a useful contentDescription, of [node] or of a child down to [depth]. */
    private fun nodeValue(node: AccessibilityNodeInfo, depth: Int): String? {
        if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) return null
        runCatching { node.text?.toString()?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        runCatching { node.contentDescription?.toString()?.trim() }.getOrNull()?.takeIf(::isUsefulDescription)
            ?.let { return it }
        if (depth <= 0) return null
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        for (index in 0 until childCount) {
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            try {
                nodeValue(child, depth - 1)?.let { return it }
            } finally {
                recycle(child)
            }
        }
        return null
    }

    /** A Compose test tag (LEFT_PANEL) is no value unless it names a maneuver; LEFT and BRNO are. */
    private fun isUsefulDescription(value: String): Boolean =
        value.isNotEmpty() && (!COMPOSE_TEST_TAG.matches(value) || maneuverCode(value) != 0)

    /** "300 m" / "1,2 km"; a bare number is metres, as Waze shows it. */
    private fun distanceMeters(text: String?): Int {
        val s = text?.spaced()?.trim() ?: return 0
        return NavGuidanceParser.parseDistanceText(s).takeIf { it > 0 } ?: s.toIntOrNull()?.takeIf { it > 0 } ?: 0
    }

    /** "1 h 5 min" / "25 мин" -> seconds; a clock time such as "18:45" gives 0. */
    private fun parseDurationSeconds(text: String?): Int {
        val s = text?.spaced() ?: return 0
        ETA_HR_MIN.find(s)?.let {
            val hours = it.groupValues[1].toLongOrNull() ?: return 0
            val minutes = it.groupValues[2].toLongOrNull() ?: return 0
            if (hours > MAX_ETA_SECONDS / 3600L || minutes > MAX_ETA_SECONDS / 60L) return 0
            return plausibleEtaSeconds(hours * 3600L + minutes * 60L)
        }
        ETA_HR.find(s)?.let {
            val hours = it.groupValues[1].toLongOrNull() ?: return 0
            if (hours > MAX_ETA_SECONDS / 3600L) return 0
            return plausibleEtaSeconds(hours * 3600L)
        }
        ETA_MIN.find(s)?.let {
            val minutes = it.groupValues[1].toLongOrNull() ?: return 0
            if (minutes > MAX_ETA_SECONDS / 60L) return 0
            return plausibleEtaSeconds(minutes * 60L)
        }
        return 0
    }

    /** No-break spaces as plain ones: the parsers' \s does not match them. */
    private fun String.spaced(): String = replace('\u00A0', ' ').replace('\u202F', ' ')

    private fun plausibleEtaSeconds(seconds: Long): Int = seconds.takeIf { it in 1..MAX_ETA_SECONDS.toLong() }?.toInt() ?: 0

    private fun recycle(node: AccessibilityNodeInfo) {
        @Suppress("DEPRECATION")
        runCatching { node.recycle() }
    }
}
