package org.joergmlpts.podcasts.data.ai

import android.content.Context
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.Environment
import org.joergmlpts.podcasts.data.local.EpisodeDao
import org.joergmlpts.podcasts.data.local.EpisodeEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * How far apart two analysis windows are, in audio time: one second.
 *
 * The bitmap needs a verdict per second, so the stride is 1 s and YAMNet's ~0.975 s window lands
 * inside second *k* for window *k*.
 *
 * This is one inference per second of audio, so an episode costs roughly its duration in windows.
 * Decoding dominates that budget, not inference: measured on a Pixel (API 29, software MP3 decoder,
 * little cluster only) one window took ~113 ms of wall time while inference took ~34 ms of it, i.e.
 * about 7.6 seconds of audio per second of wall time - a 20-minute episode in a few minutes rather
 * than an hour. Both figures were ~10x higher before the decode loop stopped blocking on every
 * MediaCodec poll. Analysis is manual, shows progress, and can be stopped.
 */
const val ANALYSIS_STRIDE_MS = 1_000L

/**
 * How far the while-playing analysis reaches on either side of the playhead in its first pass.
 *
 * Matches the player's scrolling strip, so the part of the episode the user is looking at is the
 * part that gets classified first.
 */
const val LIVE_ANALYSIS_HALF_WINDOW_SEC = 300

/** The width of the stretch a while-playing run classifies in one pass. */
const val LIVE_ANALYSIS_WINDOW_SEC = LIVE_ANALYSIS_HALF_WINDOW_SEC * 2

/** How long a run waits before asking the plan for more work, when there is none yet. */
private val LIVE_ANALYSIS_WAIT = 1.seconds

/** Re-publishes the partial bitmap this often, so the player's strip fills in as it is drawn. */
const val LIVE_ANALYSIS_PUBLISH_EVERY_SEC = 15

private const val TAG = "AudioAnalyzer"

/**
 * Windows in flight between the decoding thread and inference. Two keeps the decoder draining while a
 * window is being classified, and bounds memory to a handful of reusable buffers.
 */
private const val WINDOW_QUEUE_CAPACITY = 2

/** Every window buffer: the ones in flight plus the one being classified.
 *
 * The pool has one spare slot so handing a buffer back never has to wait.
 */
private const val WINDOW_BUFFER_COUNT = WINDOW_QUEUE_CAPACITY + 1

/**
 * How long either side of the pipeline waits before checking whether the analysis was cancelled.
 *
 * The queues block on condition variables, so this costs wakeups rather than spinning, and keeps
 * cancellation responsive without becoming the thing that paces the pipeline.
 */
private const val QUEUE_WAIT_MS = 50L

/**
 * Records a two-bit speech/music code for every second of an episode using the bundled YAMNet model.
 *
 * One single-thread dispatcher owns the model: creation, inference and closing all happen there and
 * never on the main thread. Decoding runs on its own thread and hands finished windows over, so
 * classifying a window never holds up the decoder. Walking a whole episode at one inference per
 * second is slow, so callers pass a progress callback and may cancel with [cancelAnalysis].
 */
