package org.joergmlpts.podcasts.data.repository

import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log

private const val TAG = "AudioDuration"

/**
 * How long the audio at a local path actually is.
 *
 * An interface so the download path can be unit-tested without a real media container: the platform's
 * demuxer is a stub in JVM tests, and a fixture every device can demux is not something this
 * repository can rely on.
 */
interface AudioDurationProbe {
    /**
     * The length of the first audio track of [path] in microseconds, or 0 when this device cannot read
     * the file, the file holds no audio track, or its container states no duration at all.
     *
     * Never throws: a file whose length cannot be read is a normal outcome for a downloaded episode
     * (an unsupported container, a truncated transfer), and the caller has to be able to tell "unknown"
     * apart from "zero length" without unwinding a download that already succeeded.
     */
    fun durationUs(path: String): Long
}

/**
 * Reads the duration with [MediaExtractor], the same demuxer the on-device analysis decodes with, so
 * the stored figure and the audio the app plays and classifies come from one reading of the file.
 *
 * The container's own duration is what this returns. For a constant-bitrate MP3 that is exact; for a
 * variable-bitrate one the demuxer estimates it from the file's size and average bitrate, which can be
 * off by a few percent. It is still a far better basis for the episode's strip and its ad-skip ranges
 * than an `<itunes:duration>` tag that is missing, rounded to the minute, or simply wrong.
 */
class MediaExtractorDurationProbe : AudioDurationProbe {
    override fun durationUs(path: String): Long {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)

            val trackIndex = firstAudioTrackIndex(extractor)
            if (trackIndex < 0) {
                Log.d(TAG, "No audio track in $path")
                return 0L
            }
            extractor.selectTrack(trackIndex)

            val format = extractor.getTrackFormat(trackIndex)
            // Containers with no duration field - a bare MP3 stream with no Info/Xing header, for
            // instance - leave the key unset, and reading it throws rather than returning 0.
            val durationUs = runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
            if (durationUs <= 0L) {
                Log.d(TAG, "Container states no duration for $path")
                return 0L
            }
            return durationUs
        } catch (e: Exception) {
            Log.d(TAG, "Could not read the duration of $path: ${e.localizedMessage}")
            return 0L
        } finally {
            // Release only what was actually opened; a failed setDataSource leaves nothing to free.
            runCatching { extractor.release() }
        }
    }

    private fun firstAudioTrackIndex(extractor: MediaExtractor): Int {
        for (index in 0 until extractor.trackCount) {
            val mime = runCatching { extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) }
                .getOrNull()
                ?: continue
            if (mime.startsWith("audio/")) return index
        }
        return -1
    }
}
