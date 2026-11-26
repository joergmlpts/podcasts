package org.joergmlpts.podcasts.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * The two-bit-per-second packing: 00 neither, 01 speech, 10 music, 11 both, four seconds per byte
 * with the earliest second in the least significant bits.
 */
class AudioSegmentBitmapTest {

    private val speechIndices = intArrayOf(0, 2)
    private val musicIndices = intArrayOf(132, 211)

    private fun builder(
        speechIndices: IntArray = this.speechIndices,
        musicIndices: IntArray = this.musicIndices,
    ) = SegmentBitmapBuilder(speechIndices, musicIndices)

    private fun scores(speechScore: Float, musicScore: Float): FloatArray =
        FloatArray(300).also { it[0] = speechScore; it[2] = speechScore; it[132] = musicScore; it[211] = musicScore }

    @Test
    fun fourSecondsPackIntoOneByteLeastSignificantFirst() {
        val b = builder()
        b.mark(0, SPEECH_BIT)
        b.mark(1, MUSIC_BIT)
        b.mark(2, SPEECH_BIT or MUSIC_BIT)
        b.mark(3, 0)

        // 01 | 10 << 2 | 11 << 4 | 00 << 6 = 0b00_11_10_01
        assertArrayEquals(byteArrayOf(0b00111001.toByte()), b.build())
        assertEquals(4, b.secondsAnalyzed)
    }

    @Test
    fun theFifthSecondStartsTheNextByte() {
        val b = builder()
        b.mark(0, MUSIC_BIT)
        b.mark(4, SPEECH_BIT)

        assertArrayEquals(byteArrayOf(MUSIC_BIT.toByte(), SPEECH_BIT.toByte()), b.build())
        assertEquals(5, b.secondsAnalyzed)
    }

    @Test
    fun markingTheSameSecondTwiceOrsTheCodes() {
        val b = builder()
        b.mark(0, SPEECH_BIT)
        b.mark(0, MUSIC_BIT)

        assertEquals(SPEECH_BIT or MUSIC_BIT, segmentCodeAt(b.build(), 0))
    }

    @Test
    fun speechOnlyWindowCodesOne() {
        val b = builder()
        b.addWindow(scores(speechScore = 0.9f, musicScore = 0.05f), secondIndex = 0)

        assertEquals(SPEECH_BIT, segmentCodeAt(b.build(), 0))
        assertFalse(hasMusic(b.build(), 0))
        assertTrue(hasSpeech(b.build(), 0))
    }

    @Test
    fun musicOnlyWindowCodesTwo() {
        val b = builder()
        b.addWindow(scores(speechScore = 0.1f, musicScore = 0.8f), secondIndex = 0)

        assertEquals(MUSIC_BIT, segmentCodeAt(b.build(), 0))
        assertFalse(hasSpeech(b.build(), 0))
    }

    @Test
    fun bothAboveThresholdCodeThree() {
        val b = builder()
        b.addWindow(scores(speechScore = 0.9f, musicScore = 0.8f), secondIndex = 0)

        assertEquals(SPEECH_BIT or MUSIC_BIT, segmentCodeAt(b.build(), 0))
    }

    @Test
    fun neitherAboveThresholdCodesZero() {
        val b = builder()
        b.addWindow(scores(speechScore = 0.2f, musicScore = 0.3f), secondIndex = 0)

        assertEquals(0, segmentCodeAt(b.build(), 0))
    }

    @Test
    fun thresholdBoundaryCountsAsPresent() {
        val b = builder()
        b.addWindow(scores(speechScore = CLASS_PRESENCE_THRESHOLD, musicScore = CLASS_PRESENCE_THRESHOLD), secondIndex = 0)

        assertEquals(SPEECH_BIT or MUSIC_BIT, segmentCodeAt(b.build(), 0))
    }

    @Test
    fun highestScoreAcrossIndicesDecidesTheCode() {
        val b = builder()
        val weakSpeech = FloatArray(300).also { it[0] = 0.1f; it[2] = 0.9f }
        b.addWindow(weakSpeech, secondIndex = 0)

        assertTrue(hasSpeech(b.build(), 0))
    }

    @Test
    fun indicesOutsideTheScoreVectorAreIgnored() {
        val b = builder(speechIndices = intArrayOf(999), musicIndices = intArrayOf(132))
        b.addWindow(FloatArray(10), secondIndex = 0)

        assertEquals(0, segmentCodeAt(b.build(), 0))
    }

    @Test
    fun readHelpersOutOfRangeAreFalse() {
        val segments = byteArrayOf(SPEECH_BIT.toByte())

        assertEquals(0, segmentCodeAt(segments, 4))
        assertEquals(0, segmentCodeAt(segments, -1))
        assertFalse(hasSpeech(segments, 4))
        assertFalse(hasMusic(segments, 4))
    }