class EpisodeAudioAnalyzer(
    private val context: Context,
    private val episodeDao: EpisodeDao,
    private val windowSource: AudioWindowSource = MediaCodecPcmWindowSource(context),
    private val labelsProvider: () -> YamnetLabels = { YamnetLabels.fromAsset(context) },
    private val modelProvider: (YamnetLabels) -> AudioModel = { labels -> loadYamNetModel(context, labels) },
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())

    private val runningJobs = ConcurrentHashMap<String, Deferred<AnalysisOutcome>>()
    private var labels: YamnetLabels? = null
    private var model: AudioModel? = null

    /** Name of the accelerator the loaded model runs on, for diagnostics. */
    val activeAcceleratorName: String? get() = model?.acceleratorName

    /** True while an analysis for [episodeId] is still running, from either entry point. */
    fun isAnalysing(episodeId: String): Boolean = runningJobs.containsKey(episodeId)

    /**
     * Decodes the whole episode, records one two-bit code per second, and stores the packed bitmap
     * on the episode. Never throws: failures come back as [AnalysisOutcome.Failed].
     */
    suspend fun analyze(episode: EpisodeEntity, onProgress: (Int) -> Unit): AnalysisOutcome {
        var pending = true
        val deferred = startRun(
            episode = episode,
            nextRange = {
                val range =
                    if (pending) SecondRange(0, SecondRange.TO_END_OF_EPISODE) else null
                pending = false
                range
            },
            onProgress = onProgress,
        )
        try {
            return deferred.await()
        } catch (e: CancellationException) {
            // The caller went away (screen closed); stop the decode rather than keep burning CPU.
            deferred.cancel()
            throw e
        }
    }

    /**
     * Analyses an episode *while it plays*, so the player's strip has something to draw seconds after
     * the play button rather than minutes after.
     *
     * A downloaded episode is already on disk, so the run covers the whole thing: the window around the
     * playhead first, then the rest. A streamed one follows the listener instead - it only classifies
     * audio the playhead is about to reach, one window at a time, so it never fetches more of the file
     * than the user is going to hear. [currentPositionSec] is what lets it keep up; the run waits rather
     * than running ahead.
     *
     * [onSegments] receives the packed bitmap plus the seconds it currently covers, every
     * [LIVE_ANALYSIS_PUBLISH_EVERY_SEC] seconds of work. The episode row is only written once the whole
     * thing is covered, so a partial - or stopped - run leaves nothing that would look finished.
     *
     * Returns the running job; it is a no-op for an episode that is already being analysed.
     */
    fun analyzeWhilePlaying(
        episode: EpisodeEntity,
        currentPositionSec: () -> Int,
        onSegments: (segments: ByteArray, covered: List<SecondRange>) -> Unit,
    ): Deferred<AnalysisOutcome>? {
        if (runningJobs.containsKey(episode.id)) return null
        val plan = LiveRangePlan(
            durationSec = episode.durationSec.toInt(),
            wholeEpisode = hasLocalAudio(episode),
        )
        return startRun(
            episode = episode,
            nextRange = { plan.nextRange(currentPositionSec()) },
            onSegments = onSegments,
        )
    }

    /** Stops an in-flight analysis for [episodeId]; the stored result is left untouched. */
    fun cancelAnalysis(episodeId: String) {
        runningJobs[episodeId]?.cancel()
    }

    /** Releases the model and its buffers on the owning thread. */
    fun close() {
        runningJobs.values.forEach { it.cancel() }
        val loaded = model
        model = null
        executor.submit { loaded?.close() }
        executor.shutdown()
    }

    /**
     * Starts one analysis run and registers it so [cancelAnalysis] and [isAnalysing] can find it.
     *
     * The entry is dropped when the run finishes, whichever way it finished, so an episode is never
     * left looking busy forever and cannot be analysed twice at once.
     */
    private fun startRun(
        episode: EpisodeEntity,
        nextRange: () -> SecondRange?,
        onProgress: (Int) -> Unit = {},
        onSegments: ((ByteArray, List<SecondRange>) -> Unit)? = null,
    ): Deferred<AnalysisOutcome> {
        val deferred = scope.async {
            try {
                runAnalysis(episode, nextRange, onProgress, onSegments)
            } finally {
                runningJobs.remove(episode.id)
            }
        }
        runningJobs[episode.id] = deferred
        // A short run on a fake source can be over before this thread registers it.
        if (deferred.isCompleted) runningJobs.remove(episode.id)
        return deferred
    }

    private suspend fun CoroutineScope.runAnalysis(
        episode: EpisodeEntity,
        nextRange: () -> SecondRange?,
        onProgress: (Int) -> Unit,
        onSegments: ((ByteArray, List<SecondRange>) -> Unit)?,
    ): AnalysisOutcome {
        // A streamed episode's copy is kept between passes, so stale ones are swept before starting.
        windowSource.evictStaleAudio()

        val audioUri = resolveAudioUri(episode)
            ?: return AnalysisOutcome.Failed("This episode has no audio to analyse")

        val loadedLabels = try {
            labels ?: labelsProvider().also { labels = it }
        } catch (e: Exception) {
            Log.e(TAG, "Could not read audio model labels", e)
            return AnalysisOutcome.Failed("Could not read the audio model's labels")
        }

        val loadedModel = try {
            model ?: modelProvider(loadedLabels).also { model = it }
        } catch (e: Exception) {
            Log.e(TAG, "Could not load the audio model", e)
            return AnalysisOutcome.Failed("Could not load the audio model: ${e.message ?: "unknown error"}")
        }

        val builder = SegmentBitmapBuilder(loadedLabels.speechIndices, loadedLabels.musicIndices)
        val strideSamples = ((ANALYSIS_STRIDE_MS * TARGET_SAMPLE_RATE) / 1000L).toInt()
        val analysisJob = coroutineContext[Job]
        val isCancelled = { analysisJob?.isActive != true }

        // Coverage grows one pass at a time; the player only draws seconds inside it.
        val covered = ArrayList<SecondRange>()
        var decodeFailure: Throwable? = null
        var coveredStartSec = -1
        var coveredEndSec = -1

        while (!isCancelled()) {
            val range = nextRange()
            if (range == null) {
                // Nothing worth classifying yet: the listener is still far from unclassified audio.
                if (isFullyCovered(episode, coveredStartSec, coveredEndSec)) break
                delay(LIVE_ANALYSIS_WAIT)
                continue
            }

            var passSeconds = 0
            decodeFailure = classifyRange(
                audioUri = audioUri,
                model = loadedModel,
                builder = builder,
                strideSamples = strideSamples,
                range = range,
                durationSec = durationSecOf(episode),
                onProgress = onProgress,
                isCancelled = isCancelled,
                onSecondAnalysed = { secondIndex ->
                    passSeconds += 1
                    if (onSegments != null &&
                        (passSeconds % LIVE_ANALYSIS_PUBLISH_EVERY_SEC) == 0
                    ) {
                        onSegments(
                            builder.build(),
                            covered + SecondRange(range.startSecond, secondIndex + 1),
                        )
                    }
                },
            )
            if (decodeFailure != null || isCancelled()) break

            covered.add(range)
            coveredStartSec =
                if (coveredStartSec < 0) range.startSecond
                else minOf(coveredStartSec, range.startSecond)
            coveredEndSec = maxOf(coveredEndSec, range.endSecond)
        }

        if (decodeFailure == null && !isCancelled() && onSegments != null) {
            onSegments(builder.build(), covered)
        }

        if (isCancelled()) return AnalysisOutcome.Cancelled(builder.secondsAnalyzed)

        decodeFailure?.let { failure ->
            if (failure is AudioDecodeException) {
                Log.w(TAG, "Audio analysis failed for ${episode.title}: ${failure.message}")
                return AnalysisOutcome.Failed(failure.message ?: "Could not analyse this audio")
            }
            Log.e(TAG, "Audio analysis failed for ${episode.title}", failure)
            return AnalysisOutcome.Failed("Could not analyse this audio")
        }

        val segments = builder.build()
        if (segments.isEmpty()) return AnalysisOutcome.Failed("No audio could be analysed")

        episodeDao.updateAudioSegments(episodeId = episode.id, segments = segments)

        val stats = builder.stats()
        Log.i(
            TAG,
            "Analysed ${episode.title}: ${builder.secondsAnalyzed} s in ${segments.size} bytes " +
                "(speech=${stats.speechSeconds}, music=${stats.musicSeconds}, " +
                "both=${stats.bothSeconds}, neither=${stats.neitherSeconds}, " +
                "accelerator=${loadedModel.acceleratorName})",
        )

        return AnalysisOutcome.Success(
            AudioSegmentResult(
                segments = segments,
                secondsAnalyzed = builder.secondsAnalyzed,
            ),
        )
    }

    /**
     * Decodes [range] on an IO thread and classifies each window on the model's thread, so inference
     * never holds up the decoder. Windows cross between them in pooled buffers, so a long episode
     * allocates nothing per window.
     *
     * The source emits windows in audio order starting at `range.startSecond`, which is what lets a
     * pass over the middle of an episode label its seconds absolutely.
     *
     * Returns the decode failure, or null when the pass finished.
     */
    private fun CoroutineScope.classifyRange(
        audioUri: String,
        model: AudioModel,
        builder: SegmentBitmapBuilder,
        strideSamples: Int,
        range: SecondRange,
        durationSec: Int,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean,
        onSecondAnalysed: (secondIndex: Int) -> Unit,
    ): Throwable? {
        val decoded = ArrayBlockingQueue<FloatArray>(WINDOW_QUEUE_CAPACITY)
        val freeBuffers = ArrayBlockingQueue<FloatArray>(WINDOW_BUFFER_COUNT)
        repeat(WINDOW_BUFFER_COUNT) { freeBuffers.add(FloatArray(model.windowSamples)) }

        val decodeFailure = AtomicReference<Throwable?>(null)
        val decodeFinished = AtomicBoolean(false)

        launch(Dispatchers.IO) {
            try {
                windowSource.forEachWindow(
                    audioUri = audioUri,
                    windowSamples = model.windowSamples,
                    strideSamples = strideSamples,
                    range = range,
                    durationSec = durationSec,
                    onWindow = { window ->
                        val buffer = awaitFreeBuffer(freeBuffers, isCancelled)
                            ?: throw CancellationException("Audio analysis cancelled")
                        window.copyInto(buffer)
                        if (!awaitHandover(decoded, buffer, isCancelled)) {
                            throw CancellationException("Audio analysis cancelled")
                        }
                    },
                    onProgress = onProgress,
                    isCancelled = isCancelled,
                )
            } catch (e: Throwable) {
                decodeFailure.set(e)
            } finally {
                decodeFinished.set(true)
            }
        }

        var windows = 0
        while (true) {
            // Stop once this analysis is gone, or once the decoder has finished and everything it
            // produced has been classified.
            val buffer = awaitDecodedWindow(decoded) {
                isCancelled() || (decodeFinished.get() && decoded.isEmpty())
            }
            if (buffer == null) break

            builder.addWindow(model.infer(buffer), range.startSecond + windows)
            onSecondAnalysed(range.startSecond + windows)
            // The spare pool slot means handing a buffer back never blocks.
            freeBuffers.offer(buffer)
            windows += 1
        }

        return decodeFailure.get()
    }

    /**
     * The episode's duration as the window source needs it, or 0 when the feed never gave one.
     *
     * A remote pass maps seconds to bytes with this figure; without it the source cannot guess where a
     * `Range` request should start and reads the whole file instead.
     */
    private fun durationSecOf(episode: EpisodeEntity): Int = episode.durationSec.toInt()

    /**
     * The plan for a while-playing run: which stretches to classify, and in what order.
     *
     * A downloaded episode is already on disk, so the run promises its whole self - the window around the
     * playhead first, then the rest in each direction. A streamed one only promises audio the playhead is
     * about to reach, one window at a time, so it never fetches more of the file than the user is going
     * to hear.
     */
    internal class LiveRangePlan(
        durationSec: Int,
        private val wholeEpisode: Boolean,
    ) {
        /** The furthest stretch classified so far, as [-1, -1] before the first pass. */
        private var coveredStart = -1
        private var coveredEnd = -1

        /** Where the episode ends, or [Int.MAX_VALUE] when its length is unknown. */
        private val episodeEndSec = if (durationSec > 0) durationSec else Int.MAX_VALUE

        /**
         * The next stretch to classify for a playhead at [positionSec], or null when there is nothing
         * worth classifying yet - the listener is still far from the unclassified audio.
         */
        fun nextRange(positionSec: Int): SecondRange? {
            val windowStart = (positionSec - LIVE_ANALYSIS_HALF_WINDOW_SEC).coerceAtLeast(0)
            val windowEnd = positionSec + LIVE_ANALYSIS_HALF_WINDOW_SEC

            if (coveredStart < 0) {
                coveredStart = windowStart
                coveredEnd = minOf(episodeEndSec, windowEnd)
                return SecondRange(coveredStart, coveredEnd)
            }

            // Ahead of the listener: the rest of the file at once when it is local, one window at a time
            // when it is being streamed.
            if (coveredEnd < episodeEndSec &&
                (wholeEpisode || positionSec + LIVE_ANALYSIS_HALF_WINDOW_SEC >= coveredEnd)
            ) {
                val start = coveredEnd
                coveredEnd =
                    if (wholeEpisode) episodeEndSec
                    else minOf(episodeEndSec, coveredEnd + LIVE_ANALYSIS_WINDOW_SEC)
                return SecondRange(start, coveredEnd)
            }

            // Behind the listener: the user rewound, or started partway in and the head is unclaimed.
            if (coveredStart > 0 &&
                (wholeEpisode || positionSec - LIVE_ANALYSIS_HALF_WINDOW_SEC < coveredStart)
            ) {
                val end = coveredStart
                coveredStart =
                    if (wholeEpisode) 0
                    else (coveredStart - LIVE_ANALYSIS_WINDOW_SEC).coerceAtLeast(0)
                return SecondRange(coveredStart, end)
            }

            return null
        }

    }

    /**
     * True when the episode's audio is already on this device, which is what lets a while-playing run
     * promise the whole file instead of following the playhead.
     */
    private fun hasLocalAudio(episode: EpisodeEntity): Boolean {
        val path = episode.localFilePath
        if (!episode.isDownloaded || path.isNullOrBlank()) return false
        return File(path).let { file -> file.exists() && file.canRead() }
    }

    /**
     * Whether the passes so far cover every second of the episode.
     *
     * Only a fully covered episode is worth writing to the row: a partial bitmap would make an episode
     * that was only listened to halfway through look analysed all the way through.
     */
    private fun isFullyCovered(
        episode: EpisodeEntity,
        coveredStartSec: Int,
        coveredEndSec: Int,
    ): Boolean {
        if (coveredStartSec != 0) return false
        if (coveredEndSec >= SecondRange.TO_END_OF_EPISODE) return true
        return episode.durationSec > 0 && coveredEndSec >= episode.durationSec.toInt()
    }

    /** Prefers the downloaded file so analysis costs no network transfer. */
    private fun resolveAudioUri(episode: EpisodeEntity): String? {
        val localPath = episode.localFilePath
        if (episode.isDownloaded && !localPath.isNullOrBlank()) {
            val audioFile = File(localPath)
            if (audioFile.exists() && audioFile.canRead()) return localPath
        }
        return episode.audioUrl.ifBlank { null }
    }
}

