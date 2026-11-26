package org.joergmlpts.podcasts.data.repository

import android.content.Context
import org.joergmlpts.podcasts.data.local.EpisodeDao
import org.joergmlpts.podcasts.data.local.EpisodeEntity
import org.joergmlpts.podcasts.data.local.PodcastDao
import org.joergmlpts.podcasts.data.local.PodcastEntity
import android.util.Log
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.ServerSocket

class PodcastRepositoryTest {

    private val context: Context = mockk(relaxed = true)
    private val podcastDao: PodcastDao = mockk(relaxed = true)
    private val episodeDao: EpisodeDao = mockk(relaxed = true)
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.v(any(), any()) } returns 0
        every { Log.d(any(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0

        tempDir = File(System.getProperty("java.io.tmpdir"), "podcast_repo_test_${System.currentTimeMillis()}")
        tempDir.mkdirs()
        every { context.filesDir } returns tempDir
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
        unmockkStatic(Log::class)
    }

    @Test
    fun refreshPodcast_queriesDaoForPodcast() = runTest {
        val repository = PodcastRepository(context, podcastDao, episodeDao)
        coEvery { podcastDao.getPodcastById("pod-123") } returns null

        val result = repository.refreshPodcast("pod-123")

        coVerify { podcastDao.getPodcastById("pod-123") }
        assert(result.isFailure)
    }

    @Test
    fun refreshPodcast_neverClearsTheNewEpisodesIndicatorItself() = runTest {
        val podcast = PodcastEntity(
            id = "pod-123",
            title = "Test Pod",
            feedUrl = "https://invalid-url-for-test.local/feed.xml",
            imageUrl = "",
            author = "Author",
            description = "Desc",
            lastRefreshedAt = 0L,
            hasNewEpisodes = true,
        )
        coEvery { podcastDao.getPodcastById("pod-123") } returns podcast

        val repository = PodcastRepository(context, podcastDao, episodeDao)
        repository.refreshPodcast("pod-123")

        coVerify { podcastDao.getPodcastById("pod-123") }
        // Clearing the indicator is the episode screen's decision, not the repository's.
        coVerify(exactly = 0) { podcastDao.markPodcastAsRead(any()) }
    }

    @Test
    fun markPodcastAsRead_callsPodcastDao() = runTest {
        val repository = PodcastRepository(context, podcastDao, episodeDao)

        repository.markPodcastAsRead("pod-123")

        coVerify { podcastDao.markPodcastAsRead("pod-123") }
    }

    @Test
    fun deletePodcast_deletesFilesAndPodcastInDao() = runTest {
        val podcastId = "pod-456"
        val podcastFolder = File(tempDir, "podcasts/$podcastId")
        podcastFolder.mkdirs()
        val dummyFile = File(podcastFolder, "ep1.mp3")
        dummyFile.writeText("audio content")

        val repository = PodcastRepository(context, podcastDao, episodeDao)

        repository.deletePodcast(podcastId)

        coVerify { podcastDao.deletePodcast(podcastId) }
        assert(!podcastFolder.exists())
    }

    @Test
    fun deleteLocalDownload_deletesLocalFileAndUpdatesDao() = runTest {
        val episodeFile = File(tempDir, "test_episode.mp3")
        episodeFile.writeText("dummy audio data")

        val episode = EpisodeEntity(
            id = "ep-999",
            podcastId = "pod-1",
            title = "Episode 999",
            description = "Desc",
            pubDate = 1000L,
            audioUrl = "https://example.com/audio.mp3",
            duration = "30:00",
            durationSec = 1800L,
            isDownloaded = true,
            localFilePath = episodeFile.absolutePath,
            audioSegments = byteArrayOf(0b01010101.toByte())
        )

        val repository = PodcastRepository(context, podcastDao, episodeDao)

        repository.deleteLocalDownload(episode)

        assert(!episodeFile.exists())
        coVerify { episodeDao.updateDownloadStatus("ep-999", downloaded = false, filePath = null, progress = 0) }
        // The analysis describes the audio that was just deleted, so it is deleted with it.
        coVerify { episodeDao.clearAudioSegments("ep-999") }
    }

    @Test
    fun downloadEpisode_replacesTheFeedDurationWithTheOneMeasuredFromTheFile() = runTest {
        val server = LoopbackFileServer()
        // The feed claims 30:00; reading the bytes this device just stored says 30:36.6.
        val repository = PodcastRepository(context, podcastDao, episodeDao, FixedProbe(1_836_600_000L))
        val episode = EpisodeEntity(
            id = "ep-777",
            podcastId = "pod-1",
            title = "Episode 777",
            description = "Desc",
            pubDate = 1000L,
            audioUrl = server.url,
            duration = "30:00",
            durationSec = 1800L,
        )

        val result = repository.downloadEpisode(episode) { }

        assert(result.isSuccess)
        assert(File(result.getOrThrow()).exists())
        coVerify { episodeDao.updateDownloadStatus("ep-777", downloaded = true, filePath = any(), progress = 100) }
        // Both columns move together: the label the list shows and the figure the strip is drawn against.
        coVerify { episodeDao.updateMeasuredDuration("ep-777", "30:37", 1837L) }
        server.close()
    }

    @Test
    fun downloadEpisode_keepsTheFeedDurationWhenTheFileCannotBeMeasured() = runTest {
        val server = LoopbackFileServer()
        val repository = PodcastRepository(context, podcastDao, episodeDao, FixedProbe(0L))
        val episode = EpisodeEntity(
            id = "ep-778",
            podcastId = "pod-1",
            title = "Episode 778",
            description = "Desc",
            pubDate = 1000L,
            audioUrl = server.url,
            duration = "30:00",
            durationSec = 1800L,
        )

        val result = repository.downloadEpisode(episode) { }

        // "This device could not read a length" is no evidence the episode is empty, and it is no
        // reason to throw away a file that was fetched successfully.
        assert(result.isSuccess)
        coVerify { episodeDao.updateDownloadStatus("ep-778", downloaded = true, filePath = any(), progress = 100) }
        coVerify(exactly = 0) { episodeDao.updateMeasuredDuration(any(), any(), any()) }
        server.close()
    }

    @Test
    fun initializeAndSeedIfNeeded_cleansDuplicatePodcasts() = runTest {
        val pod1 = PodcastEntity(
            id = "pod-1",
            title = "Podcast 1",
            author = "Author",
            description = "Desc",
            feedUrl = "https://example.com/feed.xml",
            imageUrl = "",
            hasNewEpisodes = false,
            lastRefreshedAt = 0L,
            episodeCount = 10
        )
        val pod2Duplicate = PodcastEntity(
            id = "pod-2",
            title = "Podcast 1 Dup",
            author = "Author",
            description = "Desc",
            feedUrl = "https://example.com/feed.xml",
            imageUrl = "",
            hasNewEpisodes = false,
            lastRefreshedAt = 0L,
            episodeCount = 10
        )

        coEvery { podcastDao.getAllPodcastsList() } returns listOf(pod1, pod2Duplicate)

        val repository = PodcastRepository(context, podcastDao, episodeDao)

        repository.initializeAndSeedIfNeeded()

        coVerify { podcastDao.deletePodcast("pod-2") }
    }
}

/** Reports a fixed length, standing in for a demuxer this JVM cannot run. */
private class FixedProbe(private val microseconds: Long) : AudioDurationProbe {
    override fun durationUs(path: String): Long = microseconds
}

/**
 * Serves a short body over a loopback socket so the repository's own OkHttpClient has something real
 * to download, without the test reaching for a network it may not have.
 */
private class LoopbackFileServer(private val payload: ByteArray = ByteArray(4096)) {
    private val server = ServerSocket(0)
    val url = "http://127.0.0.1:${server.localPort}/episode.mp3"

    init {
        val header = "HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
        Thread {
            try {
                while (true) {
                    val socket = server.accept()
                    socket.outputStream.use { output ->
                        output.write(header.toByteArray())
                        output.write(payload)
                        output.flush()
                    }
                    socket.close()
                }
            } catch (_: Exception) {
                // The test closed the server.
            }
        }.start()
    }

    fun close() {
        server.close()
    }
}
