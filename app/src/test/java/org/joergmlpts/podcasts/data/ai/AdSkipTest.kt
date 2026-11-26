package org.joergmlpts.podcasts.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The Skip Ads rule: any music in the next five minutes shows the button, and pressing it lands just
 * past the last music second in that window.
 *
 * The same scan serves the middle of an episode and its tail - the detector never looks at how much of
 * the episode is left - so the tail cases below are ordinary cases with a short window.
 *
 * The window is also clamped to what has actually been classified, which is what lets a break show up
 * during a while-playing analysis; the coverage cases below are that half of the rule.
 */
class AdSkipTest {

    private val speech = SPEECH_BIT
    private val music = MUSIC_BIT
    private val speechAndMusic = SPEECH_BIT or MUSIC_BIT
    private val neither = 0

    private val fullyCovered = listOf(SecondRange(0, SecondRange.TO_END_OF_EPISODE))

    /** Consecutive runs of seconds, e.g. `speech to 600, music to 60, speech to 2400`. */
    private fun bitmap(runs: List<Pair<Int, Int>>): ByteArray {
        val builder = SegmentBitmapBuilder(intArrayOf(0), intArrayOf(1))
        var second = 0
        for ((code, seconds) in runs) {
            for (offset in 0 until seconds) builder.mark(second + offset, code)
            second += seconds
        }
        return builder.build()
    }

    private fun skip(
        segments: ByteArray,
        positionSec: Int,
        durationSec: Int,
        covered: List<SecondRange> = fullyCovered,
    ) = findAdSkip(segments, positionSec, durationSec, covered)

    @Test
    fun aBreakInTheWindowIsSkippedPast() {
        val segments = bitmap(listOf(speech to 600, music to 60, speech to 2400))

        assertEquals(
            AdSkip.AdBreakAhead(resumeSecond = 660),
            skip(segments, positionSec = 500, durationSec = 3060),
        )
    }

    @Test
    fun speechUnderMusicCountsAsMusic() {
        val segments = bitmap(listOf(speech to 600, speechAndMusic to 60, speech to 2400))

        assertEquals(
            AdSkip.AdBreakAhead(resumeSecond = 660),
            skip(segments, positionSec = 500, durationSec = 3060),
        )
    }

    @Test
    fun speechAloneIsNotMusicAndOffersNothing() {
        val segments = bitmap(listOf(speech to 600, speech to 60, speech to 2400))

        assertNull(skip(segments, positionSec = 500, durationSec = 3060))
    }

    @Test
    fun silenceIsNotMusicEither() {
        val segments = bitmap(listOf(speech to 600, music to 60, neither to 2400))

        assertEquals(
            AdSkip.AdBreakAhead(resumeSecond = 660),
            skip(segments, positionSec = 500, durationSec = 3060),
        )
    }

    @Test
    fun severalBreaksInTheWindowAreClearedInOneJump() {
        // Two breaks with only 30 s of show between them: the window's last music second is in the
        // second break, so the jump lands past both rather than stopping between them.
        val segments =
            bitmap(listOf(speech to 600, music to 60, speech to 30, music to 60, speech to 2400))

        assertEquals(
            AdSkip.AdBreakAhead(resumeSecond = 750),
            skip(segments, positionSec = 500, durationSec = 3150),
        )
    }

    @Test
    fun musicStartingBeyondTheWindowIsIgnored() {
        val segments = bitmap(listOf(speech to 900, music to 60, speech to 2400))

        assertNull(skip(segments, positionSec = 500, durationSec = 3060))
    }

    @Test
    fun aBreakReachingPastTheWindowEdgeStillLandsOnThatEdge() {
        // Music runs 780..819 but the window stops at 800, so the last music second the scan can see
        // is 799 and the jump lands on 800 - the window never looks further ahead.
        val segments = bitmap(listOf(speech to 780, music to 40, speech to 2780))

        assertEquals(
            AdSkip.AdBreakAhead(resumeSecond = 800),
            skip(segments, positionSec = 500, durationSec = 3600),
        )
    }

    @Test
    fun aListenerAlreadyInsideTheMusicJumpsPastIt() {
        val segments = bitmap(listOf(speech to 500, music to 200, speech to 2900))

        assertEquals(
            AdSkip.AdBreakAhead(resumeSecond = 700),
            skip(segments, positionSec = 550, durationSec = 3600),
        )
    }

    @Test
    fun musicThatRunsToTheEndOfTheEpisodeEndsThePlayer() {
        val segments = bitmap(listOf(speech to 3500, music to 100))

        assertEquals(
            AdSkip.EndEpisode,
            skip(segments, positionSec = 3400, durationSec = 3600),
        )
    }

    @Test
    fun theLastFiveMinutesAreNoDifferentFromTheMiddle() {
        val segments = bitmap(listOf(speech to 3300, music to 60, speech to 240))

        assertEquals(
            AdSkip.AdBreakAhead(resumeSecond = 3360),
            skip(segments, positionSec = 3200, durationSec = 3600),
        )
    }

