package org.joergmlpts.podcasts.ui.components

import org.joergmlpts.podcasts.data.ai.SECONDS_PER_BYTE

/**
 * Window maths for the scrolling audio strip in the player: which slice of an episode is on screen,
 * and which second a tap on that slice points at.
 *
 * Deliberately pure Kotlin - no Compose or Android types - so the maths is unit-testable and the
 * drawing code in [AudioSegmentScroller] stays a thin shell over it.
 */

/** How far the strip reaches on either side of the playhead: five minutes each way. */
const val SCROLL_HALF_WINDOW_SEC = 300

/** The seconds a strip shows, as the half-open range [startSecond, endSecond). */
data class SegmentWindow(val startSecond: Int, val endSecond: Int) {
    /** How many seconds the window covers. */
    val seconds: Int get() = endSecond - startSecond
}

/**
 * How many seconds of the episode the scrolling strip's window spans.
 *
 * The span follows the *episode*, not the analysis: a while-playing run that has only classified
 * the first minutes of a long episode must not squeeze the window narrower than ten minutes, nor
 * pin the playhead to an edge once it has scrolled past the classified stretch. Seconds nobody has
 * classified yet are drawn as the strip's faint pending band instead.
 *
 * Falls back to the packed bitmap's length when the episode does not know its own duration.
 */
fun stripSpanSeconds(segments: ByteArray, durationSec: Long): Int {
    if (segments.isEmpty()) return 0

    val packedSeconds = segments.size * SECONDS_PER_BYTE
    return if (durationSec > 0L) durationSec.toInt() else packedSeconds
}

/**
 * The window to show for a playhead at [positionSec].
 *
 * The window is [2 * halfWindowSec] seconds wide, never wider than the episode, and it is slid
 * back into range at the ends so the strip always shows real audio. The playhead therefore sits
 * in the middle for most of an episode and drifts towards an edge for the first and last
 * [halfWindowSec] seconds.
 */
fun scrollWindow(
    totalSeconds: Int,
    positionSec: Int,
    halfWindowSec: Int = SCROLL_HALF_WINDOW_SEC,
): SegmentWindow {
    if (totalSeconds <= 0) return SegmentWindow(startSecond = 0, endSecond = 0)

    val width = minOf(halfWindowSec * 2, totalSeconds)
    val start = (positionSec - halfWindowSec).coerceIn(0, totalSeconds - width)
    return SegmentWindow(startSecond = start, endSecond = start + width)
}

/**
 * The episode second a tap [tapXPx] across a [stripWidthPx] wide strip lands on.
 *
 * [windowStartSecond] is the *animated* window offset rather than the window's destination, so a
 * tap maps to what the user sees at that moment rather than to where the strip is heading.
 */
fun secondAtTap(
    windowStartSecond: Float,
    windowSeconds: Int,
    stripWidthPx: Float,
    tapXPx: Float,
): Int {
    if (windowSeconds <= 0 || stripWidthPx <= 0f) return windowStartSecond.toInt()

    val fraction = (tapXPx / stripWidthPx).coerceIn(0f, 1f)
    val second = (windowStartSecond + fraction * windowSeconds).toInt()
    val lastSecond = (windowStartSecond + windowSeconds - 1).toInt()
    return second.coerceIn(windowStartSecond.toInt(), lastSecond)
}

/**
 * The episode clock [second] seconds in: "m:ss", or "h:mm:ss" once the episode passes an hour.
 * Used as the label at each end of the scrolling strip, so the two ends name the stretch of the
 * episode on screen and advance with it as the strip slides.
 *
 * Deliberately not an offset from the playhead: the window is centred on the playhead for most of
 * an episode, so a signed offset would read "-5:00"/"+5:00" forever and never tell the listener
 * where in the episode they are.
 */
fun formatEpisodeTime(second: Int): String {
    val clamped = if (second < 0) 0 else second
    val hours = clamped / 3600
    val minutes = (clamped % 3600) / 60
    val seconds = clamped % 60
    return if (hours > 0) {
        "$hours:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
    } else {
        "$minutes:${seconds.toString().padStart(2, '0')}"
    }
}
