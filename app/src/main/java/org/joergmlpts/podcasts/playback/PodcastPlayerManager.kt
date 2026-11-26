package org.joergmlpts.podcasts.playback

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import org.joergmlpts.podcasts.data.ai.AdSkip
import org.joergmlpts.podcasts.data.ai.SecondRange
import org.joergmlpts.podcasts.data.ai.findAdSkip
import org.joergmlpts.podcasts.data.local.EpisodeEntity
import org.joergmlpts.podcasts.data.local.PodcastEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import androidx.core.net.toUri
import kotlin.time.Duration.Companion.milliseconds

data class PlayerUiState(
    val currentEpisode: EpisodeEntity? = null,
    val currentPodcast: PodcastEntity? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val currentPositionMs: Long = 0L,
    val totalDurationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    // Per-second speech/music codes for the playing episode: the stored bitmap, or the partial one a
    // while-playing analysis has produced so far. A ByteArray in a data class compares by reference,
    // which is what lets every publish reach the UI.
    val audioSegments: ByteArray? = null,
    // Which seconds of [audioSegments] are real: everything outside is still being classified, and
    // the player's strip leaves it blank rather than guessing.
    val audioCoverage: List<SecondRange> = emptyList(),
    // What the Skip Ads button would do right now, or null when there is no button to show. Derived from
    // the two fields above and the playhead, and republished whenever any of them moves.
    val adSkip: AdSkip? = null,
)

class PodcastPlayerManager(private val context: Context) {

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var progressJob: Job? = null

    val speedOptions = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

    init {
        initializeController()
    }

