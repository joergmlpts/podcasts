package org.joergmlpts.podcasts

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import coil.ImageLoader
import org.joergmlpts.podcasts.data.ai.EpisodeAudioAnalyzer
import org.joergmlpts.podcasts.data.local.EpisodeEntity
import org.joergmlpts.podcasts.data.local.PodcastDatabase
import org.joergmlpts.podcasts.data.repository.PodcastRepository
import org.joergmlpts.podcasts.playback.PodcastPlayerManager
import org.joergmlpts.podcasts.ui.newArtworkLoader

class PodcastsApp : Application() {

    lateinit var database: PodcastDatabase
        private set

    lateinit var repository: PodcastRepository
        private set

    lateinit var playerManager: PodcastPlayerManager
        private set

    /**
     * On-device speech/music classification. Constructing it is cheap - the model is loaded lazily
     * on the first analysis, on its own background thread.
     */
    lateinit var audioAnalyzer: EpisodeAudioAnalyzer
        private set

    /**
     * The one Coil loader every cover in the app is drawn with, so a show's artwork is fetched once
     * and its bytes shared by the grid, the episode list, the player and the add dialog. The
     * configuration behind it - [newArtworkLoader] - is what keeps artwork on screen when the
     * connection drops.
     */
    lateinit var artworkLoader: ImageLoader
        private set

    /** The episode whose audio is being classified alongside playback, so it can be stopped. */
    private var liveAnalysisEpisodeId: String? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        database = PodcastDatabase.getDatabase(this)
        repository = PodcastRepository(
            context = this,
            podcastDao = database.podcastDao(),
            episodeDao = database.episodeDao(),
        )
        playerManager = PodcastPlayerManager(this)
        audioAnalyzer = EpisodeAudioAnalyzer(
            context = this,
            episodeDao = database.episodeDao(),
        )
        artworkLoader = newArtworkLoader()
    }

    /**
     * Analyses an episode *as it plays* when it has never been analysed: the stretch around the
     * playhead is classified first, and every partial bitmap is pushed to the player so its scrolling
     * strip fills in while the user listens instead of appearing only after a separate, minutes-long
     * step.
     *
     * Works for a streamed episode too: the analysis asks the server for just the bytes around the
     * playhead with an HTTP `Range` header rather than pulling the whole file a second time, and it
     * follows the listener rather than running ahead of them. That needs a duration to map seconds onto
     * bytes, so an episode whose feed gave no duration is skipped: there is no separate analysis step
     * any more, so such an episode just keeps an empty strip.
     */
    fun startLiveAnalysis(episode: EpisodeEntity) {
        if (episode.audioSegments?.isNotEmpty() == true) return
        if (episode.durationSec <= 0L) return

        val started = audioAnalyzer.analyzeWhilePlaying(
            episode = episode,
            currentPositionSec = { playerManager.positionSec() },
            onSegments = { segments, covered ->
                playerManager.updateAudioSegments(segments, covered)
            },
        )
        liveAnalysisEpisodeId = if (started != null) episode.id else null
    }

    /** Playback ended, so nothing is left to look at: stop burning CPU on the analysis. */
    fun stopLiveAnalysis() {
        liveAnalysisEpisodeId?.let { audioAnalyzer.cancelAnalysis(it) }
        liveAnalysisEpisodeId = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Podcast Playback",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Controls for podcast audio playback"
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.createNotificationChannel(channel)
    }

    override fun onTerminate() {
        super.onTerminate()
        stopLiveAnalysis()
        playerManager.release()
        audioAnalyzer.close()
    }

    companion object {
        const val CHANNEL_ID = "podcast_playback_channel"
    }
}
