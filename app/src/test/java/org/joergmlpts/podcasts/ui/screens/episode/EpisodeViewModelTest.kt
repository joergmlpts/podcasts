package org.joergmlpts.podcasts.ui.screens.episode

import org.joergmlpts.podcasts.data.local.EpisodeEntity
import org.joergmlpts.podcasts.data.local.PodcastEntity
import org.joergmlpts.podcasts.data.repository.PodcastRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeViewModelTest {

    private val podcastId = "pod-123"
    private val repository: PodcastRepository = mockk(relaxed = true)
    private val testDispatcher: TestDispatcher = StandardTestDispatcher()

    private val podcastFlow = MutableStateFlow<PodcastEntity?>(null)
    private val episodesFlow = MutableStateFlow<List<EpisodeEntity>>(emptyList())

    private fun newViewModel(): EpisodeViewModel = EpisodeViewModel(podcastId, repository)

    private fun episodeOf(id: String, title: String, pubDate: Long): EpisodeEntity = EpisodeEntity(
        id = id,
        podcastId = podcastId,
        title = title,
        description = "",
        pubDate = pubDate,
        audioUrl = "https://example.com/$id.mp3",
        duration = "10:00",
        durationSec = 600L,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        coEvery { repository.getPodcastByIdFlow(podcastId) } returns podcastFlow
        coEvery { repository.getEpisodesForPodcast(podcastId) } returns episodesFlow
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun deleteDialog_openAndClose_updatesState() = runTest {
        val viewModel = newViewModel()

        assertFalse(viewModel.showDeleteDialog.value)

        viewModel.openDeleteDialog()
        assertTrue(viewModel.showDeleteDialog.value)

        viewModel.closeDeleteDialog()
        assertFalse(viewModel.showDeleteDialog.value)
    }

    @Test
    fun confirmDeletePodcast_deletesPodcastAndInvokesCallback() = runTest {
        val viewModel = newViewModel()
        viewModel.openDeleteDialog()

        var callbackCalled = false
        viewModel.confirmDeletePodcast {
            callbackCalled = true
        }
        advanceUntilIdle()

        coVerify { repository.deletePodcast(podcastId) }
        assertFalse(viewModel.showDeleteDialog.value)
        assertTrue(callbackCalled)
    }

    @Test
    fun downloadEpisode_tracksProgressAndClearsOnCompletion() = runTest {
        val episode = EpisodeEntity(
            id = "ep-1",
            podcastId = podcastId,
            title = "Ep Title",
            description = "Desc",
            pubDate = 1000L,
            audioUrl = "https://example.com/audio.mp3",
            duration = "10:00",
            durationSec = 600L,
        )

        val progressLambdaSlot = slot<(Int) -> Unit>()
        coEvery { repository.downloadEpisode(episode, capture(progressLambdaSlot)) } answers {
            progressLambdaSlot.captured.invoke(50)
            Result.success("/path/to/file.mp3")
        }

        val viewModel = newViewModel()

        viewModel.downloadEpisode(episode)
        advanceUntilIdle()

        coVerify { repository.downloadEpisode(episode, any()) }
        assertTrue(viewModel.downloadingIds.value.isEmpty())
    }

    @Test
    fun deleteDownloadedEpisode_callsRepositoryDeleteLocalDownload() = runTest {
        val episode = EpisodeEntity(
            id = "ep-1",
            podcastId = podcastId,
            title = "Ep Title",
            description = "Desc",
            pubDate = 1000L,
            audioUrl = "https://example.com/audio.mp3",
            duration = "10:00",
            durationSec = 600L,
            isDownloaded = true,
            localFilePath = "/path/to/file.mp3"
        )

        val viewModel = newViewModel()

        viewModel.deleteDownloadedEpisode(episode)
        advanceUntilIdle()

        coVerify { repository.deleteLocalDownload(episode) }
    }

    @Test
    fun refreshPodcast_marksPodcastAsReadSoGridCardStopsAnimating() = runTest {
        coEvery { repository.refreshPodcast(podcastId) } returns Result.success(mockk(relaxed = true))

        val viewModel = newViewModel()

        assertFalse(viewModel.isRefreshing.value)

        viewModel.refreshPodcast()
        advanceUntilIdle()

        coVerify { repository.refreshPodcast(podcastId) }
        coVerify { repository.markPodcastAsRead(podcastId) }
        assertFalse(viewModel.isRefreshing.value)
    }

    @Test
    fun refreshPodcast_whenRefreshFails_stillMarksPodcastAsRead() = runTest {
        // Reading this podcast's episodes answers the indicator even when the feed could not be
        // reached: the refresh announced nothing new, and a pulse left by an earlier update has
        // already been looked at.
        coEvery { repository.refreshPodcast(podcastId) } returns Result.failure(
            IllegalArgumentException("Network unavailable")
        )

        val viewModel = newViewModel()

        viewModel.refreshPodcast()
        advanceUntilIdle()

        coVerify { repository.markPodcastAsRead(podcastId) }
        assertFalse(viewModel.isRefreshing.value)
    }

    @Test
    fun newEpisodeViewModel_startsWithNoFilterOfItsOwn() = runTest {
        // A search typed into the grid must not leak in here: this screen shows everything until
        // the listener types into its own box, and it is built anew for every visit.
        val viewModel = newViewModel()

        assertEquals("", viewModel.searchQuery.value)
    }

    @Test
    fun setSearchQuery_narrowsEpisodesAndKeepsNewestFirst() = runTest {
        episodesFlow.value = listOf(
            episodeOf("ep-1", "Android part one", pubDate = 3000L),
            episodeOf("ep-2", "Android part two", pubDate = 2000L),
            episodeOf("ep-3", "Fresh Air", pubDate = 1000L),
        )
        val viewModel = newViewModel()
        advanceUntilIdle()

        assertEquals(3, viewModel.episodes.value.size)

        viewModel.setSearchQuery("ANDROID")
        advanceUntilIdle()

        // Matched anywhere in the title, ignoring case, and still in the database's newest-first
        // order: a filter must not re-sort the list it trims.
        assertEquals(listOf("ep-1", "ep-2"), viewModel.episodes.value.map { it.id })
    }

    @Test
    fun setSearchQuery_blankQuery_showsEveryEpisodeAgain() = runTest {
        episodesFlow.value = listOf(
            episodeOf("ep-1", "Android part one", pubDate = 3000L),
            episodeOf("ep-2", "Android part two", pubDate = 2000L),
            episodeOf("ep-3", "Fresh Air", pubDate = 1000L),
        )
        val viewModel = newViewModel()
        advanceUntilIdle()

        viewModel.setSearchQuery("fresh")
        advanceUntilIdle()
        assertEquals(listOf("ep-3"), viewModel.episodes.value.map { it.id })

        viewModel.setSearchQuery("   ")
        advanceUntilIdle()
        assertEquals(3, viewModel.episodes.value.size)
    }

    @Test
    fun setSearchQuery_matchingNothing_leavesAnEmptyListRatherThanTheWholeFeed() = runTest {
        episodesFlow.value = listOf(
            episodeOf("ep-1", "Android part one", pubDate = 3000L),
            episodeOf("ep-2", "Android part two", pubDate = 2000L),
        )
        val viewModel = newViewModel()
        advanceUntilIdle()

        viewModel.setSearchQuery("no such title")
        advanceUntilIdle()

        assertTrue(viewModel.episodes.value.isEmpty())
    }
}
