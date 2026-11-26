package org.joergmlpts.podcasts.data.ai

import android.content.Context
import android.media.MediaCodec
import android.util.Log
import android.media.MediaExtractor
import android.media.MediaFormat
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import kotlin.text.Regex
import java.util.concurrent.ConcurrentHashMap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/** Sample rate YAMNet expects; decoded audio is resampled to this. */
const val TARGET_SAMPLE_RATE = 16_000

/**
 * How long a genuinely starved decoder may be waited on.
 *
 * Only used once a pass has found neither an input slot nor a produced output buffer, so it is a
 * back-pressure wait rather than a poll interval: waiting on every poll instead paced the whole decode
 * loop at ~10 ms per pass, which cost about one second of wall time per second of audio (measured on
 * a Pixel, API 29: 1045 ms -> 113 ms per analysis window).
 */
private const val DECODER_TIMEOUT_US = 1_000L

private const val TAG = "AudioWindowSource"

/**
 * How long a cached copy of streamed audio stays around for another analysis pass to reuse.
 *
 * A pass over a window of an episode is one of several, so the download outlives the pass that made it
 * and is dropped once nothing has asked for it for this long.
 */
private const val AUDIO_CACHE_TTL_MS = 30 * 60 * 1_000L

/** Audio that this device cannot read or decode (unsupported container, missing codec, no audio track). */
class AudioDecodeException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Streams short mono 16 kHz analysis windows out of an audio file or URL.
 *
 * An interface so [EpisodeAudioAnalyzer] can be unit-tested against a fake source.
 */
interface AudioWindowSource {
    /**
     * Decodes [range] of the clip and emits one `windowSamples`-long window roughly every
     * [strideSamples] decoded samples, labelled with the absolute second it starts in. Returns how
     * many windows were emitted.
     *
     * A local file, or a remote one, is seeked to the nearest sync frame before
     * `range.startSecond`. A remote episode is downloaded into a cache entry that outlives the pass, so
     * the next pass over the same episode reuses it instead of fetching it again - a mid-file fragment of
     * a compressed stream cannot be opened, only a whole file can be seeked.
     *
     * Either way the first window it emits stands for second `range.startSecond`, which lets the caller
     * label windows without knowing anything about the episode.
     *
     * [durationSec] is the caller's best knowledge of the clip's length, or 0 when it is unknown.
     *
     * Throws [AudioDecodeException] when the clip cannot be decoded, and stops early when
     * [isCancelled] returns true. [onProgress] receives a 0..100 percentage **of the range**, or nothing
     * at all when the clip's duration is unknown.
     */
    fun forEachWindow(
        audioUri: String,
        windowSamples: Int,
        strideSamples: Int,
        range: SecondRange,
        durationSec: Int,
        onWindow: (FloatArray) -> Unit,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean,
    ): Int

    /**
     * Drops cached copies of streamed audio that no analysis has asked for for a while. Called before a
     * run starts, so an episode listened to days ago stops holding an episode's worth of bytes in the
     * app's cache. Sources that keep no cache do nothing.
     */
    fun evictStaleAudio() {}
}

/**
 * Decodes with [MediaExtractor] + [MediaCodec].
 *
 * Local files are read in place and seeked into. A remote episode that is only being streamed is
 * downloaded **once** into a cache entry that outlives the pass, because a mid-file fragment of a
 * compressed stream cannot be opened by [MediaExtractor] on this platform - only a whole file can be
 * seeked. Later passes over the same episode reuse that copy rather than fetching it again. Audio decoders
 * emit interleaved 16-bit PCM, which is what this class assumes. All PCM buffers are allocated once and
 * reused, so a long episode does not churn memory.
 */