    @Test
    fun anEpisodeThatEndsWithoutMusicOffersNothing() {
        val segments = bitmap(listOf(speech to 3600))

        assertNull(skip(segments, positionSec = 3400, durationSec = 3600))
    }

    @Test
    fun aKnownBreakIsOfferedBeforeTheWholeWindowIsClassified() {
        // A while-playing run has classified 0..700 of a 3060 s episode. The break at 600 s is known, so
        // it is on offer even though the five minute window would run to 800 s - waiting for that is what
        // hid the button for the first minutes of an episode played for the first time.
        val segments = bitmap(listOf(speech to 600, music to 60, speech to 2400))

        assertEquals(
            AdSkip.AdBreakAhead(resumeSecond = 660),
            skip(
                segments,
                positionSec = 500,
                durationSec = 3060,
                covered = listOf(SecondRange(0, 700)),
            ),
        )
    }

    @Test
    fun consecutivePassRangesAreReadAsOneClassifiedStretch() {
        // The passes of a while-playing run meet at 500 s, so the listener at 400 s can see through 860 s
        // even though no single range spans the window.
        val segments = bitmap(listOf(speech to 600, music to 60, speech to 2400))
        val twoPasses = listOf(SecondRange(0, 500), SecondRange(500, 860))

        assertEquals(
            AdSkip.AdBreakAhead(resumeSecond = 660),
            skip(segments, positionSec = 400, durationSec = 3060, covered = twoPasses),
        )
    }

    @Test
    fun theScanStopsAtAGapInTheCoverage() {
        // Knowledge stops at 500 s and does not resume at 520 s: the break beyond the gap is unread, and
        // unclassified seconds would otherwise read as music-free audio the listener has reached.
        val segments = bitmap(listOf(speech to 600, music to 60, speech to 2400))
        val withGap = listOf(SecondRange(0, 500), SecondRange(520, 860))

        assertNull(
            skip(segments, positionSec = 400, durationSec = 3060, covered = withGap),
        )
    }

    @Test
    fun aPlayheadInUnclassifiedAudioOffersNothing() {
        // The listener rewound behind everything the run has classified, so nothing is known about where
        // they are.
        val segments = bitmap(listOf(speech to 600, music to 60, speech to 2400))

        assertNull(
            skip(
                segments,
                positionSec = 0,
                durationSec = 3060,
                covered = listOf(SecondRange(300, 900)),
            ),
        )
    }

    @Test
    fun aHalfClassifiedTailIsSkippedToTheEdgeOfKnowledgeNotEnded() {
        // Seconds nobody has classified read as code `00`, which is indistinguishable from real music-free
        // audio - so a half-analysed tail must not be called an outro. The music that is known is still
        // worth jumping over, up to where the classification stops.
        val segments = bitmap(listOf(speech to 3500, music to 100))

        assertEquals(
            AdSkip.AdBreakAhead(resumeSecond = 3550),
            skip(
                segments,
                positionSec = 3400,
                durationSec = 3600,
                covered = listOf(SecondRange(0, 3550)),
            ),
        )
    }

    @Test
    fun theLookaheadIsTunable() {
        val segments = bitmap(listOf(speech to 600, music to 60, speech to 2400))

        // A one-minute lookahead never reaches the break at 600 s.
        assertNull(
            findAdSkip(
                segments = segments,
                positionSec = 500,
                durationSec = 3060,
                covered = fullyCovered,
                lookaheadSec = 60,
            ),
        )
        // A nine-minute one does, and lands past the break rather than at the window's edge.
        assertEquals(
            AdSkip.AdBreakAhead(resumeSecond = 660),
            findAdSkip(
                segments = segments,
                positionSec = 500,
                durationSec = 3060,
                covered = fullyCovered,
                lookaheadSec = 540,
            ),
        )
    }

    @Test
    fun anUnanalysedOrFinishedEpisodeOffersNothing() {
        val segments = bitmap(listOf(speech to 600, music to 60, speech to 2400))

        assertNull(skip(byteArrayOf(), positionSec = 0, durationSec = 3060))
        assertNull(skip(segments, positionSec = 3060, durationSec = 3060))
        assertNull(skip(segments, positionSec = 9999, durationSec = 3060))
    }

    @Test
    fun theSpanFallsBackToTheBitmapWhenTheEpisodeHasNoDuration() {
        // 1200 seconds of bitmap, no duration from the feed: the music at 1100 s runs to the end of
        // what has been classified, so the jump would land off the end.
        val segments = bitmap(listOf(speech to 1100, music to 100))

        assertEquals(
            AdSkip.EndEpisode,
            skip(segments, positionSec = 1000, durationSec = 0),
        )
    }

    @Test
    fun aPlayheadAlreadyAtTheEndOfTheEpisodeOffersNothing() {
        val segments = bitmap(listOf(speech to 600, music to 60, speech to 2400))

        // The window would be empty, and there is no audio left to skip over.
        assertNull(
            skip(
                segments,
                positionSec = 3060,
                durationSec = 3060,
                covered = listOf(SecondRange(0, 3060)),
            ),
        )
    }
}
