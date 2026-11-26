package org.joergmlpts.podcasts.data.ai

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.Environment
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.joergmlpts.podcasts.data.local.EpisodeEntity
import org.joergmlpts.podcasts.data.local.PodcastDatabase
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

private const val TAG = "DecodeBenchmark"

/**
 * Default cap on windows per variant, so the test stays bounded. Override it with
 * `am instrument -e maxWindows 30` on slow devices, where one window can cost seconds.
 */
private const val DEFAULT_MAX_WINDOWS = 100

/** One second of 16 kHz audio, the stride the real analyzer uses. */
private const val STRIDE_SAMPLES = ((ANALYSIS_STRIDE_MS * TARGET_SAMPLE_RATE) / 1000L).toInt()

/** Wall time of one pass, in microseconds unless stated otherwise. */
private class PassStats(
    val variant: String,
    val windows: Int,
    val elapsedMs: Long,
    val usPerWindow: Double,
    val p95UsPerWindow: Double,
    val audioSecPerWallSec: Double,
    val usPerInfer: Double,
    /** Mean |sample| over the head of each window; proves the decode actually produced audio. */
    val meanAbs: Double,
)

/**
 * Measures how fast [MediaCodecPcmWindowSource] emits analysis windows, with and without YAMNet
 * inference inside the window callback, on a downloaded episode of the app's own database.
 *
 * Because [AudioModel] must be created, used and closed on one thread, everything (database, model,
 * both decode passes) runs on a single background thread. Nothing is asserted about timings - the
 * numbers are only logged, so this cannot be flaky.
 */
@RunWith(AndroidJUnit4::class)
class DecodeLoopBenchmarkTest {

    @Test
    fun decodeLoopWithAndWithoutInference() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // `am instrument -e maxWindows 30` delivers Strings, so parse them rather than using getInt.
        val arguments = InstrumentationRegistry.getArguments()
        val maxWindows = arguments.getString("maxWindows")?.toIntOrNull() ?: DEFAULT_MAX_WINDOWS
        // The full-episode pass costs minutes on a phone, so it is opt-in: `-e fullAnalysis true`.
        val fullAnalysis = arguments.getString("fullAnalysis")?.toBoolean() ?: false
        val executor = Executors.newSingleThreadExecutor()
        val thread = executor.asCoroutineDispatcher()

        val episode = runBlocking(thread) { findDownloadedEpisode(context) }
        Assume.assumeTrue("No downloaded episode whose audio file can be read", episode != null)

        val audioUri = episode!!.localFilePath!!
        val audioFile = File(audioUri)
        Log.i(
            TAG,
            "episode=${episode.title} file=${audioFile.name} bytes=${audioFile.length()} " +
                "duration_sec=${episode.durationSec} max_windows=$maxWindows stride_samples=$STRIDE_SAMPLES",
        )

        val passes = runBlocking(thread) {
            val labels = YamnetLabels.fromAsset(context)
            YamNetModel.create(context, Accelerator.CPU, Environment.create(), labels.classCount).use { model ->
                Log.i(TAG, "accelerator=${model.acceleratorName} window_samples=${model.windowSamples} classes=${labels.classCount}")
                listOf(
                    measure(context, audioUri, model.windowSamples, "decode_only", maxWindows, null),
                    measure(context, audioUri, model.windowSamples, "decode_plus_infer", maxWindows, model::infer),
                )
            }
        }

        if (fullAnalysis) {
            // The real analyzer, over the whole episode: decoding runs on its own thread, so
            // classifying a window does not hold up the decoder. Model load is included.
            val analyzer = EpisodeAudioAnalyzer(
                context = context,
                episodeDao = PodcastDatabase.getDatabase(context).episodeDao(),
            )
            val pipelineStartNs = System.nanoTime()
            val outcome = runBlocking(thread) { analyzer.analyze(episode) {} }
            val pipelineMs = (System.nanoTime() - pipelineStartNs) / 1_000_000L
            analyzer.close()

            val secondsAnalysed = when (outcome) {
                is AnalysisOutcome.Success -> outcome.result.secondsAnalyzed
                is AnalysisOutcome.Cancelled -> outcome.secondsAnalyzed
                is AnalysisOutcome.Failed -> 0
            }
            Log.i(
                TAG,
                "variant=pipelined_analyzer outcome=${outcome::class.simpleName} " +
                    "seconds_analysed=$secondsAnalysed elapsed_ms=$pipelineMs " +
                    "audio_sec_per_wall_sec=${format(if (pipelineMs > 0) (secondsAnalysed * 1000.0) / pipelineMs else 0.0, 2)} " +
                    "us_per_analysed_second=${format(if (secondsAnalysed > 0) (pipelineMs * 1000.0) / secondsAnalysed else 0.0, 0)}",
            )
        }
        executor.shutdown()

