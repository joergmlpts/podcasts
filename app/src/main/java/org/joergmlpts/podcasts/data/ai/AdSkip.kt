package org.joergmlpts.podcasts.data.ai

/**
 * Where the Skip Ads button will land, if it is worth showing at all.
 *
 * Deliberately pure Kotlin - no Compose, Media3 or Android types - so the rule is unit-testable over a
 * hand-built bitmap and the player stays a thin shell over it, the same way
 * `ui/components/AudioSegmentWindow.kt` is for the scrolling strip.
 *
 * There is one rule and one scan. It does not branch on how much of the episode is left: the end of an
 * episode is simply what the scan sees when the window runs off the end, which is why an outro needs no
 * special case.
 */

/** How far ahead of the playhead the detector looks for music: five minutes. */
const val AD_SKIP_LOOKAHEAD_SEC = 300

/**
 * What the Skip Ads button will do.
 *
 * [AdBreakAhead] jumps to the second just after the last music in the scanned window.
 * Landing past the *last* one is what clears a stretch containing several breaks in a single jump.
 *
 * [EndEpisode] ends playback: that last music second is the episode's last second, so there is nothing
 * after it to land on.
 */
sealed class AdSkip {
    /** Press → seek to [resumeSecond], just after the last music second in the scanned window. */
    data class AdBreakAhead(val resumeSecond: Int) : AdSkip()

    /** Press → end the player: the window's last music second is the episode's last second. */
    object EndEpisode : AdSkip()
}

/**
 * The skip available to a listener at [positionSec], or null when there is nothing to skip.
 *
 * The scan covers `[positionSec, scanEnd)`: the next [lookaheadSec] seconds, clamped to the end of the
 * episode and to the end of the classified stretch the playhead sits in. Any music in that window shows
 * the button; pressing it lands on the second after the last music second in it.
 *
 * The clamp to classified seconds is what lets a break show up during a while-playing analysis, before
 * the whole lookahead has been classified, without ever reading seconds nobody has looked at.
 *
 * Music means the `MUSIC_BIT` is set, i.e. code `10` (music) or `11` (speech + music). Everything else -
 * `01` speech and `00` neither - counts as music-free.
 */
fun findAdSkip(
    segments: ByteArray,
    positionSec: Int,
    durationSec: Int,
    covered: List<SecondRange> = listOf(SecondRange(0, SecondRange.TO_END_OF_EPISODE)),
    lookaheadSec: Int = AD_SKIP_LOOKAHEAD_SEC,
): AdSkip? {
    if (segments.isEmpty() || lookaheadSec <= 0) return null

    val episodeEndSec = episodeSpanSeconds(segments, durationSec)
    if (episodeEndSec <= 0) return null

    val position = positionSec.coerceIn(0, episodeEndSec)
    if (position >= episodeEndSec) return null

    val windowEnd = minOf(position + lookaheadSec, episodeEndSec)

    // Seconds nobody has classified read as code `00`, which is indistinguishable from real music-free
    // audio, so the scan may not walk into them. It does not have to wait for the whole lookahead, though:
    // a while-playing run classifies an episode in pass-sized ranges, and demanding that one range span
    // the full five minutes kept the button hidden for the first minutes of an episode whose break was
    // already coloured in on the strip. The scan stops at the end of the classified stretch the playhead
    // sits in, so a break that is known is offered as soon as it is known.
    val scanEnd = minOf(windowEnd, coveredReach(covered, position))
    if (scanEnd <= position) return null

    // The last music second in the scanned window. Walking the whole window rather than stopping at the
    // first hit is the point of the rule: the jump has to clear every break the window contains.
    var lastMusicSecond = -1
    var second = position
    while (second < scanEnd) {
        if (hasMusic(segments, second)) lastMusicSecond = second
        second += 1
    }
    if (lastMusicSecond < 0) return null

    val resumeSecond = lastMusicSecond + 1
    // The scan is clamped to the episode's end, so this is the only way the jump can land off it. A tail
    // nobody has classified stops the scan at the coverage edge first, which is what keeps a half-analysed
    // outro from being mistaken for an ending.
    return if (resumeSecond >= episodeEndSec) AdSkip.EndEpisode else AdSkip.AdBreakAhead(resumeSecond)
}

/**
 * How far ahead of [fromSec] the classification reaches: the end of the covered stretch the playhead sits
 * in, walking the ranges that butt together end to start and stopping at the first gap.
 *
 * A while-playing run publishes one range per pass, and consecutive passes meet, so the minutes ahead of
 * a listener can be classified by several of them together. A gap is where knowledge stops: seconds nobody
 * has classified read as code `00`, indistinguishable from real music-free audio, and scanning through one
 * would offer a jump into a break that has not been seen yet.
 *
 * [SecondRange.TO_END_OF_EPISODE] reads as "runs on for ever", which is how a stored bitmap - classified
 * all the way through - reaches past the end of the episode.
 */
private fun coveredReach(covered: List<SecondRange>, fromSec: Int): Int {
    var reach = fromSec

    while (true) {
        var extended = false
        for ((startSecond, endSecond) in covered) {
            val rangeEnd =
                if (endSecond >= SecondRange.TO_END_OF_EPISODE) Int.MAX_VALUE else endSecond
            if (reach in startSecond..<rangeEnd) {
                reach = rangeEnd
                extended = true
            }
        }
        if (!extended) return reach
    }
}

/**
 * How many seconds of the episode the bitmap can speak for.
 *
 * Follows the episode's own duration when the feed gave one, and falls back to the packed bitmap's length
 * otherwise - the same rule as `stripSpanSeconds`, so the strip and the skip button agree about where the
 * episode ends.
 */
private fun episodeSpanSeconds(segments: ByteArray, durationSec: Int): Int =
    if (durationSec > 0) durationSec else segments.size * SECONDS_PER_BYTE