    private fun initializeController() {
        val sessionToken = SessionToken(
            context,
            ComponentName(context, PodcastPlaybackService::class.java)
        )
        controllerFuture = MediaController.Builder(context, sessionToken).buildAsync()
        controllerFuture?.addListener(
            {
                try {
                    mediaController = controllerFuture?.get()
                    setupPlayerListener()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            },
            MoreExecutors.directExecutor()
        )
    }

    private fun setupPlayerListener() {
        mediaController?.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _uiState.value = _uiState.value.copy(isPlaying = isPlaying)
                if (isPlaying) {
                    startProgressTracker()
                } else {
                    stopProgressTracker()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val isBuffering = playbackState == Player.STATE_BUFFERING
                _uiState.value = _uiState.value.copy(
                    isBuffering = isBuffering,
                    totalDurationMs = mediaController?.duration?.coerceAtLeast(0L) ?: 0L
                )
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                _uiState.value = _uiState.value.copy(playbackSpeed = playbackParameters.speed)
            }
        })
    }

    @OptIn(UnstableApi::class)
    fun playEpisode(episode: EpisodeEntity, podcast: PodcastEntity) {
        val controller = mediaController ?: return

        // Offline Priority Engine:
        // Check if localFilePath exists and is readable on the file system
        val mediaUri = if (episode.isDownloaded && !episode.localFilePath.isNullOrBlank()) {
            val localFile = File(episode.localFilePath)
            if (localFile.exists() && localFile.canRead()) {
                Uri.fromFile(localFile)
            } else {
                episode.audioUrl.toUri()
            }
        } else {
            episode.audioUrl.toUri()
        }

        val metadata = MediaMetadata.Builder()
            .setTitle(episode.title)
            .setArtist(podcast.title)
            .setArtworkUri(podcast.imageUrl.toUri())
            .build()

        val mediaItem = MediaItem.Builder()
            .setMediaId(episode.id)
            .setUri(mediaUri)
            .setMediaMetadata(metadata)
            .build()

        val storedSegments = episode.audioSegments
        _uiState.value = _uiState.value.copy(
            currentEpisode = episode,
            currentPodcast = podcast,
            currentPositionMs = episode.playbackPositionMs,
            audioSegments = storedSegments,
            audioCoverage =
                if (storedSegments?.isNotEmpty() == true) {
                    listOf(SecondRange(0, SecondRange.TO_END_OF_EPISODE))
                } else {
                    emptyList()
                },
        )

        controller.setMediaItem(mediaItem)
        if (episode.playbackPositionMs > 0) {
            controller.seekTo(episode.playbackPositionMs)
        }
        controller.playbackParameters = PlaybackParameters(_uiState.value.playbackSpeed)
        controller.prepare()
        controller.play()
        recomputeAdSkip()
    }

    fun togglePlayPause() {
        val controller = mediaController ?: return
        if (controller.isPlaying) {
            controller.pause()
        } else {
            controller.play()
        }
    }

    fun seekTo(positionMs: Long) {
        mediaController?.seekTo(positionMs)
        _uiState.value = _uiState.value.copy(currentPositionMs = positionMs)
        // A seek can be a skip: the break just jumped over must not still be on offer.
        recomputeAdSkip()
    }

    fun rewind15s() {
        val current = mediaController?.currentPosition ?: 0L
        val target = (current - 15_000L).coerceAtLeast(0L)
        seekTo(target)
    }

    fun forward30s() {
        val current = mediaController?.currentPosition ?: 0L
        val duration = mediaController?.duration ?: 0L
        val target = if (duration > 0) (current + 30_000L).coerceAtMost(duration) else current + 30_000L
        seekTo(target)
    }

    /** Where the playhead is, in seconds, for a while-playing analysis that follows the listener. */
    fun positionSec(): Int = (_uiState.value.currentPositionMs / 1000L).toInt()

    /** Publishes the partial bitmap a while-playing analysis has produced, for the player's strip. */
    fun updateAudioSegments(segments: ByteArray, covered: List<SecondRange>) {
        _uiState.value = _uiState.value.copy(audioSegments = segments, audioCoverage = covered)
        // Coverage is what gates the skip button, so a newly classified stretch can unlock it.
        recomputeAdSkip()
    }

    /**
     * Presses Skip Ads: jumps to the first second of the clear stretch after the break.
     *
     * The `EndEpisode` variant is deliberately not handled here. The player's button routes that to the
     * existing stop action, which also stops the while-playing analysis - doing it here would leave the
     * decoder running on an episode nobody is listening to any more.
     */
    fun skipAds() {
        val resumeSecond =
            (_uiState.value.adSkip as? AdSkip.AdBreakAhead)?.resumeSecond ?: return
        seekTo(resumeSecond * 1000L)
    }

    /**
     * Republishes which Skip Ads action, if any, is available at the playhead.
     *
     * Called wherever the playhead or the bitmap moves, so the button appears as soon as a break comes within
     * the lookahead and disappears once the listener is past it.
     */
    private fun recomputeAdSkip() {
        val state = _uiState.value
        if (state.currentEpisode == null) return

        val segments = state.audioSegments
        if ((segments == null) || segments.isEmpty()) {
            if (state.adSkip != null) _uiState.value = state.copy(adSkip = null)
            return
        }

        // The player knows the real duration once the item is loaded; the feed's figure is the fallback.
        val durationSec =
            if (state.totalDurationMs > 0) {
                (state.totalDurationMs / 1000L).toInt()
            } else {
                state.currentEpisode.durationSec.toInt()
            }

        _uiState.value =
            state.copy(
                adSkip =
                    findAdSkip(
                        segments = segments,
                        positionSec = (state.currentPositionMs / 1000L).toInt(),
                        durationSec = durationSec,
                        covered = state.audioCoverage,
                    ),
            )
    }

    fun setSpeed(speed: Float) {
        mediaController?.playbackParameters = PlaybackParameters(speed)
        _uiState.value = _uiState.value.copy(playbackSpeed = speed)
    }

    fun stopPlayback() {
        mediaController?.stop()
        mediaController?.clearMediaItems()
        stopProgressTracker()
        _uiState.value = PlayerUiState()
    }

    private fun startProgressTracker() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                mediaController?.let { c ->
                    val pos = c.currentPosition
                    val dur = c.duration
                    _uiState.value = _uiState.value.copy(
                        currentPositionMs = pos,
                        totalDurationMs = dur.coerceAtLeast(0L)
                    )
                }
                // The lookahead is relative to the playhead, so a break the listener is walking towards
                // has to be re-found as they walk, not only when they seek or the analysis publishes.
                recomputeAdSkip()
                delay(500.milliseconds)
            }
        }
    }

    private fun stopProgressTracker() {
        progressJob?.cancel()
    }

    fun release() {
        progressJob?.cancel()
        controllerFuture?.let { MediaController.releaseFuture(it) }
    }
}