        for (pass in passes) {
            assertTrue("${pass.variant} emitted no windows", pass.windows > 0)
        }

        val decodeOnly = passes[0]
        val withInfer = passes[1]
        val overheadMs = withInfer.elapsedMs - decodeOnly.elapsedMs
        val slowdown = if (decodeOnly.elapsedMs > 0) withInfer.elapsedMs.toDouble() / decodeOnly.elapsedMs else 0.0
        val inferenceShare = if (withInfer.elapsedMs > 0) (overheadMs * 100.0) / withInfer.elapsedMs else 0.0
        Log.i(
            TAG,
            "variant=summary decode_only_ms=${decodeOnly.elapsedMs} decode_plus_infer_ms=${withInfer.elapsedMs} " +
                "infer_overhead_ms=$overheadMs slowdown_ratio=${format(slowdown, 2)} " +
                "inference_share=${format(inferenceShare, 1)}%",
        )
    }

    /** Runs one decode pass over [audioUri] and logs its throughput. */
    private fun measure(
        context: Context,
        audioUri: String,
        windowSamples: Int,
        variant: String,
        maxWindows: Int,
        infer: ((FloatArray) -> FloatArray)?,
    ): PassStats {
        val source = MediaCodecPcmWindowSource(context)
        val windowCostNs = ArrayList<Long>(maxWindows + 8)
        val inferNs = ArrayList<Long>(maxWindows + 8)
        var absSum = 0.0
        var absCount = 0

        var emitted = 0
        val startNs = System.nanoTime()
        var lastWindowEndNs = startNs

        val windows = source.forEachWindow(
            audioUri = audioUri,
            windowSamples = windowSamples,
            strideSamples = STRIDE_SAMPLES,
            onWindow = { window ->
                val beforeInferNs = System.nanoTime()
                infer?.invoke(window)
                val afterInferNs = System.nanoTime()
                inferNs += afterInferNs - beforeInferNs
                // Decode time since the previous window plus this window's inference time.
                windowCostNs += afterInferNs - lastWindowEndNs
                lastWindowEndNs = afterInferNs
                // Sample the head of the window: cheap, and enough to spot a silent decode.
                for (index in 0 until minOf(window.size, 200)) {
                    absSum += kotlin.math.abs(window[index])
                    absCount += 1
                }
                emitted += 1
            },
            onProgress = {},
            isCancelled = { emitted >= maxWindows },
        )

        val elapsedNs = System.nanoTime() - startNs
        val elapsedMs = elapsedNs / 1_000_000L
        val stats = PassStats(
            variant = variant,
            windows = windows,
            elapsedMs = elapsedMs,
            usPerWindow = mean(windowCostNs),
            p95UsPerWindow = p95(windowCostNs) / 1000.0,
            // Every window stands for ANALYSIS_STRIDE_MS of audio.
            audioSecPerWallSec = if (elapsedMs > 0) windows * 1000.0 / elapsedMs else 0.0,
            usPerInfer = mean(inferNs),
            meanAbs = if (absCount > 0) absSum / absCount else 0.0,
        )

        Log.i(
            TAG,
            "variant=$variant windows=${stats.windows} elapsed_ms=${stats.elapsedMs} " +
                "us_per_window=${format(stats.usPerWindow, 0)} " +
                "p95_us_per_window=${format(stats.p95UsPerWindow, 0)} " +
                "audio_sec_per_wall_sec=${format(stats.audioSecPerWallSec, 2)} " +
                "infer_us_per_window=${format(stats.usPerInfer, 0)} " +
                "mean_abs_sample=${format(stats.meanAbs, 4)}",
        )
        return stats
    }

    /** First downloaded episode whose audio file is actually present and readable. */
    private suspend fun findDownloadedEpisode(context: Context): EpisodeEntity? {
        val database = PodcastDatabase.getDatabase(context)
        for (podcast in database.podcastDao().getAllPodcastsList()) {
            val episode = database.episodeDao()
                .getEpisodesForPodcastList(podcast.id)
                .firstOrNull { candidate ->
                    val path = candidate.localFilePath
                    candidate.isDownloaded && !path.isNullOrBlank() &&
                        File(path).let { it.exists() && it.canRead() && it.length() > 0 }
                }
            if (episode != null) return episode
        }
        return null
    }
}

private fun mean(values: List<Long>): Double =
    if (values.isEmpty()) 0.0 else values.sum() / values.size / 1000.0

/** 95th percentile of [values], in nanoseconds. */
private fun p95(values: List<Long>): Long {
    if (values.isEmpty()) return 0L
    val sorted = values.sorted()
    val index = (0.95 * sorted.size).toInt() - 1
    return sorted[index.coerceIn(0, sorted.size - 1)]
}

private fun format(value: Double, decimals: Int): String =
    String.format(Locale.US, "%.${decimals}f", value)
