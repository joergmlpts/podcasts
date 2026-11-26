package org.joergmlpts.podcasts.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The window maths behind the scrolling audio strip in the player: which ten minutes of an episode
 * are on screen, and which second a tap on that strip points at.
 */
class AudioSegmentWindowTest {

    @Test
    fun theWindowIsTenMinutesWideInTheMiddleOfAnEpisode() {
        val window = scrollWindow(totalSeconds = 3600, positionSec = 1800)

        assertEquals(1500, window.startSecond)
        assertEquals(2100, window.endSecond)
        assertEquals(600, window.seconds)
    }

    @Test
    fun theWindowReachesBackFiveMinutesAndForwardFiveMinutes() {
        val window = scrollWindow(totalSeconds = 3600, positionSec = 1800)

        assertEquals(-SCROLL_HALF_WINDOW_SEC, window.startSecond - 1800)
        assertEquals(SCROLL_HALF_WINDOW_SEC, window.endSecond - 1800)
    }

    @Test
    fun theWindowStopsAtTheStartOfTheEpisodeInsteadOfShowingPadding() {
        val window = scrollWindow(totalSeconds = 3600, positionSec = 60)

        assertEquals(0, window.startSecond)
        assertEquals(600, window.endSecond)
    }

    @Test
    fun theWindowStopsAtTheEndOfTheEpisodeInsteadOfShowingPadding() {
        val window = scrollWindow(totalSeconds = 3600, positionSec = 3590)

        assertEquals(3000, window.startSecond)
        assertEquals(3600, window.endSecond)
    }

    @Test
    fun anEpisodeShorterThanTheWindowShowsWhole() {
        val window = scrollWindow(totalSeconds = 240, positionSec = 120)

        assertEquals(0, window.startSecond)
        assertEquals(240, window.endSecond)
    }

    @Test
    fun anUnanalysedEpisodeHasNoWindow() {
        assertEquals(SegmentWindow(0, 0), scrollWindow(totalSeconds = 0, positionSec = 0))
    }

    @Test
    fun thePlayheadIsAlwaysInsideTheWindow() {
        for (positionSec in listOf(0, 1, 299, 300, 1800, 3299, 3300, 3599)) {
            val window = scrollWindow(totalSeconds = 3600, positionSec = positionSec)
            assertEquals(
                "position $positionSec outside [${window.startSecond}, ${window.endSecond}]",
                true,
                (positionSec in window.startSecond..window.endSecond),
            )
        }
    }

    @Test
    fun aTapInTheMiddleOfTheStripIsTheMiddleOfTheWindow() {
        // A 300 px strip showing seconds 1500..2100.
        assertEquals(1800, secondAtTap(1500f, 600, 300f, 150f))
    }

    @Test
    fun aTapAtTheLeftEdgeIsTheFirstSecondOfTheWindow() {
        assertEquals(1500, secondAtTap(1500f, 600, 300f, 0f))
    }

    @Test
    fun aTapAtTheRightEdgeIsTheLastSecondOfTheWindow() {
        assertEquals(2099, secondAtTap(1500f, 600, 300f, 300f))
    }

    @Test
    fun aTapOffTheEndOfTheStripIsClampedIntoTheWindow() {
        assertEquals(1500, secondAtTap(1500f, 600, 300f, -40f))
        assertEquals(2099, secondAtTap(1500f, 600, 300f, 340f))
    }

    @Test
    fun aTapBeforeTheStripIsMeasuredIsIgnored() {
        assertEquals(1500, secondAtTap(1500f, 600, 0f, 120f))
        assertEquals(1500, secondAtTap(1500f, 0, 300f, 120f))
    }

    @Test
    fun tapsMapToTheAnimatedWindowOffsetRatherThanTheDestination() {
        // The window is heading for 1500 but is still showing 1400..2000.
        assertEquals(1700, secondAtTap(1400f, 600, 300f, 150f))
    }

    @Test
    fun theWindowEdgesAdvanceAsThePlayheadScrolls() {
        // The strip's end labels are these two seconds, so they slide with the strip rather than
        // sitting at a constant offset from the playhead for most of an episode.
        val first = scrollWindow(totalSeconds = 5158, positionSec = 600)
        val later = scrollWindow(totalSeconds = 5158, positionSec = 900)

        assertEquals(300, first.startSecond)
        assertEquals(900, first.endSecond)
        assertEquals(600, later.startSecond)
        assertEquals(1200, later.endSecond)
    }

    @Test
    fun theWindowStaysTenMinutesWideWhileTheAnalysisCatchesUp() {
        // A while-playing run has classified five minutes of an 85-minute episode; the window still
        // spans the episode, and the unclassified seconds are drawn as the pending band.
        val span = stripSpanSeconds(byteArrayOf(0, 0, 0, 0, 0), durationSec = 5158L)
        assertEquals(5158, span)
        assertEquals(600, scrollWindow(span, positionSec = 600).seconds)
    }

    @Test
    fun theSpanFallsBackToTheBitmapWhenTheEpisodeHasNoDuration() {
        // Five bytes hold twenty seconds.
        assertEquals(20, stripSpanSeconds(byteArrayOf(0, 0, 0, 0, 0), durationSec = 0L))
        assertEquals(0, stripSpanSeconds(byteArrayOf(), durationSec = 5158L))
    }

    @Test
    fun episodeTimesReadAsClocks() {
        assertEquals("0:00", formatEpisodeTime(0))
        assertEquals("0:05", formatEpisodeTime(5))
        assertEquals("5:00", formatEpisodeTime(300))
        assertEquals("15:00", formatEpisodeTime(900))
        assertEquals("59:59", formatEpisodeTime(3599))
    }

    @Test
    fun episodeTimesGainAnHourPrefixPastAnHourIn() {
        assertEquals("1:00:00", formatEpisodeTime(3600))
        assertEquals("1:25:58", formatEpisodeTime(5158))
    }
}