class MediaCodecPcmWindowSource(
    private val context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
) : AudioWindowSource {
    override fun forEachWindow(
        audioUri: String,
        windowSamples: Int,
        strideSamples: Int,
        range: SecondRange,
        durationSec: Int,
        onWindow: (FloatArray) -> Unit,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean,
    ): Int {
        val remote = audioUri.startsWith("http://") || audioUri.startsWith("https://")
        if (!remote) {
            return decodePass(
                audioUri = audioUri,
                sourcePath = audioUri,
                range = range,
                windowSamples = windowSamples,
                strideSamples = strideSamples,
                onWindow = onWindow,
                onProgress = onProgress,
                isCancelled = isCancelled,
            )
        }

        // The download is kept for the next pass over the same episode rather than thrown away: an
        // analysis that follows the playhead makes several of them, and only a whole file can be seeked.
        val cached = audioCacheEntry(audioUri)
        try {
            return decodePass(
                audioUri = audioUri,
                sourcePath = cached,
                range = range,
                windowSamples = windowSamples,
                strideSamples = strideSamples,
                onWindow = onWindow,
                onProgress = onProgress,
                isCancelled = isCancelled,
            )
        } finally {
            touchAudioCache(audioUri)
        }
    }

    /**
     * Decodes [range] out of [sourcePath], seeking to the sync frame before it rather than walking the
     * clip from the start. [MediaCodec] timestamps are absolute in the file, so the skip and stop
     * thresholds below are the range's own seconds.
     */
    private fun decodePass(
        audioUri: String,
        sourcePath: String,
        range: SecondRange,
        windowSamples: Int,
        strideSamples: Int,
        onWindow: (FloatArray) -> Unit,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean,
    ): Int {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        try {
            extractor.setDataSource(sourcePath)

            val trackIndex = firstAudioTrackIndex(extractor)
                ?: throw AudioDecodeException("No audio track found in $audioUri")
            extractor.selectTrack(trackIndex)

            // Jump to the sync frame before the range instead of walking the whole clip: the leading
            // frames of a compressed audio stream are cheap to skip and this is what makes analysing
            // the middle of an episode cost seconds rather than minutes.
            if (range.startSecond > 0) {
                extractor.seekTo(range.startSecond * 1_000_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            val trackFormat = extractor.getTrackFormat(trackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                ?: throw AudioDecodeException("Audio track in $audioUri has no mime type")

            codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw AudioDecodeException("This device has no decoder for $mime", e)
            }

            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val pipeline = PcmPipeline(
                windowSamples = windowSamples,
                strideSamples = strideSamples,
                initialChannelCount = channelCountOf(trackFormat),
                sampleRate = sampleRateOf(trackFormat),
            )
            val durationUs = durationOf(trackFormat)
            // Timestamps are absolute in the file, so the thresholds are the range's own seconds.
            val skipUs = range.startSecond * 1_000_000L
            val stopUs =
                if (range.endSecond >= SecondRange.TO_END_OF_EPISODE) {
                    if (durationUs > 0L) durationUs else Long.MAX_VALUE
                } else {
                    range.endSecond * 1_000_000L
                }

            val bufferInfo = MediaCodec.BufferInfo()
            var sawOutputEOS = false
            var sawInputEOS = false
            var reachedRangeEnd = false
            var windowsEmitted = 0
            var lastReportedPercent = -1

            while (!sawOutputEOS && !reachedRangeEnd) {
                if (isCancelled()) break

                // Feed the codec everything it accepts right now: waiting for an input slot would
                // pace the loop instead of letting the decoder run.
                while (!sawInputEOS) {
                    val inputIndex = codec.dequeueInputBuffer(0L)
                    if (inputIndex < 0) break
                    val inputBuffer = codec.getInputBuffer(inputIndex)
                        ?: throw AudioDecodeException("Decoder gave no input buffer")
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)
                    if (sampleSize < 0) {
                        codec.queueInputBuffer(
                            inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        sawInputEOS = true
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, sampleSize, extractor.getSampleTime(), 0)
                        extractor.advance()
                    }
                }

                // Drain everything already produced, and block only when this pass found nothing at
                // all - so the decoder paces the loop rather than the polling timeout.
                var timeoutUs = 0L
                while (true) {
                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (timeoutUs > 0) break
                            timeoutUs = DECODER_TIMEOUT_US
                        }
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFormat = codec.outputFormat
                            pipeline.reconfigure(
                                channelCount = channelCountOf(newFormat),
                                sampleRate = sampleRateOf(newFormat),
                            )
                        }
                        outputIndex >= 0 -> {
                            timeoutUs = 0L
                            // The seek lands on a sync frame before the range, so the first buffers
                            // belong to audio the caller did not ask for: decode them, drop their windows.
                            val beforeRange = bufferInfo.presentationTimeUs < skipUs
                            val pastRange = bufferInfo.presentationTimeUs >= stopUs
                            if (bufferInfo.size > 0 && !beforeRange && !pastRange) {
                                val outputBuffer = codec.getOutputBuffer(outputIndex)
                                    ?: throw AudioDecodeException("Decoder gave no output buffer")
                                val before = windowsEmitted
                                pipeline.accept(outputBuffer, bufferInfo.size) { window ->
                                    onWindow(window)
                                    windowsEmitted += 1
                                }
                                if (windowsEmitted > before && stopUs > skipUs) {
                                    val percent =
                        (((extractor.getSampleTime() - skipUs) * 100) / (stopUs - skipUs))
                            .toInt().coerceIn(0, 100)
                                    if (percent != lastReportedPercent) {
                                        lastReportedPercent = percent
                                        onProgress(percent)
                                    }
                                }
                            }

                            codec.releaseOutputBuffer(outputIndex, false)
                            if (pastRange) {
                                reachedRangeEnd = true
                                break
                            }
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                sawOutputEOS = true
                                break
                            }
                        }
                    }
                }
            }

            // The tail of the range is worth one look even if it never reached a full stride.
            pipeline.flush { window ->
                onWindow(window)
                windowsEmitted += 1
            }

            return windowsEmitted
        } catch (e: IOException) {
            throw AudioDecodeException("Could not read audio from $audioUri", e)
        } catch (e: IllegalStateException) {
            throw AudioDecodeException("Could not decode audio from $audioUri", e)
        } catch (e: IllegalArgumentException) {
            throw AudioDecodeException("Could not decode audio from $audioUri", e)
        } finally {
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /**
     * A local copy of [audioUri]'s audio, downloaded into the app's cache if it is not there yet.
     *
     * Keyed by the URL, so every pass over the same episode - and the analysis button pressed later -
     * finds the same file. Entries are dropped once nothing has used them for [AUDIO_CACHE_TTL_MS], and
     * any half-written file from an interrupted download is discarded rather than reused.
     */
    private fun audioCacheEntry(audioUri: String): String {
        val entry = cacheEntryOf(audioUri)
        if (entry.isFileUsable()) return entry.absolutePath

        Log.i(TAG, "Caching ${audioUri} for later analysis passes: ${entry.absolutePath}")
        val staging = File("${entry.absolutePath}.${System.nanoTime()}.partial")
        try {
            downloadTo(audioUri, staging)
            staging.renameTo(entry)
        } catch (failure: Throwable) {
            // Never leave a half-written episode behind to be mistaken for a complete one.
            runCatching { staging.delete() }
            throw if (failure is AudioDecodeException) {
                failure
            } else {
                AudioDecodeException("Could not download $audioUri", failure as Exception)
            }
        }
        return entry.absolutePath
    }

    private fun cacheEntryOf(audioUri: String): File =
        File(audioCacheDirectory(), cacheFileName(audioUri))

    /** Where copies of streamed audio live, under the app's cache directory. */
    private fun audioCacheDirectory(): File {
        val directory = File(context.cacheDir, "audio_analysis")
        directory.mkdirs()
        return directory
    }

    /** Keeps an entry from being swept while its episode is still being listened to. */
    private fun touchAudioCache(audioUri: String) {
        val entry = cacheEntryOf(audioUri)
        if (entry.isFileUsable()) entry.setLastModified(System.currentTimeMillis())
    }

    /**
     * A URL-safe cache name for the whole URL.
     *
     * Episodes of one show differ only in their path, so the URL cannot simply be truncated; a long one
     * keeps its head plus a hash of the whole thing.
     */
    private val unsafeNameCharacters = Regex("[^A-Za-z0-9._-]")

    private fun cacheFileName(audioUri: String): String {
        val cleaned = audioUri.replace(unsafeNameCharacters, "_")
        return if (cleaned.length <= 120) cleaned
        else "${cleaned.take(80)}_${Integer.toHexString(audioUri.hashCode())}"
    }

    private fun File.isFileUsable(): Boolean =
        exists() && isFile() && length() > 0 && canRead()

    private fun downloadTo(url: String, target: File): String {
        val request = Request.Builder().url(url).build()
        val response = httpClient.newCall(request).execute()
        try {
            if (!response.isSuccessful) {
                throw AudioDecodeException("Audio fetch failed with HTTP ${response.code}")
            }
            val body = response.body
            body.byteStream().use { input -> target.outputStream().use { output -> input.copyTo(output) } }
        } catch (e: IOException) {
            runCatching { target.delete() }
            throw AudioDecodeException("Could not download $url", e)
        } finally {
            response.close()
        }
        return target.absolutePath
    }

    /**
     * Removes cached copies that no analysis has asked for for [AUDIO_CACHE_TTL_MS].
     *
     * A streamed episode's copy is only worth keeping while someone is listening to it; after that it is
     * the size of an episode of audio with nothing left to do with it.
     */
    override fun evictStaleAudio() {
        val directory = audioCacheDirectory()
        if (!directory.isDirectory) return
        val cutoff = System.currentTimeMillis() - AUDIO_CACHE_TTL_MS
        directory.listFiles()?.forEach { file ->
            if (file.lastModified() < cutoff) runCatching { file.delete() }
        }
    }

    private fun firstAudioTrackIndex(extractor: MediaExtractor): Int? {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return index
        }
        return null
    }
}

