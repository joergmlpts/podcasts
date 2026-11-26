package org.joergmlpts.podcasts.data.ai

/**
 * Per-second speech/music flags for one episode, packed into a byte array.
 *
 * The classifier decides for **every second** of an episode with a two-bit code:
 * `00` neither speech nor music, `01` speech, `10` music, `11` both. Four seconds share one byte,
 * the earliest second sitting in the least significant bits, so a 20-minute episode is 300 bytes.
 * The array is stored on the episode row as a BLOB (`EpisodeEntity.audioSegments`); there is no
 * whole-episode category label any more.
 */

/** A YAMNet label counts as "present in this second" above this probability. */
const val CLASS_PRESENCE_THRESHOLD = 0.35f

/** Bit 0 of a second's code: that second contains speech. */
const val SPEECH_BIT = 0b01

/** Bit 1 of a second's code: that second contains music. */
const val MUSIC_BIT = 0b10

/** How many seconds' codes fit in one byte. */
const val SECONDS_PER_BYTE = 4

/** Bits each second needs, i.e. how far a second's code is shifted inside its byte. */
private const val BITS_PER_SECOND = 2

/** The two-bit code of one second: 0, [SPEECH_BIT], [MUSIC_BIT], or both bits set. */
typealias SecondCode = Int

/** Outcome of one episode analysis: the packed bitmap and how much of it is real audio. */
data class AudioSegmentResult(
    val segments: ByteArray,
    val secondsAnalyzed: Int,
) {
    // A data class compares ByteArray by reference, which would make two identical analyses unequal.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioSegmentResult) return false
        return (secondsAnalyzed == other.secondsAnalyzed) &&
            (segments.contentEquals(other.segments))
    }

    override fun hashCode(): Int {
        var result = segments.contentHashCode()
        result = 31 * result + secondsAnalyzed
        return result
    }
}

/** Outcome of an analysis attempt, including the two ways it can end without a result. */
sealed interface AnalysisOutcome {
    data class Success(val result: AudioSegmentResult) : AnalysisOutcome
    data class Cancelled(val secondsAnalyzed: Int) : AnalysisOutcome
    data class Failed(val message: String) : AnalysisOutcome
}

/** Reads one second's two-bit code out of a packed bitmap; 0 when the bitmap does not reach it. */
fun segmentCodeAt(segments: ByteArray, secondIndex: Int): Int {
    if (secondIndex < 0 || secondIndex >= segments.size * SECONDS_PER_BYTE) return 0
    val shift = (secondIndex % SECONDS_PER_BYTE) * BITS_PER_SECOND
    return (segments[secondIndex / SECONDS_PER_BYTE].toInt() shr shift) and 0b11
}

/** True when the second at [secondIndex] was flagged as speech. */
fun hasSpeech(segments: ByteArray, secondIndex: Int): Boolean =
    segmentCodeAt(segments, secondIndex) and SPEECH_BIT != 0

/** True when the second at [secondIndex] was flagged as music. */
fun hasMusic(segments: ByteArray, secondIndex: Int): Boolean =
    segmentCodeAt(segments, secondIndex) and MUSIC_BIT != 0

/** How many seconds of a packed bitmap carry speech, music, both, and neither. */
data class SegmentStats(
    val speechSeconds: Int,
    val musicSeconds: Int,
    val bothSeconds: Int,
    val neitherSeconds: Int,
)

/**
 * A half-open range of episode seconds, [startSecond, endSecond).
 *
 * Analysis does not have to walk an episode in order - while it plays, the stretch around the playhead
 * is worth looking at first - so every range carries its own start, and the seconds it produces are
 * labelled absolutely.
 */
data class SecondRange(val startSecond: Int, val endSecond: Int) {
    companion object {
        /** Sentinel end second meaning "run on to the end of the clip". */
        const val TO_END_OF_EPISODE = Int.MAX_VALUE

        /** The range from [startSecond] to the end of the clip. */
        fun toEnd(startSecond: Int): SecondRange = SecondRange(startSecond, TO_END_OF_EPISODE)
    }

    /** How many seconds the range covers, or the sentinel when it runs to the end of the clip. */
    val seconds: Int get() =
        if (endSecond >= TO_END_OF_EPISODE) TO_END_OF_EPISODE else endSecond - startSecond
}