    @Test
    fun statsCountEachKindOfSecond() {
        val b = builder()
        b.addWindow(scores(0.9f, 0.05f), secondIndex = 0)
        b.addWindow(scores(0.1f, 0.9f), secondIndex = 1)
        b.addWindow(scores(0.9f, 0.9f), secondIndex = 2)
        b.addWindow(scores(0.1f, 0.1f), secondIndex = 3)

        val stats = b.stats()
        assertEquals(1, stats.speechSeconds)
        assertEquals(1, stats.musicSeconds)
        assertEquals(1, stats.bothSeconds)
        assertEquals(1, stats.neitherSeconds)
    }

    @Test
    fun buildReturnsACopyTheBuilderCannotChange() {
        val b = builder()
        b.mark(0, SPEECH_BIT)
        val first = b.build()

        b.mark(1, MUSIC_BIT)

        assertArrayEquals(byteArrayOf(SPEECH_BIT.toByte()), first)
        assertArrayEquals(byteArrayOf((SPEECH_BIT or (MUSIC_BIT shl 2)).toByte()), b.build())
    }

    @Test
    fun aSparseMarkDoesNotLeaveHolesUnpacked() {
        val b = builder()
        b.mark(7, SPEECH_BIT)

        assertEquals(2, b.build().size)
        assertEquals(SPEECH_BIT, segmentCodeAt(b.build(), 7))
        assertEquals(0, segmentCodeAt(b.build(), 6))
        assertEquals(8, b.secondsAnalyzed)
    }

    @Test
    fun negativeSecondIndexIsRejected() {
        val b = builder()

        assertTrue(runCatching { b.mark(-1, SPEECH_BIT) }.isFailure)
    }

    @Test
    fun twentyMinuteEpisodeIsThreeHundredBytes() {
        val b = builder()
        for (second in 0 until 20 * 60) b.mark(second, SPEECH_BIT)

        assertEquals(300, b.build().size)
        assertEquals(1200, b.secondsAnalyzed)
        assertTrue(b.build().all { it == 0b01010101.toByte() })
    }

    @Test
    fun runsMergeConsecutiveSecondsWithTheSameCode() {
        val b = builder()
        // music 0-4, speech 5-9, both 10-14, neither 15-19
        for (second in 0 until 20) {
            val code = when {
                second < 5 -> MUSIC_BIT
                second < 10 -> SPEECH_BIT
                second < 15 -> SPEECH_BIT or MUSIC_BIT
                else -> 0
            }
            b.mark(second, code)
        }

        val runs = segmentRuns(b.build(), seconds = 20)
        assertEquals(
            listOf(
                SegmentRun(code = MUSIC_BIT, startSecond = 0, endSecond = 5),
                SegmentRun(code = SPEECH_BIT, startSecond = 5, endSecond = 10),
                SegmentRun(code = SPEECH_BIT or MUSIC_BIT, startSecond = 10, endSecond = 15),
                SegmentRun(code = 0, startSecond = 15, endSecond = 20),
            ),
            runs,
        )
        assertEquals(20, runs.sumOf { it.seconds })
    }

    @Test
    fun oneUniformBitmapIsOneRun() {
        val b = builder()
        for (second in 0 until 12) b.mark(second, SPEECH_BIT)

        val runs = segmentRuns(b.build(), seconds = 12)
        assertEquals(1, runs.size)
        assertEquals(SPEECH_BIT, runs[0].code)
        assertEquals(0, runs[0].startSecond)
        assertEquals(12, runs[0].endSecond)
    }

    @Test
    fun runsCoverExactlyTheRequestedSeconds() {
        val b = builder()
        for (second in 0 until 8) b.mark(second, SPEECH_BIT)

        val shorter = segmentRuns(b.build(), seconds = 3)
        assertEquals(1, shorter.size)
        assertEquals(3, shorter[0].endSecond)

        // Longer than the bitmap: the padding reads as neither, so a second run appears.
        val longer = segmentRuns(b.build(), seconds = 16)
        assertEquals(2, longer.size)
        assertEquals(16, longer.sumOf { it.seconds })
        assertEquals(0, segmentCodeAt(b.build(), 15))
    }

    @Test
    fun emptyRequestHasNoRuns() {
        assertEquals(emptyList<SegmentRun>(), segmentRuns(byteArrayOf(), seconds = 0))
        assertEquals(emptyList<SegmentRun>(), segmentRuns(byteArrayOf(0x55), seconds = -1))
    }
}
