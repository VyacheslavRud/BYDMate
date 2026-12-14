package com.bydmate.app.media

import android.app.Notification
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceParser
import com.bydmate.app.navdata.WazeAccessibilityReader

/** Only fresh instruction posts. Replaying a notification after a reconnect could revive an old turn. */
internal object WazeNotification {
    private const val CHANNEL = "Waze Navigation Instructions"
    private val distance = Regex("""(?<![\d.,])(\d+(?:[.,]\d+)?\s*(?:km|км|m|м))(?![\p{L}\d])""", RegexOption.IGNORE_CASE)

    // A vendor-specific ongoing notification can also be a traffic alert ("on the right").
    private val instruction = Regex(
        """\b(?:turn|keep|bear|take|roundabout|u-turn|continue|odbočte|kruhovém|použijte|otočte|pokračujte|držte|поверните|держитесь|развернитесь|съезд|продолжайте)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun read(n: Notification, resolver: (Int) -> String?): NavGuidance? {
        val standard = n.category == Notification.CATEGORY_NAVIGATION || n.channelId == CHANNEL
        if (!standard && n.flags and Notification.FLAG_ONGOING_EVENT == 0) return null
        val lines = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT)
            .mapNotNull { n.extras?.getCharSequence(it)?.toString() }
        parse(lines, standard)?.let { return it }
        val views = NaviNotificationParser.views(n, resolver)
        return views.values.firstNotNullOfOrNull { actions ->
            parse(actions.filter { it.method == "setText" }.map { it.value }, standard)
        }
    }

    /** Avoid mixing a trip distance with a turn. Require an unambiguous maneuver and metric
     *  from one layout, without retaining its raw text (street, destination, coordinates). */
    internal fun parse(lines: List<String>, standard: Boolean = true): NavGuidance? {
        val text = lines.map { it.take(256).replace('\u00a0', ' ').replace('\u202f', ' ') }
        if (!standard && text.none(instruction::containsMatchIn)) return null
        val code = text.map { WazeAccessibilityReader.maneuverCode(it) }.filter { it > 0 }.distinct().singleOrNull()
            ?: return null
        val meters = text.flatMap { line -> distance.findAll(line).map { NavGuidanceParser.parseDistanceText(it.value) } }
            .distinct().singleOrNull()?.takeIf { it > 0 } ?: return null
        return NavGuidance(maneuverGaode = code, distanceMeters = meters, waze = true)
    }
}
