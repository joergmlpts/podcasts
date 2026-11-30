package org.joergmlpts.podcasts.ui.screens.grid

import org.joergmlpts.podcasts.data.api.PodcastSearchResult
import org.joergmlpts.podcasts.data.local.PodcastEntity
import org.joergmlpts.podcasts.data.repository.PodcastRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PodcastGridViewModelTest {

    private val repository: PodcastRepository = mockk(relaxed = true)
    private val testDispatcher: TestDispatcher = StandardTestDispatcher()
    private val allPodcastsFlow = MutableStateFlow<List<PodcastEntity>>(emptyList())

    private fun podcastOf(id: String, title: String): PodcastEntity = PodcastEntity(
        id = id,
        title = title,
        author = "Author",
        description = "",
        feedUrl = "https://example.com/$id/feed.xml",
        imageUrl = "",
        hasNewEpisodes = false,
        lastRefreshedAt = 0L,
        episodeCount = 0
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        coEvery { repository.allPodcasts } returns allPodcastsFlow
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun openAddDialog_setsIsOpenTrue() = runTest {
        val viewModel = PodcastGridViewModel(repository)

        viewModel.openAddDialog()

        assertTrue(viewModel.addDialogState.value.isOpen)
    }

    @Test
    fun closeAddDialog_resetsState() = runTest {
        val viewModel = PodcastGridViewModel(repository)
        viewModel.openAddDialog()

        viewModel.closeAddDialog()

        assertFalse(viewModel.addDialogState.value.isOpen)
    }

    @Test
    fun onSearchQueryChange_blankQuery_clearsResultsAndSearchingFlag() = runTest {
        val viewModel = PodcastGridViewModel(repository)
        viewModel.openAddDialog()

        viewModel.onSearchQueryChange("    ")

        val state = viewModel.addDialogState.value
        assertEquals("    ", state.searchQuery)
        assertFalse(state.isSearching)
        assertTrue(state.searchResults.isEmpty())
    }

    @Test
    fun onSearchQueryChange_validQuery_debouncesAndExecutesSearch() = runTest {
        val searchResults = listOf(
            PodcastSearchResult("Title 1", "Author 1", "https://feed1.com", "", "Tech", 10),
        )
        coEvery { repository.searchPodcasts("Android") } returns Result.success(searchResults)

        val viewModel = PodcastGridViewModel(repository)
        viewModel.onSearchQueryChange("Android")

        // Before debounce delay (400ms), search hasn't executed
        advanceTimeBy(200)
        coVerify(exactly = 0) { repository.searchPodcasts(any()) }

        // After debounce delay
        advanceTimeBy(250)
        advanceUntilIdle()

        val state = viewModel.addDialogState.value
        assertFalse(state.isSearching)
        assertEquals(1, state.searchResults.size)
        assertEquals("Title 1", state.searchResults[0].title)
    }

    @Test
    fun subscribeToFeed_success_closesDialog() = runTest {
        val mockPodcast = PodcastEntity(
            id = "pod-1",
            title = "Test Pod",
            author = "Test Author",
            description = "Desc",
            feedUrl = "https://example.com/feed.xml",
            imageUrl = "",
            hasNewEpisodes = false,
            lastRefreshedAt = 0L,
            episodeCount = 5
        )
        coEvery { repository.syncFeedUrl("https://example.com/feed.xml", isInitialSeed = false) } returns Result.success(mockPodcast)

        val viewModel = PodcastGridViewModel(repository)
        viewModel.openAddDialog()

        viewModel.subscribeToFeed("https://example.com/feed.xml")
        advanceUntilIdle()

        assertFalse(viewModel.addDialogState.value.isOpen)
    }

    @Test
    fun subscribeToFeed_failure_setsErrorMessage() = runTest {
        coEvery { repository.syncFeedUrl("https://invalid.com/feed.xml", isInitialSeed = false) } returns Result.failure(Exception("Connection timeout"))

        val viewModel = PodcastGridViewModel(repository)
        viewModel.openAddDialog()

        viewModel.subscribeToFeed("https://invalid.com/feed.xml")
        advanceUntilIdle()

        val state = viewModel.addDialogState.value
        assertTrue(state.isOpen)
        assertNull(state.subscribingFeedUrl)
        assertEquals("Connection timeout", state.error)
    }

    @Test
    fun onPodcastClicked_callsRepositoryMarkAsRead() = runTest {
        val viewModel = PodcastGridViewModel(repository)

        viewModel.onPodcastClicked("pod-123")
        advanceUntilIdle()

        coVerify { repository.markPodcastAsRead("pod-123") }
    }

    @Test
    fun init_launchRefresh_waitsTwoSeconds_thenRefreshesAllFeeds() = runTest {
        val viewModel = PodcastGridViewModel(repository)

        // Nothing is fetched while the launch delay is still running.
        advanceTimeBy(launchRefreshDelayMs - 1L)
        coVerify(exactly = 0) { repository.refreshAllFeeds() }

        advanceTimeBy(1)
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.refreshAllFeeds() }
        assertFalse(viewModel.isRefreshing.value)
    }

    @Test
    fun init_launchRefresh_clearsIsRefreshing_whenRefreshCompletes() = runTest {
        val viewModel = PodcastGridViewModel(repository)

        advanceUntilIdle()

        // The launch refresh flips the indicator inside a try/finally, so a finished read of every
        // feed cannot leave the top bar spinning forever, and the manual refresh button is enabled
        // again. (That the indicator is *on* during the read is checked on the device: a mocked feed
        // read returns synchronously, so no unit test can catch that window.)
        assertFalse(viewModel.isRefreshing.value)
    }

    @Test
    fun manualRefresh_callsRepositoryRefreshAllFeeds() = runTest {
        val viewModel = PodcastGridViewModel(repository)
        advanceUntilIdle() // let the launch refresh finish

        viewModel.manualRefresh()
        advanceUntilIdle()

        // One call from the launch refresh, one from the tap: an unqualified coVerify would pass
        // even if the button did nothing, now that the launch refresh hits the same method.
        coVerify(exactly = 2) { repository.refreshAllFeeds() }
    }

    @Test
    fun setSearchQuery_narrowsPodcastsToShowTitleMatches() = runTest {
        allPodcastsFlow.value = listOf(
            podcastOf("pod-1", "Fresh Air"),
            podcastOf("pod-2", "The Android Show")
        )
        val viewModel = PodcastGridViewModel(repository)
        advanceUntilIdle()

        assertEquals(2, viewModel.podcasts.value.size)

        viewModel.setSearchQuery("android")
        advanceUntilIdle()

        assertEquals(listOf("pod-2"), viewModel.podcasts.value.map { it.id })
        assertEquals("android", viewModel.searchQuery.value)
    }

    @Test
    fun setSearchQuery_whitespaceQuery_showsEveryPodcastAgain() = runTest {
        allPodcastsFlow.value = listOf(
            podcastOf("pod-1", "Fresh Air"),
            podcastOf("pod-2", "The Android Show")
        )
        val viewModel = PodcastGridViewModel(repository)
        advanceUntilIdle()

        viewModel.setSearchQuery("fresh")
        advanceUntilIdle()
        assertEquals(1, viewModel.podcasts.value.size)

        // Clearing the box is the way back to the whole collection, so a whitespace-only query
        // must filter nothing rather than nothing.
        viewModel.setSearchQuery("   ")
        advanceUntilIdle()
        assertEquals(2, viewModel.podcasts.value.size)
    }

    @Test
    fun clearSearchQuery_restoresEveryPodcast() = runTest {
        allPodcastsFlow.value = listOf(
            podcastOf("pod-1", "Fresh Air"),
            podcastOf("pod-2", "The Android Show")
        )
        val viewModel = PodcastGridViewModel(repository)
        advanceUntilIdle()

        viewModel.setSearchQuery("android")
        advanceUntilIdle()
        assertEquals(listOf("pod-2"), viewModel.podcasts.value.map { it.id })

        // Leaving the grid for a podcast's episode screen drops this screen's filter, so coming
        // back shows every subscription.
        viewModel.clearSearchQuery()
        advanceUntilIdle()

        assertEquals("", viewModel.searchQuery.value)
        assertEquals(2, viewModel.podcasts.value.size)
    }

    @Test
    fun setSearchQuery_neverConsultsEpisodeTitles() = runTest {
        allPodcastsFlow.value = listOf(
            podcastOf("pod-1", "Fresh Air"),
            podcastOf("pod-2", "The Android Show")
        )
        val viewModel = PodcastGridViewModel(repository)
        advanceUntilIdle()

        viewModel.setSearchQuery("android")
        advanceUntilIdle()

        assertEquals(1, viewModel.podcasts.value.size)

        // A show is matched on its own title alone: the grid filter never reads episodes, so a
        // subscription whose episode names would hit but whose own name misses stays hidden.
        verify(exactly = 0) { repository.getEpisodesForPodcast(any()) }
    }
}