private fun sampleRateOf(format: MediaFormat): Int =
    runCatching { format.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(44_100)

private fun channelCountOf(format: MediaFormat): Int =
    runCatching { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(2).coerceAtLeast(1)

private fun durationOf(format: MediaFormat): Long =
    runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)

/**
 * Turns interleaved 16-bit decoder output into mono 16 kHz, and hands complete analysis windows to
 * the caller's window callback. Every buffer is reused: no per-chunk allocation.
 */
internal class PcmPipeline(
    windowSamples: Int,
    strideSamples: Int,
    initialChannelCount: Int,
    sampleRate: Int,
) {
    private val collector = WindowCollector(windowSamples, strideSamples)
    private var resampler = InterleavedMonoResampler(sampleRate)
    private var channelCount = initialChannelCount

    /** Reused staging array for the interleaved 16-bit samples of one decoder buffer. */
    private var pcm = ShortArray(0)

    fun reconfigure(channelCount: Int, sampleRate: Int) {
        this.channelCount = channelCount
        resampler = InterleavedMonoResampler(sampleRate)
    }

    /** Reads one decoder output buffer and emits any analysis windows it completes. */
    fun accept(buffer: ByteBuffer, size: Int, onWindow: (FloatArray) -> Unit) {
        val view = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
        val available = minOf(size, view.remaining())
        val totalSamples = available / 2
        if (totalSamples <= 0) return

        val frames = totalSamples / channelCount
        if (frames <= 0) return

        // One bulk copy beats reading samples one at a time off the ByteBuffer: the resampler then
        // touches only the frames it actually interpolates between, not every decoded frame.
        if (pcm.size < totalSamples) pcm = ShortArray(totalSamples)
        view.asShortBuffer().get(pcm, 0, totalSamples)

        val resampledCount = resampler.process(pcm, frames, channelCount)
        collector.feed(monoBuffer = resampler.output, count = resampledCount, onWindow = onWindow)
    }

    /** Emits one final window from whatever is left, if enough samples remain. */
    fun flush(onWindow: (FloatArray) -> Unit) {
        collector.flush(onWindow)
    }
}

/**
 * Downmixes interleaved 16-bit PCM to mono and resamples it to [TARGET_SAMPLE_RATE] in one pass,
 * writing into a reused output buffer.
 *
 * Doing both in one pass is the point: only the frames an output sample straddles are converted, so
 * a 44.1 kHz stereo track costs a few reads per *output* sample instead of a full mono pass over
 * every decoded frame.
 *
 * Output sample *j* reads input position `phase + j * step`, where `step` is the source rate divided
 * by the target rate. Position is recomputed from `j` rather than accumulated, so a long episode
 * neither drifts nor produces extra samples. The phase and last frame carry across decoder buffers
 * so chunk boundaries neither click nor duplicate samples.
 */
internal class InterleavedMonoResampler(sourceSampleRate: Int) {
    /** Distance between output samples, measured in input frames. */
    private val step = sourceSampleRate.coerceAtLeast(1).toDouble() / TARGET_SAMPLE_RATE
    private val outputsPerInput = TARGET_SAMPLE_RATE.toDouble() / sourceSampleRate.coerceAtLeast(1)

    /** Fractional input position of the next output sample, relative to the current chunk. */
    private var phase = 0.0
    private var previousFrame = 0f
    private var started = false

    /** Reused output buffer; only the first [process] return-count entries are valid. */
    var output: FloatArray = FloatArray(0)
        private set

    /** Returns how many entries of [output] were written from the first [frames] frames of [samples]. */
    fun process(samples: ShortArray, frames: Int, channelCount: Int): Int {
        if (frames == 0) return 0

        val estimate = (frames * outputsPerInput).toInt() + 2
        if (output.size < estimate) output = FloatArray(estimate)

        var written = 0
        var position = phase
        while (position < frames) {
            val index = position.toInt()
            val fraction = (position - index).toFloat()
            val left = if (index == 0 && started) previousFrame else monoAt(samples, index, channelCount)
            val right =
                if (index + 1 < frames) monoAt(samples, index + 1, channelCount)
                else monoAt(samples, frames - 1, channelCount)
            output[written] = left + (right - left) * fraction
            written += 1
            position = phase + written * step
        }

        phase = position - frames
        previousFrame = monoAt(samples, frames - 1, channelCount)
        started = true
        return written
    }

    /** The mono value of [frame], averaging its [channelCount] interleaved samples.
     *
     * Summing as an int keeps a wide channel count from overflowing a float accumulator.
     */
    private fun monoAt(samples: ShortArray, frame: Int, channelCount: Int): Float {
        if (channelCount == 1) return samples[frame] / 32_768f

        var sum = 0
        val start = frame * channelCount
        for (channel in 0 until channelCount) {
            sum += samples[start + channel]
        }
        return (sum / channelCount) / 32_768f
    }
}

/**
 * Collects mono samples into analysis windows whose start positions are [strideSamples] apart.
 *
 * Samples between windows are discarded. The buffer holds at most `max(stride, window)` samples, so
 * a long episode never buffers more than a couple of seconds of audio.
 */
internal class WindowCollector(
    private val windowSamples: Int,
    private val strideSamples: Int,
) {
    private val capacity = maxOf(strideSamples, windowSamples)
    private val data = FloatArray(capacity)
    private val window = FloatArray(windowSamples)
    private var size = 0

    /** How far into the audio the buffer's front sample sits, measured from the last window start. */
    private var advancedSinceWindow = 0
    private var emittedAny = false

    fun feed(monoBuffer: FloatArray, count: Int, onWindow: (FloatArray) -> Unit) {
        var offset = 0
        while (offset < count) {
            val room = capacity - size
            if (room > 0) {
                val take = minOf(room, count - offset)
                monoBuffer.copyInto(data, size, offset, offset + take)
                size += take
                offset += take
            }

            // Drop the samples that sit before the next window's start position.
            val skipNeeded = if (emittedAny) strideSamples - advancedSinceWindow else 0
            if (skipNeeded > 0) {
                val drop = minOf(skipNeeded, maxOf(0, size - windowSamples))
                if (drop > 0) {
                    removeFront(drop)
                    advancedSinceWindow += drop
                }
            }

            if (size >= windowSamples && (!emittedAny || advancedSinceWindow >= strideSamples)) {
                emitWindow(onWindow)
            }
        }
    }

    /** Emits a window from whatever is buffered, for the end of the clip. */
    fun flush(onWindow: (FloatArray) -> Unit) {
        if (size >= windowSamples) emitWindow(onWindow)
    }

    private fun emitWindow(onWindow: (FloatArray) -> Unit) {
        data.copyInto(window, 0, 0, windowSamples)
        removeFront(windowSamples)
        // The front is now windowSamples past the window that was just emitted.
        advancedSinceWindow = windowSamples
        emittedAny = true
        onWindow(window)
    }

    private fun removeFront(count: Int) {
        if (count <= 0) return
        data.copyInto(data, 0, count, size)
        size -= count
    }
}