/** One contiguous stretch of seconds that share a code, so a strip can be drawn as few rectangles. */
data class SegmentRun(val code: SecondCode, val startSecond: Int, val endSecond: Int) {
    /** How many seconds this stretch covers. */
    val seconds: Int get() = endSecond - startSecond
}

/**
 * Groups the seconds a bitmap covers into runs of equal codes.
 *
 * [seconds] may be shorter than the bitmap (e.g. an episode's duration) or longer (the trailing
 * padding bits read as `00`); either way the result covers exactly [seconds] seconds.
 */
fun segmentRuns(segments: ByteArray, seconds: Int = segments.size * SECONDS_PER_BYTE): List<SegmentRun> {
    if (seconds <= 0) return emptyList()

    val runs = ArrayList<SegmentRun>()
    var runStart = 0
    var runCode = segmentCodeAt(segments, 0)
    for (second in 1 until seconds) {
        val code = segmentCodeAt(segments, second)
        if (code != runCode) {
            runs.add(SegmentRun(code = runCode, startSecond = runStart, endSecond = second))
            runStart = second
            runCode = code
        }
    }
    runs.add(SegmentRun(code = runCode, startSecond = runStart, endSecond = seconds))
    return runs
}

/**
 * Folds model scores into a packed per-second bitmap.
 *
 * Pure Kotlin (no Android or LiteRT types) so the packing is easy to unit-test. Windows arrive in
 * audio order and each is attributed to the second it starts in. Marking the same second twice ORs
 * the codes together, so a second counts as speech if any window covering it was speech.
 */
class SegmentBitmapBuilder(
    private val speechIndices: IntArray,
    private val musicIndices: IntArray,
    private val presenceThreshold: Float = CLASS_PRESENCE_THRESHOLD,
) {
    private var data = ByteArray(0)
    private var lastMarkedSecond = -1

    /** Seconds the bitmap actually covers; the trailing bits of the last byte are padding. */
    val secondsAnalyzed: Int get() = lastMarkedSecond + 1

    /** Turns one window's per-class [scores] into a code for the second starting at [secondIndex]. */
    fun addWindow(scores: FloatArray, secondIndex: Int) {
        var code: SecondCode = 0
        if (highestScore(scores, speechIndices) >= presenceThreshold) code = code or SPEECH_BIT
        if (highestScore(scores, musicIndices) >= presenceThreshold) code = code or MUSIC_BIT
        mark(secondIndex, code)
    }

    /** Writes a second's [code], growing the byte array as later seconds arrive. */
    fun mark(secondIndex: Int, code: SecondCode) {
        require(secondIndex >= 0) { "secondIndex must not be negative" }

        val byteIndex = secondIndex / SECONDS_PER_BYTE
        if (byteIndex >= data.size) data = data.copyOf(byteIndex + 1)

        val shift = (secondIndex % SECONDS_PER_BYTE) * BITS_PER_SECOND
        data[byteIndex] = (data[byteIndex].toInt() or ((code and 0b11) shl shift)).toByte()

        if (secondIndex > lastMarkedSecond) lastMarkedSecond = secondIndex
    }

    /** The packed bitmap: one byte per [SECONDS_PER_BYTE] seconds. */
    fun build(): ByteArray = data.copyOf()

    /** Counts of speech/music/both/neither seconds among the marked seconds. */
    fun stats(): SegmentStats {
        var speech = 0
        var music = 0
        var both = 0
        var neither = 0
        for (second in 0 until secondsAnalyzed) {
            val code = segmentCodeAt(data, second)
            val hasSpeech = code and SPEECH_BIT != 0
            val hasMusic = code and MUSIC_BIT != 0
            when {
                hasSpeech && hasMusic -> both += 1
                hasSpeech -> speech += 1
                hasMusic -> music += 1
                else -> neither += 1
            }
        }
        return SegmentStats(
            speechSeconds = speech,
            musicSeconds = music,
            bothSeconds = both,
            neitherSeconds = neither,
        )
    }
}

private fun highestScore(scores: FloatArray, indices: IntArray): Float {
    var highest = 0f
    for (index in indices) {
        if (index in scores.indices) {
            val score = scores[index]
            if (score > highest) highest = score
        }
    }
    return highest
}