/**
 * Waits for a window the decoder has finished, returning null once [shouldStop] says to stop.
 *
 * Each wait is bounded by [QUEUE_WAIT_MS] so that [shouldStop] is re-checked even while nothing is
 * arriving, and the queue blocks on a condition variable rather than spinning.
 */
private fun awaitDecodedWindow(
    decoded: ArrayBlockingQueue<FloatArray>,
    shouldStop: () -> Boolean,
): FloatArray? {
    while (!shouldStop()) {
        try {
            val window = decoded.poll(QUEUE_WAIT_MS, TimeUnit.MILLISECONDS)
            if (window != null) return window
        } catch (_: InterruptedException) {
            return null
        }
    }
    return null
}

/** Waits for a pool buffer the classifier has handed back, or null if the analysis is gone. */
private fun awaitFreeBuffer(
    freeBuffers: ArrayBlockingQueue<FloatArray>,
    isCancelled: () -> Boolean,
): FloatArray? {
    while (!isCancelled()) {
        try {
            val buffer = freeBuffers.poll(QUEUE_WAIT_MS, TimeUnit.MILLISECONDS)
            if (buffer != null) return buffer
        } catch (_: InterruptedException) {
            return null
        }
    }
    return null
}

/** Hands a finished window to the classifier; false if it could not be handed over before the end. */
private fun awaitHandover(
    decoded: ArrayBlockingQueue<FloatArray>,
    buffer: FloatArray,
    isCancelled: () -> Boolean,
): Boolean {
    while (!isCancelled()) {
        try {
            if (decoded.offer(buffer, QUEUE_WAIT_MS, TimeUnit.MILLISECONDS)) return true
        } catch (_: InterruptedException) {
            return false
        }
    }
    return false
}

/** One `Environment` serves every model in the process, so LiteRT loads its libraries once. */
private val sharedEnvironment by lazy { Environment.create() }

/**
 * Runs YAMNet on the CPU.
 *
 * The GPU delegate is deliberately not attempted: this model's STFT/RFFT ops are unsupported there,
 * and where the GPU delegate tries to compile them anyway it aborts the process natively (SIGABRT)
 * rather than throwing a catchable `LiteRtException`.
 */
private fun loadYamNetModel(context: Context, labels: YamnetLabels): AudioModel =
    YamNetModel.create(context, Accelerator.CPU, sharedEnvironment, labels.classCount)
